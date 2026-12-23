import { describe, expect, it } from "vitest";

import { diffTouchesFreeCanvas } from "@/lib/whiteboard/graph-delta";

const structured = new Set(["shape:node-1", "shape:edge-1"]);

describe("tldraw document 变更是否需要整画布保存", () => {
  it("只有结构化节点/结构连线变化时跳过整画布保存", () => {
    expect(diffTouchesFreeCanvas({
      updated: {
        "shape:node-1": { typeName: "shape", id: "shape:node-1", type: "geo" },
        "shape:edge-1": { typeName: "shape", id: "shape:edge-1", type: "arrow" }
      }
    }, structured)).toBe(false);
    expect(diffTouchesFreeCanvas({
      added: {
        "binding:1": { typeName: "binding", id: "binding:1", fromId: "shape:edge-1" }
      }
    }, structured)).toBe(false);
  });

  it("自由图形、文本、图片或自由箭头绑定变化时触发整画布保存", () => {
    expect(diffTouchesFreeCanvas({
      added: { "shape:free-1": { typeName: "shape", id: "shape:free-1", type: "geo" } }
    }, structured)).toBe(true);
    expect(diffTouchesFreeCanvas({
      updated: { "shape:free-1": { typeName: "shape", id: "shape:free-1", type: "text" } }
    }, structured)).toBe(true);
    expect(diffTouchesFreeCanvas({
      removed: { "shape:free-1": { typeName: "shape", id: "shape:free-1", type: "geo" } }
    }, structured)).toBe(true);
    expect(diffTouchesFreeCanvas({
      added: { "binding:free": { typeName: "binding", id: "binding:free", fromId: "shape:free-1" } }
    }, structured)).toBe(true);
  });

  it("空变更、资源或页面记录变化不影响画布保存标记", () => {
    expect(diffTouchesFreeCanvas(null, structured)).toBe(false);
    expect(diffTouchesFreeCanvas({}, structured)).toBe(false);
    expect(diffTouchesFreeCanvas({
      added: { "asset:1": { typeName: "asset", id: "asset:1" } },
      updated: { "page:1": { typeName: "page", id: "page:1" } }
    }, structured)).toBe(false);
  });
});
