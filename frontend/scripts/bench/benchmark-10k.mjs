import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import {
  API_BASE,
  loginBenchAccount,
  measureFetch,
  percentile,
  requestJson,
  round,
  uuid
} from "./bench-lib.mjs";

/**
 * 10k 节点真实浏览器基准。
 * 前置：后端与生产构建前端已启动，已运行 seed-10k.mjs 生成 tmp/bench-board.json。
 * 环境变量：
 *   FRONTEND_BASE（默认 http://127.0.0.1:3000）
 *   BENCH_PROFILE_FILE（默认 tmp/bench-board.json）
 *   RUNS（默认 5）、MEMORY_MS（默认 60000）
 *   CHROME_CHANNEL（默认 chrome，使用系统 Chrome；也可设置 PLAYWRIGHT_EXECUTABLE_PATH）
 */
const repoRoot = path.resolve(fileURLToPath(new URL("../../..", import.meta.url)));
const frontendBase = (process.env.FRONTEND_BASE ?? "http://127.0.0.1:3000").replace(/\/$/, "");
const profileFile = path.resolve(process.env.BENCH_PROFILE_FILE ?? path.join(repoRoot, "tmp/bench-board.json"));
const runs = Math.max(1, Number(process.env.RUNS ?? 5));
const memoryDurationMs = Math.max(1000, Number(process.env.MEMORY_MS ?? 60000));
const outFile = path.resolve(process.env.BENCH_OUT ?? path.join(repoRoot, `benchmark-results/bench-${Date.now()}.json`));

if (!fs.existsSync(profileFile)) {
  throw new Error(`找不到基准配置 ${profileFile}，请先运行 node scripts/bench/seed-10k.mjs`);
}
const profile = JSON.parse(fs.readFileSync(profileFile, "utf8"));
const boardId = profile.boardId;
const imageShapeIds = new Set(profile.imageShapeIds ?? []);

const session = await loginBenchAccount();
const token = session.token;
const authUser = { email: session.user?.email ?? profile.email, displayName: session.user?.displayName ?? "Bench" };

const browser = await chromium.launch({
  headless: process.env.HEADED !== "1",
  channel: process.env.PLAYWRIGHT_EXECUTABLE_PATH ? undefined : (process.env.CHROME_CHANNEL ?? "chrome"),
  executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH || undefined
});
const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
await context.addInitScript(({ accessToken, refreshToken, user }) => {
  window.localStorage.setItem("dc_token", accessToken);
  window.localStorage.setItem("dc_refresh_token", refreshToken);
  window.localStorage.setItem("dc_user", JSON.stringify(user));
}, { accessToken: session.token, refreshToken: session.refreshToken, user: authUser });

async function openBoardPage(pathname = `/board/${boardId}`, timeout = 30000) {
  const page = await context.newPage();
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.goto(`${frontendBase}${pathname}`, { waitUntil: "domcontentloaded", timeout });
  return { page, errors };
}

async function waitForBoardReady(page, timeout = 30000) {
  await page.waitForFunction(() => document.querySelectorAll(".tl-shape").length > 0, null, { timeout });
  await page.getByText("已载入画布").first().waitFor({ state: "visible", timeout });
}

function frameStats(frames) {
  const valid = frames.filter((value) => Number.isFinite(value) && value > 0 && value < 1000);
  if (!valid.length) {
    return { fpsAvg: 0, frameP95Ms: 0, frames: 0 };
  }
  const total = valid.reduce((sum, value) => sum + value, 0);
  const avg = total / valid.length;
  return {
    fpsAvg: round(1000 / avg, 1),
    frameP95Ms: round(percentile(valid, 95), 1),
    frames: valid.length
  };
}

function attachRequestTimings(page, predicate, bucket) {
  const starts = new Map();
  page.on("request", (request) => {
    if (predicate(request)) {
      starts.set(request, performance.now());
    }
  });
  page.on("requestfinished", (request) => {
    const started = starts.get(request);
    if (started != null) {
      bucket.push(performance.now() - started);
      starts.delete(request);
    }
  });
  page.on("requestfailed", (request) => starts.delete(request));
}

