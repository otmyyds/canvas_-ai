import { describe, expect, it } from "vitest";
import type { BoardEdge, BoardShape } from "@/lib/types";
import { buildGraphSvg, wrapExportText } from "./export-graph-image";

function makeNode(id: string, x: number, y: number, title: string, level = 1, collapsed = false, width = 80): BoardShape {
  return {
    id,
    boardId: "b1",
    title,
    shape: "rectangle",
    level,
    x,
    y,
    width,
    height: 45,
    collapsed
  };
}

function makeEdge(id: string, from: string, to: string): BoardEdge {
  return {
    id,
    boardId: "b1",
    fromShapeId: from,
    toShapeId: to,
    sortOrder: 0,
    createdAt: "2026-01-01T00:00:00Z"
  };
}

describe("wrapExportText", () => {
  const charWidth = (ch: string) => (ch.charCodeAt(0) > 255 ? 22 : 11);

  it("尊重 \\n 强制换行", () => {
    expect(wrapExportText("第一行\n第二行", 500, charWidth)).toEqual(["第一行", "第二行"]);
  });

  it("按可用宽度折行且不丢字", () => {
    // 12345678910 每个字符 11px，可用宽度 55px → 每 5 个字符一行
    const lines = wrapExportText("12345678910", 55, charWidth);
    expect(lines).toEqual(["12345", "67891", "0"]);
    expect(lines.join("")).toBe("12345678910");
  });
});

describe("buildGraphSvg", () => {
  it("部分选中导出时自动带上两端都在选区内的连线，且排除未选节点", () => {
    const nodes = [
      makeNode("root", 0, 0, "根", 0),
      makeNode("a", 200, -50, "分支A"),
      makeNode("b", 200, 50, "分支B"),
      makeNode("unselected", 200, 200, "未选节点")
    ];
    const edges = [makeEdge("e1", "root", "a"), makeEdge("e2", "root", "b")];

    // 只选 root 和 a（注意未选 b，所以 e2 也不该出现）
    const result = buildGraphSvg({
      shapes: nodes,
      edges,
      layoutStyle: "LOGIC",
      scope: "selection",
      selectedNodeIds: new Set(["root", "a"]),
      background: true
    });

    expect(result).not.toBeNull();
    expect(result!.nodeCount).toBe(2);
    expect(result!.edgeCount).toBe(1);
    expect(result!.svg).toContain("分支A");
    expect(result!.svg).not.toContain("未选节点");
    expect(result!.svg).not.toContain("分支B");
    // 包含 1 条贝塞尔连线 path（fill="none" 在外层 svg 上，path 带 stroke="#808080"）
    expect(result!.svg.match(/stroke="#808080"/g)?.length).toBe(1);
    // 不含 foreignObject，避免 tldraw CSS 内联瓶颈
    expect(result!.svg).not.toContain("<foreignObject");
  });

  it("全量导出大图时总像素受限且线宽始终远小于节点字号比例", () => {
    // 构造 2000 个节点排布在超宽区域（宽 60000）
    const nodes: BoardShape[] = [makeNode("r0", 0, 0, "根", 0)];
    const edges: BoardEdge[] = [];
    for (let i = 1; i < 2000; i++) {
      nodes.push(makeNode(`n${i}`, i * 30, i % 10 * 60, `节点${i}`));
      edges.push(makeEdge(`e${i}`, i === 1 ? "r0" : `n${i - 1}`, `n${i}`));
    }
    const result = buildGraphSvg({
      shapes: nodes,
      edges,
      layoutStyle: "LOGIC",
      scope: "all",
      background: true
    });
    expect(result).not.toBeNull();
    expect(result!.bitmapWidth * result!.bitmapHeight).toBeLessThanOrEqual(82_000_000);
    expect(Math.max(result!.bitmapWidth, result!.bitmapHeight)).toBeLessThanOrEqual(16_000);
    // 线宽画布坐标值应不超过字号的 1/9（约 2.42），避免线比字粗
    const edgeStroke = parseFloat(result!.svg.match(/stroke="#808080" stroke-width="([\d.]+)"/)![1]);
    expect(edgeStroke).toBeLessThanOrEqual(2.5);
    expect(edgeStroke).toBeGreaterThanOrEqual(1.0);
    expect(result!.edgeCount).toBe(1999);
  });

  it("折叠节点的后代和连线不会出现在导出中", () => {
    const nodes = [
      makeNode("root", 0, 0, "根", 0),
      makeNode("fold", 200, 0, "已折叠", 1, true),
      makeNode("child", 400, 0, "隐藏子节点")
    ];
    const edges = [makeEdge("e1", "root", "fold"), makeEdge("e2", "fold", "child")];
    const result = buildGraphSvg({
      shapes: nodes,
      edges,
      layoutStyle: "LOGIC",
      scope: "all",
      background: false
    })!;
    expect(result.nodeCount).toBe(2);
    expect(result.edgeCount).toBe(1);
    expect(result.svg).not.toContain("隐藏子节点");
    expect(result.svg).not.toContain("<rect"); // 透明底不画白底 rect
  });

  it("文字中的 XML 特殊字符会被转义", () => {
    const nodes = [makeNode("r", 0, 0, 'A & B <标签> "引号"', 1, false, 500)];
    const result = buildGraphSvg({
      shapes: nodes,
      edges: [],
      layoutStyle: "LOGIC",
      scope: "all",
      background: true
    })!;
    expect(result.svg).toContain("&amp;");
    expect(result.svg).toContain("&lt;标签&gt;");
    expect(result.svg).not.toContain('fill="#111111">A & B');
  });
});
