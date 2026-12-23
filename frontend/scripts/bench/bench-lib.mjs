import crypto from "node:crypto";

export const API_BASE = (process.env.BENCH_API_BASE ?? "http://127.0.0.1:18080").replace(/\/$/, "");
export const BENCH_EMAIL = process.env.BENCH_EMAIL ?? "bench@test.com";
export const BENCH_PASSWORD = process.env.BENCH_PASSWORD ?? "secret123";
export const BENCH_NAME = process.env.BENCH_DISPLAY_NAME ?? "Bench";

/** 调用后端统一响应接口，返回 data；失败抛出带后端 message 的错误 */
export async function requestJson(path, { method = "GET", token, body, rawBody, headers = {} } = {}) {
  const response = await fetch(`${API_BASE}${path}`, {
    method,
    headers: {
      ...(rawBody !== undefined ? {} : { "Content-Type": "application/json" }),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...headers
    },
    body: rawBody !== undefined ? rawBody : body !== undefined ? JSON.stringify(body) : undefined
  });
  if (!response.ok) {
    const text = await response.text().catch(() => "");
    throw new Error(`${method} ${path} 失败（${response.status}）：${text.slice(0, 500)}`);
  }
  if (response.status === 204) {
    return undefined;
  }
  const envelope = await response.json();
  return envelope.data;
}

/** 登录基准账号；lite 首次启动可用 BENCH_SETUP=1 自动创建管理员 */
export async function loginBenchAccount() {
  try {
    return await requestJson("/api/auth/login", {
      method: "POST",
      body: { email: BENCH_EMAIL, password: BENCH_PASSWORD }
    });
  } catch (error) {
    if (process.env.BENCH_SETUP !== "1") {
      throw error;
    }
    return requestJson("/api/setup/admin", {
      method: "POST",
      body: { email: BENCH_EMAIL, displayName: BENCH_NAME, password: BENCH_PASSWORD }
    });
  }
}

export function uuid() {
  return crypto.randomUUID();
}

/**
 * 生成 10k 节点基准项目文件：
 * 6 叉 BFS 树（1 -> 6 -> 36 -> ...），按层分配 x、同层按 y 均匀铺开；
 * 同时附带若干 1x1 PNG 图片自由元素用于项目 JSON 导入导出与图片数量限制验证。
 */
export function generateProject({
  nodes = 10000,
  images = 10,
  title = `10k节点基准画布-${Date.now()}`,
  fanout = 6
} = {}) {
  const imagesBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
  const ids = [];
  const parent = [];
  const level = [];
  const levelMembers = [];
  for (let index = 0; index < nodes; index++) {
    ids.push(uuid());
    if (index === 0) {
      parent.push(-1);
      level.push(0);
    } else {
      const parentIndex = Math.floor((index - 1) / fanout);
      parent.push(parentIndex);
      level.push(level[parentIndex] + 1);
    }
    const depth = level[index];
    if (!levelMembers[depth]) {
      levelMembers[depth] = [];
    }
    levelMembers[depth].push(index);
  }
  const yById = new Array(nodes).fill(0);
  for (const members of levelMembers) {
    if (!members) {
      continue;
    }
    const spacing = 96;
    members.forEach((nodeIndex, position) => {
      yById[nodeIndex] = (position - (members.length - 1) / 2) * spacing;
    });
  }
  const shapes = ids.map((id, index) => ({
    id,
    title: index === 0 ? "中心主题" : `节点 ${index}`,
    shape: index === 0 ? "ellipse" : "rectangle",
    level: level[index],
    x: level[index] * 340,
    y: yById[index],
    width: index === 0 ? 220 : 180,
    height: 60,
    visual: null,
    collapsed: false,
    manualSize: false
  }));
  const edges = [];
  for (let index = 1; index < nodes; index++) {
    const parentIndex = parent[index];
    let siblingIndex = 0;
    for (let check = index - 1; check > 0 && parent[check] === parentIndex; check--) {
      siblingIndex++;
    }
    edges.push({
      id: uuid(),
      fromShapeId: ids[parentIndex],
      toShapeId: ids[index],
      label: null,
      style: "curve",
      color: null,
      weight: 2,
      sortOrder: siblingIndex + 1,
      side: null
    });
  }

  const records = [];
  const assets = [];
  for (let index = 0; index < images; index++) {
    const assetId = uuid();
    const shapeId = uuid();
    assets.push({
      id: assetId,
      mimeType: "image/png",
      width: 1,
      height: 1,
      data: imagesBase64
    });
    records.push({
      typeName: "asset",
      id: `asset:${assetId}`,
      type: "image",
      version: 1,
      props: {
        name: assetId,
        src: `asset://${assetId}`,
        w: 1,
        h: 1,
        mimeType: "image/png",
        isAnimated: false
      },
      meta: {}
    });
    records.push({
      typeName: "shape",
      id: `shape:${shapeId}`,
      type: "image",
      x: -520 - index * 240,
      y: -420,
      rotation: 0,
      isLocked: false,
      opacity: 1,
      meta: {},
      parentId: "page:page",
      index: `a${index + 1}`,
      props: {
        w: 180,
        h: 120,
        playing: false,
        url: `asset://${assetId}`,
        assetId: `asset:${assetId}`,
        crop: null,
        flipX: false,
        flipY: false,
        altText: `bench-image-${index + 1}`
      }
    });
  }

  return {
    format: "doc-canvas-project",
    version: 1,
    appVersion: "1.0.0",
    sourceBoardId: uuid(),
    sourceRevision: 0,
    exportedAt: new Date().toISOString(),
    board: {
      title,
      layoutStyle: "LOGIC",
      radialLayoutJson: null,
      camera: { x: 0, y: 0, z: 1 }
    },
    graph: { shapes, edges },
    canvas: { tldrawFileFormatVersion: 1, schema: {}, records },
    assets
  };
}

export function percentile(values, p) {
  if (!values.length) {
    return null;
  }
  const sorted = [...values].sort((a, b) => a - b);
  const index = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[Math.max(0, index)];
}

export function round(value, digits = 1) {
  if (value == null || !Number.isFinite(value)) {
    return null;
  }
  const factor = 10 ** digits;
  return Math.round(value * factor) / factor;
}

export async function measureFetch(fn) {
  const start = performance.now();
  const result = await fn();
  return { ms: performance.now() - start, result };
}