async function startFrameSampler(page) {
  await page.evaluate(() => {
    window.__benchFrames = [];
    window.__benchSampling = true;
    let last = performance.now();
    const loop = (time) => {
      if (!window.__benchSampling) {
        return;
      }
      window.__benchFrames.push(time - last);
      last = time;
      window.requestAnimationFrame(loop);
    };
    window.requestAnimationFrame(loop);
  });
}

async function stopFrameSampler(page) {
  return page.evaluate(() => {
    window.__benchSampling = false;
    return window.__benchFrames ?? [];
  });
}

async function visibleStructuredNode(page) {
  return page.evaluate((imageIds) => {
    const candidates = [...document.querySelectorAll(".tl-shape")];
    for (const element of candidates) {
      const shapeId = element.getAttribute("data-shape-id") ?? "";
      if (!/^shape:[0-9a-f-]{36}$/i.test(shapeId) || imageIds.includes(shapeId)) {
        continue;
      }
      const type = element.getAttribute("data-shape-type") ?? "";
      if (type && type !== "geo" && type !== "mindmap-node") {
        continue;
      }
      const rect = element.getBoundingClientRect();
      if (rect.width < 10 || rect.height < 10) {
        continue;
      }
      if (rect.left < 10 || rect.top < 80 || rect.right > window.innerWidth - 10 || rect.bottom > window.innerHeight - 10) {
        continue;
      }
      return { shapeId, x: rect.left + rect.width / 2, y: rect.top + rect.height / 2 };
    }
    return null;
  }, [...imageShapeIds]);
}

const results = {
  meta: {
    generatedAt: new Date().toISOString(),
    commit: process.env.BENCH_COMMIT ?? null,
    frontendBase,
    apiBase: API_BASE,
    boardId,
    nodes: profile.nodes,
    images: profile.images,
    runs,
    memoryDurationMs,
    viewport: "1440x900",
    userAgent: null
  },
  metrics: {},
  raw: {},
  errors: []
};

const initialLoads = [];
const mountedCounts = [];
for (let run = 0; run < runs; run++) {
  const { page, errors } = await openBoardPage();
  await waitForBoardReady(page);
  const elapsed = await page.evaluate(() => performance.now());
  const mounted = await page.evaluate(() => document.querySelectorAll(".tl-shape").length);
  if (!results.meta.userAgent) {
    results.meta.userAgent = await page.evaluate(() => navigator.userAgent);
  }
  results.errors.push(...errors);
  initialLoads.push(elapsed);
  mountedCounts.push(mounted);
  await page.close();
}
results.raw.initialLoadMs = initialLoads.map((value) => round(value));
results.raw.mountedShapes = mountedCounts;
results.metrics.expandedInitialLoadMs = {
  median: round(percentile(initialLoads, 50)),
  p95: round(percentile(initialLoads, 95)),
  avgMountedShapes: round(mountedCounts.reduce((a, b) => a + b, 0) / mountedCounts.length)
};
console.log("expanded initial load", results.metrics.expandedInitialLoadMs);

// 拖拽节点 + 捕获保存 PATCH 请求耗时
const dragFps = [];
const dragFrameP95 = [];
const dragSaveMs = [];
for (let run = 0; run < Math.min(runs, 3); run++) {
  const { page, errors } = await openBoardPage();
  await waitForBoardReady(page);
  const target = await visibleStructuredNode(page);
  if (!target) {
    results.errors.push("拖拽基准找不到视口内结构化节点");
    await page.close();
    break;
  }
  attachRequestTimings(page,
    (request) => request.method() === "PATCH" && request.url().includes("/api/shapes/"),
    dragSaveMs);
  const patchResponse = page.waitForResponse(
    (response) => response.request().method() === "PATCH" && response.url().includes("/api/shapes/"),
    { timeout: 6000 }
  ).catch(() => null);
  await startFrameSampler(page);
  await page.mouse.move(target.x, target.y);
  await page.mouse.down();
  const steps = 24;
  for (let step = 1; step <= steps; step++) {
    await page.mouse.move(target.x + step * 4, target.y + step * 2);
    await page.waitForTimeout(40);
  }
  await page.mouse.up();
  const frames = await stopFrameSampler(page);
  const stats = frameStats(frames);
  dragFps.push(stats.fpsAvg);
  dragFrameP95.push(stats.frameP95Ms);
  await patchResponse;
  await page.waitForTimeout(300);
  results.errors.push(...errors);
  await page.close();
}
results.metrics.drag = {
  fpsAvg: round(dragFps.length ? dragFps.reduce((a, b) => a + b, 0) / dragFps.length : 0),
  frameP95Ms: round(dragFrameP95.length ? Math.max(...dragFrameP95) : 0),
  runs: dragFps.length
};
results.raw.dragPatchMs = dragSaveMs.map((value) => round(value));
results.metrics.dragSaveP95Ms = round(percentile(dragSaveMs, 95));
console.log("drag", results.metrics.drag, "save p95", results.metrics.dragSaveP95Ms);

