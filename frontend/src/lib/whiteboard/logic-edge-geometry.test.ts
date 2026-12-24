import { describe, expect, it } from "vitest";
import { computeLogicEdgeGeometry, isCollapsedLogicEdge } from "@/lib/whiteboard/logic-edge-geometry";

function bounds(minX: number, minY: number, maxX: number, maxY: number) {
  return { minX, minY, maxX, maxY, center: { x: (minX + maxX) / 2, y: (minY + maxY) / 2 } };
}

describe("逻辑图连线几何", () => {
  it("父在左、子在右：连接父右中点和子左中点", () => {
    const geometry = computeLogicEdgeGeometry(bounds(0, 10, 100, 50), bounds(140, 20, 220, 60));
    expect(geometry.collapsed).toBe(false);
    expect(geometry.x).toBe(100);
    expect(geometry.y).toBe(30);
    expect(geometry.props).toEqual({
      startX: 0,
      startY: 0,
      cp1X: 12,
      cp1Y: 0,
      cp2X: 20,
      cp2Y: 10,
      endX: 40,
      endY: 10
    });
  });

  it("间距很小时控制点按间距收短，曲线不反折、不越界", () => {
    const geometry = computeLogicEdgeGeometry(bounds(0, 10, 100, 50), bounds(110, 10, 180, 50));
    expect(geometry.collapsed).toBe(false);
    expect(geometry.x).toBe(100);
    expect(geometry.props).toMatchObject({ startX: 0, cp1X: 5, cp2X: 5, endX: 10, endY: 0 });
  });

  it("子节点拉宽盖住父节点：连线收为零长度，不反折拉长", () => {
    const geometry = computeLogicEdgeGeometry(bounds(0, 10, 100, 50), bounds(60, 10, 300, 50));
    expect(geometry.collapsed).toBe(true);
    expect(geometry.x).toBe(100);
    expect(geometry.y).toBe(30);
    expect(isCollapsedLogicEdge(geometry.props)).toBe(true);
  });

  it("只有水平越界、上下完全分离时连线保留且控制点退回端点", () => {
    const geometry = computeLogicEdgeGeometry(bounds(0, 100, 100, 140), bounds(60, 0, 120, 40));
    expect(geometry.collapsed).toBe(false);
    expect(isCollapsedLogicEdge(geometry.props)).toBe(false);
    expect(geometry.x).toBe(60);
    expect(geometry.y).toBe(20);
    expect(geometry.props).toEqual({
      startX: 40,
      startY: 100,
      cp1X: 40,
      cp1Y: 100,
      cp2X: 0,
      cp2Y: 0,
      endX: 0,
      endY: 0
    });
  });

  it("父节点拉宽盖住右侧子节点：同样收为零长度", () => {
    const geometry = computeLogicEdgeGeometry(bounds(0, 10, 200, 50), bounds(140, 10, 220, 50));
    expect(geometry.collapsed).toBe(true);
    expect(geometry.x).toBe(200);
  });

  it("子节点在左侧时镜像连接，重叠同样收起", () => {
    const normal = computeLogicEdgeGeometry(bounds(200, 10, 300, 50), bounds(0, 10, 80, 50));
    expect(normal.collapsed).toBe(false);
    expect(normal.props.startX).toBe(120);
    expect(normal.props.endX).toBe(0);
    expect(normal.props.cp1X).toBe(108);
    expect(normal.props.cp2X).toBe(20);

    const overlap = computeLogicEdgeGeometry(bounds(200, 10, 300, 50), bounds(0, 10, 260, 50));
    expect(overlap.collapsed).toBe(true);
    expect(overlap.x).toBe(200);
  });
});