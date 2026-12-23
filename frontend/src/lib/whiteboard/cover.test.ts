import { describe, expect, it } from "vitest";

import type { BoardEdge, BoardShape } from "@/lib/types";
import {
  COVER_BOUNDS_HEIGHT,
  COVER_BOUNDS_WIDTH,
  COVER_IDLE_DELAY_MS,
  COVER_MIN_INTERVAL_MS,
  chooseCoverAnchor,
  computeCoverBounds,
  decideCoverRefresh,
  isEmptyCanvas
} from "@/lib/whiteboard/cover";

function shape(id: string, level: number, x: number, y: number, extra: Partial<BoardShape> = {}): BoardShape {
  return {
    id,
    boardId: "board-1",
    title: id,
    shape: "rectangle",
    level,
    x,
    y,
    width: 100,
    height: 60,
    ...extra
  };
}

describe("cover 锚点与空画布判断", () => {
  it("多个中心节点时选择最靠右的中心节点（按中心 X 比较）", () => {
    const shapes = [
      shape("root-a", 0, 0, 0),
      shape("root-b", 0, 500, 100),
      shape("child-of-b", 1, 2000, 100) // 非中心节点即使更靠右也不参与
    ];
    expect(chooseCoverAnchor({ shapes, edges: [], freeRects: [] })).toEqual({
      x: 500,
      y: 100,
      width: 100,
      height: 60
    });
  });

  it("折叠后隐藏的中心节点不参与锚点选择", () => {
    const shapes = [
      shape("root", 0, 0, 0, { collapsed: true }),
      shape("child", 0, 800, 0) // 被折叠隐藏（其本身 level 0，但实际数据中是折叠节点的后代）
    ];
    const edges: BoardEdge[] = [{
      id: "edge-1",
      boardId: "board-1",
      fromShapeId: "root",
      toShapeId: "child",
      sortOrder: 0,
      createdAt: "2026-01-01T00:00:00Z"
    }];
    expect(chooseCoverAnchor({ shapes, edges, freeRects: [] })?.x).toBe(0);
  });

  it("没有 level=0 节点时退到最靠右的可见结构化节点", () => {
    const shapes = [shape("a", 1, 10, 0), shape("b", 2, 300, 0)];
    expect(chooseCoverAnchor({ shapes, edges: [], freeRects: [] })?.x).toBe(300);
  });

  it("纯自由元素画布使用全部自由元素包围盒", () => {
    const bounds = computeCoverBounds({
      shapes: [],
      edges: [],
      freeRects: [
        { x: 0, y: 0, width: 100, height: 50 },
        { x: 300, y: 200, width: 100, height: 100 }
      ]
    });
    expect(bounds).not.toBeNull();
    // 包围盒为 (0,0)-(400,300)，中心为 (200, 150)，固定视口 960x600 居中
    expect(bounds!.width).toBe(COVER_BOUNDS_WIDTH);
    expect(bounds!.height).toBe(COVER_BOUNDS_HEIGHT);
    expect(bounds!.x + bounds!.width / 2).toBeCloseTo(200);
    expect(bounds!.y + bounds!.height / 2).toBeCloseTo(150);
  });

  it("后端 shapes 与自由元素都为空才是空画布（不依赖已挂载 shape 数量）", () => {
    expect(isEmptyCanvas([], [])).toBe(true);
    expect(isEmptyCanvas([shape("root", 0, 0, 0)], [])).toBe(false);
    expect(isEmptyCanvas([], [{ x: 0, y: 0, width: 10, height: 10 }])).toBe(false);
    expect(computeCoverBounds({ shapes: [], edges: [], freeRects: [] })).toBeNull();
  });

  it("锚点大于默认视口时扩大封面视口保证主体完整", () => {
    const large = shape("root", 0, 0, 0, { width: 2000, height: 300 });
    const bounds = computeCoverBounds({ shapes: [large], edges: [], freeRects: [] });
    expect(bounds).not.toBeNull();
    expect(bounds!.width).toBeGreaterThan(2000);
    expect(bounds!.height).toBe(COVER_BOUNDS_HEIGHT);
    expect(bounds!.x + bounds!.width / 2).toBeCloseTo(1000);
  });
});

describe("decideCoverRefresh 封面刷新策略", () => {
  const base = {
    revision: 10,
    lastCoverRevision: 9,
    now: 1_000_000,
    lastAttemptAt: 0,
    empty: false
  };

  it("强制刷新总是上传或删除", () => {
    expect(decideCoverRefresh({ ...base, force: true, lastCoverRevision: 10 })).toBe("upload");
    expect(decideCoverRefresh({ ...base, force: true, empty: true, lastCoverRevision: 10 })).toBe("delete");
  });

  it("内容 revision 未变化时跳过（避免每次保存都上传）", () => {
    expect(decideCoverRefresh({ ...base, force: false, lastCoverRevision: 10 })).toBe("skip");
  });

  it("最小间隔内跳过自动刷新，事件驱动可显式忽略间隔", () => {
    const params = {
      ...base,
      force: false,
      now: 1000 + COVER_MIN_INTERVAL_MS - 1,
      lastAttemptAt: 1000
    };
    expect(decideCoverRefresh(params)).toBe("skip");
    expect(decideCoverRefresh({ ...params, ignoreInterval: true })).toBe("upload");
  });

  it("空画布刷新返回 delete", () => {
    expect(decideCoverRefresh({ ...base, force: false, empty: true })).toBe("delete");
  });

  it("空闲刷新延迟为 60 秒", () => {
    expect(COVER_IDLE_DELAY_MS).toBe(60_000);
  });
});