// 持续平移 + 停止后视口补载
const panFps = [];
const panRefillMs = [];
for (let run = 0; run < Math.min(runs, 3); run++) {
  const { page, errors } = await openBoardPage();
  await waitForBoardReady(page);
  const initialIds = await page.evaluate(() =>
    [...document.querySelectorAll(".tl-shape")].map((element) => element.getAttribute("data-shape-id")).filter(Boolean));
  await startFrameSampler(page);
  await page.mouse.move(720, 480);
  // 先在根节点附近小幅来回平移约 1.8 秒测帧率，再平移到新区域触发视口补载
  const oscillateStart = Date.now();
  let direction = 1;
  while (Date.now() - oscillateStart < 1800) {
    await page.mouse.wheel(direction * 40, 0);
    direction *= -1;
    await page.waitForTimeout(16);
  }
  for (let step = 0; step < 5; step++) {
    await page.mouse.wheel(160, 0);
    await page.waitForTimeout(16);
  }
  const lastWheelAt = Date.now();
  const frames = await stopFrameSampler(page);
  const stats = frameStats(frames);
  panFps.push(stats.fpsAvg);
  let refill = null;
  try {
    await page.waitForFunction((knownIds) => {
      const known = new Set(knownIds);
      return [...document.querySelectorAll(".tl-shape")].some((element) => {
        const id = element.getAttribute("data-shape-id");
        return id && !known.has(id);
      });
    }, initialIds, { timeout: 2000, polling: 16 });
    refill = Date.now() - lastWheelAt;
  } catch {
    refill = null;
  }
  if (refill != null) {
    panRefillMs.push(refill);
  }
  results.errors.push(...errors);
  await page.close();
}
results.metrics.pan = {
  fpsAvg: round(panFps.length ? panFps.reduce((a, b) => a + b, 0) / panFps.length : 0),
  refillP95Ms: round(percentile(panRefillMs, 95)),
  runs: panFps.length
};
console.log("pan", results.metrics.pan);

// 后端接口基准：画布读取、PATCH、新建、PUT /canvas
const canvas = await requestJson(`/api/boards/${boardId}/canvas`, { token });
const incoming = new Set((canvas.edges ?? []).map((edge) => edge.toShapeId));
const rootShape = canvas.shapes.find((shape) => shape.level === 0 && !incoming.has(shape.id)) ?? canvas.shapes[0];

const canvasReadMs = [];
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/boards/${boardId}/canvas`, { token }));
  canvasReadMs.push(measured.ms);
}

const patchMs = [];
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/shapes/${rootShape.id}`, {
    method: "PATCH",
    token,
    body: {
      title: rootShape.title,
      x: rootShape.x + run + 1,
      y: rootShape.y,
      width: rootShape.width,
      height: rootShape.height,
      visual: null
    }
  }));
  patchMs.push(measured.ms);
}

