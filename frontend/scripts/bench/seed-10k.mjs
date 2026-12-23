import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import {
  API_BASE,
  generateProject,
  loginBenchAccount,
  requestJson,
  uuid
} from "./bench-lib.mjs";

/**
 * 通过项目 JSON 导入接口生成基准画布，不直接写数据库。
 * 用法：
 *   BENCH_SETUP=1 node scripts/bench/seed-10k.mjs
 * 环境变量：NODES（默认 10000）、IMAGES（默认 10）、BENCH_OUT（默认 tmp/bench-board.json）
 */
const nodes = Number(process.env.NODES ?? 10000);
const images = Number(process.env.IMAGES ?? 10);
const title = process.env.BENCH_TITLE ?? `10k节点基准画布-${nodes}`;
const repoRoot = path.resolve(fileURLToPath(new URL("../../..", import.meta.url)));
const outFile = path.resolve(process.env.BENCH_OUT ?? path.join(repoRoot, "tmp/bench-board.json"));

const session = await loginBenchAccount();
const project = generateProject({ nodes, images, title });
const started = performance.now();
const result = await requestJson("/api/projects/import", {
  method: "POST",
  token: session.token,
  rawBody: JSON.stringify(project),
  headers: { "Content-Type": "application/json" }
});
const elapsed = performance.now() - started;
const profile = {
  boardId: result.boardId,
  title: result.title,
  revision: result.revision,
  nodes,
  edges: Math.max(0, nodes - 1),
  images,
  imageShapeIds: project.canvas.records
    .filter((record) => record.typeName === "shape" && record.type === "image")
    .map((record) => record.id),
  seededAt: new Date().toISOString(),
  importMs: Math.round(elapsed),
  apiBase: API_BASE,
  email: session.user?.email ?? process.env.BENCH_EMAIL ?? "bench@test.com"
};
fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, `${JSON.stringify(profile, null, 2)}\n`, "utf8");
console.log(JSON.stringify(profile, null, 2));