const createMs = [];
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/boards/${boardId}/shapes`, {
    method: "POST",
    token,
    body: { parentId: null, title: `基准根节点-${run + 1}` }
  }));
  createMs.push(measured.ms);
}

const freeElements = [
  ...(canvas.elements ?? []),
  ...Array.from({ length: 100 }, (_, index) => ({
    elementId: `shape:${uuid()}`,
    elementType: "text",
    recordJson: JSON.stringify({
      typeName: "shape",
      id: `shape:${uuid()}`,
      type: "text",
      x: -900 + (index % 10) * 180,
      y: 320 + Math.floor(index / 10) * 90,
      rotation: 0,
      isLocked: false,
      opacity: 1,
      meta: {},
      parentId: "page:page",
      index: `a${index + 1}`,
      props: {
        color: "black",
        size: "s",
        font: "draw",
        textAlign: "start",
        w: 140,
        autoSize: true,
        scale: 1,
        richText: { type: "doc", content: [{ type: "paragraph", content: [{ type: "text", text: `基准文本 ${index}` }] }] }
      }
    })
  }))
];
// 保证 elementId 与 recordJson.id 一致（上面占位生成两次 uuid 会导致校验或前端无法识别）
for (const element of freeElements.slice((canvas.elements ?? []).length)) {
  const record = JSON.parse(element.recordJson);
  record.id = element.elementId;
  element.recordJson = JSON.stringify(record);
}
const canvasPutMs = [];
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/boards/${boardId}/canvas`, {
    method: "PUT",
    token,
    body: { elements: freeElements, bindings: canvas.bindings ?? [] }
  }));
  canvasPutMs.push(measured.ms);
}

results.raw.canvasReadMs = canvasReadMs.map(round);
results.raw.patchMs = patchMs.map(round);
results.raw.createNodeMs = createMs.map(round);
results.raw.canvasPutMs = canvasPutMs.map(round);
results.metrics.canvasReadP95Ms = round(percentile(canvasReadMs, 95));
results.metrics.patchSaveP95Ms = round(percentile(patchMs, 95));
results.metrics.createNodeP95Ms = round(percentile(createMs, 95));
results.metrics.canvasPutP95Ms = round(percentile(canvasPutMs, 95));
console.log("api", {
  canvasReadP95Ms: results.metrics.canvasReadP95Ms,
  patchSaveP95Ms: results.metrics.patchSaveP95Ms,
  createNodeP95Ms: results.metrics.createNodeP95Ms,
  canvasPutP95Ms: results.metrics.canvasPutP95Ms
});

// 项目 JSON 导出 / 导入（10k 节点 + 10 图）
const boardBeforeExport = await requestJson(`/api/boards/${boardId}`, { token });
const exportMs = [];
let exportedJson = null;
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/boards/${boardId}/project/export`, {
    method: "POST",
    token,
    body: { camera: { x: 0, y: 0, z: 1 }, expectedRevision: boardBeforeExport.revision }
  }));
  exportMs.push(measured.ms);
  exportedJson = JSON.stringify(measured.result);
}
const importMs = [];
for (let run = 0; run < runs; run++) {
  const measured = await measureFetch(() => requestJson(`/api/projects/import?title=${encodeURIComponent(`基准导入-${run + 1}`)}`, {
    method: "POST",
    token,
    rawBody: exportedJson,
    headers: { "Content-Type": "application/json" }
  }));
  importMs.push(measured.ms);
  if (measured.result?.boardId) {
    await requestJson(`/api/boards/${measured.result.boardId}`, { method: "DELETE", token }).catch(() => undefined);
  }
}
results.raw.projectExportMs = exportMs.map(round);
results.raw.projectImportMs = importMs.map(round);
results.metrics.projectExportP95Ms = round(percentile(exportMs, 95));
results.metrics.projectImportP95Ms = round(percentile(importMs, 95));
console.log("project", {
  exportP95Ms: results.metrics.projectExportP95Ms,
  importP95Ms: results.metrics.projectImportP95Ms
});

// 分享页（仅完整版启用分享时可测）
const meta = await requestJson("/api/meta");
if (!meta.shareEnabled) {
  results.metrics.shareLoadP95Ms = { skipped: true, reason: "当前后端未启用分享（lite profile）" };
  console.log("share skipped: lite profile");
} else {
  const share = await requestJson(`/api/boards/${boardId}/share`, { method: "POST", token });
  const shareLoads = [];
  for (let run = 0; run < runs; run++) {
    const { page, errors } = await openBoardPage(`/share/${share.token}`);
    await page.waitForFunction(() => document.querySelectorAll(".tl-shape").length > 0, null, { timeout: 30000 });
    const elapsed = await page.evaluate(() => performance.now());
    shareLoads.push(elapsed);
    results.errors.push(...errors);
    await page.close();
  }
  results.raw.shareLoadMs = shareLoads.map(round);
  results.metrics.shareLoadP95Ms = round(percentile(shareLoads, 95));
  console.log("share", results.metrics.shareLoadP95Ms);
}

// 全量布局接口耗时（含 10k changedShapes 序列化）
{
  const layoutMs = [];
  for (let run = 0; run < runs; run++) {
    const measured = await measureFetch(() => requestJson(`/api/boards/${boardId}/layout/apply`, {
      method: "POST",
      token
    }));
    layoutMs.push(measured.ms);
  }
  results.raw.layoutApplyMs = layoutMs.map(round);
  results.metrics.layoutApplyP95Ms = round(percentile(layoutMs, 95));
  console.log("layout apply p95", results.metrics.layoutApplyP95Ms);
}

// 内存：初始加载后 + 持续交互后的 JS Heap
{
  const { page, errors } = await openBoardPage();
  await waitForBoardReady(page);
  const cdp = await context.newCDPSession(page);
  await cdp.send("Performance.enable");
  const readHeap = async () => {
    await cdp.send("HeapProfiler.collectGarbage");
    const { metrics } = await cdp.send("Performance.getMetrics");
    const item = metrics.find((metric) => metric.name === "JSHeapUsedSize");
    return item ? item.value / 1048576 : null;
  };
  const initialHeap = await readHeap();
  const startedAt = Date.now();
  let iteration = 0;
  while (Date.now() - startedAt < memoryDurationMs) {
    iteration++;
    if (iteration % 2 === 1) {
      const target = await visibleStructuredNode(page);
      if (target) {
        await page.mouse.move(target.x, target.y);
        await page.mouse.down();
        await page.mouse.move(target.x + 30, target.y + 15, { steps: 5 });
        await page.mouse.up();
      }
    } else {
      await page.mouse.move(720, 480);
      await page.mouse.wheel(80, 0);
      await page.waitForTimeout(40);
      await page.mouse.wheel(-80, 0);
      await page.waitForTimeout(40);
    }
    await page.waitForTimeout(120);
  }
  await page.waitForTimeout(500);
  const finalHeap = await readHeap();
  results.errors.push(...errors);
  results.raw.memory = { initialHeapMB: round(initialHeap, 1), finalHeapMB: round(finalHeap, 1) };
  results.metrics.memory = {
    initialHeapMB: round(initialHeap, 1),
    finalHeapMB: round(finalHeap, 1),
    growthMB: round(finalHeap != null && initialHeap != null ? finalHeap - initialHeap : null, 1),
    interactions: iteration
  };
  console.log("memory", results.metrics.memory);
  await page.close();
}

// 折叠状态首屏：折叠根节点后重新加载
{
  const collapse = await requestJson(`/api/boards/${boardId}/structure/collapse`, {
    method: "PATCH",
    token,
    body: { shapeId: rootShape.id, collapsed: true }
  }).catch((error) => ({ error }));
  if (collapse?.error) {
    results.metrics.collapsedInitialLoadMs = { skipped: true, reason: collapse.error.message };
  } else {
    const collapsedLoads = [];
    for (let run = 0; run < runs; run++) {
      const { page, errors } = await openBoardPage();
      await waitForBoardReady(page);
      const elapsed = await page.evaluate(() => performance.now());
      collapsedLoads.push(elapsed);
      results.errors.push(...errors);
      await page.close();
    }
    results.raw.collapsedLoadMs = collapsedLoads.map(round);
    results.metrics.collapsedInitialLoadMs = {
      median: round(percentile(collapsedLoads, 50)),
      p95: round(percentile(collapsedLoads, 95))
    };
    await requestJson(`/api/boards/${boardId}/structure/collapse`, {
      method: "PATCH",
      token,
      body: { shapeId: rootShape.id, collapsed: false }
    }).catch(() => undefined);
    console.log("collapsed initial load", results.metrics.collapsedInitialLoadMs);
  }
}

fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, `${JSON.stringify(results, null, 2)}\n`, "utf8");
await browser.close();
console.log(`结果已写入 ${outFile}`);
