import { describe, expect, it } from "vitest";

import type { BoardEdge, BoardShape } from "@/lib/types";
import {
  COVER_BOUNDS_HEIGHT,
  COVER_BOUNDS_WIDTH,
  COVER_EXPORT_MARGIN,
  COVER_IDLE_DELAY_MS,
  COVER_MIN_INTERVAL_MS,
  chooseCoverAnchor,
  chooseCoverAnchorWithId,
  computeCoverBounds,
  coverExportViewport,
  decideCoverRefresh,
  fitCoverBoundsToAnchor,
  isEmptyCanvas,
  rectIntersectsViewport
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

  it("锚点大于默认视口时等比扩大封面视口，保持 16:10 不裁掉主体", () => {
    const large = shape("root", 0, 0, 0, { width: 2000, height: 300 });
    const bounds = computeCoverBounds({ shapes: [large], edges: [], freeRects: [] });
    expect(bounds).not.toBeNull();
    expect(bounds!.width).toBeCloseTo(2000 + 64 * 2);
    expect(bounds!.height).toBeCloseTo((2000 + 128) * COVER_BOUNDS_HEIGHT / COVER_BOUNDS_WIDTH);
    expect(bounds!.width / bounds!.height).toBeCloseTo(COVER_BOUNDS_WIDTH / COVER_BOUNDS_HEIGHT);
    expect(bounds!.x + bounds!.width / 2).toBeCloseTo(1000);
    expect(bounds!.y + bounds!.height / 2).toBeCloseTo(150);

    const tall = shape("root", 0, 0, 0, { width: 200, height: 900 });
    const tallBounds = computeCoverBounds({ shapes: [tall], edges: [], freeRects: [] })!;
    expect(tallBounds.height).toBeCloseTo(900 + 64 * 2);
    expect(tallBounds.width).toBeCloseTo((900 + 128) * COVER_BOUNDS_WIDTH / COVER_BOUNDS_HEIGHT);
    expect(tallBounds.width / tallBounds.height).toBeCloseTo(COVER_BOUNDS_WIDTH / COVER_BOUNDS_HEIGHT);
    // 上下左右均保留至少 64 留白
    expect(tallBounds.y).toBeLessThanOrEqual(-64 + 1e-6);
    expect(tallBounds.y + tallBounds.height).toBeGreaterThanOrEqual(900 + 64 - 1e-6);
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

describe("cover 导出范围辅助函数", () => {
  it("选择锚点时同时返回中心节点 id，自由元素画布返回 null", () => {
    const shapes = [shape("root-a", 0, 0, 0), shape("root-b", 0, 500, 100), shape("child", 1, 2000, 100)];
    expect(chooseCoverAnchorWithId({ shapes, edges: [], freeRects: [] })).toEqual({
      shapeId: "root-b",
      rect: { x: 500, y: 100, width: 100, height: 60 }
    });
    expect(chooseCoverAnchorWithId({
      shapes: [],
      edges: [],
      freeRects: [{ x: 0, y: 0, width: 10, height: 10 }]
    })?.shapeId).toBeNull();
  });

  it("导出范围在封面视口四周扩出 margin，并按包围盒判断图形是否相交", () => {
    const viewport = coverExportViewport({ x: 100, y: 200, width: 960, height: 600 });
    expect(viewport).toEqual({
      minX: 100 - COVER_EXPORT_MARGIN,
      minY: 200 - COVER_EXPORT_MARGIN,
      maxX: 1060 + COVER_EXPORT_MARGIN,
      maxY: 800 + COVER_EXPORT_MARGIN
    });
    expect(rectIntersectsViewport({ x: 0, y: 0, width: 10, height: 10 }, viewport)).toBe(false);
    expect(rectIntersectsViewport({ x: 150, y: 250, width: 50, height: 50 }, viewport)).toBe(true);
    // 贴边相交也算可见，避免描边/箭头端点被裁掉
    expect(rectIntersectsViewport({
      x: viewport.maxX,
      y: 300,
      width: 20,
      height: 20
    }, viewport)).toBe(true);
    expect(rectIntersectsViewport({ x: Number.NaN, y: 0, width: 1, height: 1 }, viewport)).toBe(false);
  });

  it("按真实渲染包围盒修正封面视口：保持居中并保证锚点四周留白", () => {
    const base = computeCoverBounds({ shapes: [shape("root", 0, 0, 0)], edges: [], freeRects: [] })!;
    expect(base.x + base.width / 2).toBeCloseTo(50);
    expect(base.y + base.height / 2).toBeCloseTo(30);

    // 锚点实际渲染尺寸变大且中心略微下移：视口跟随真实中心并等比扩大
    const fitted = fitCoverBoundsToAnchor(base, { x: -10, y: 12, width: 200, height: 700 });
    expect(fitted.height).toBeCloseTo(700 + 128);
    expect(fitted.width).toBeCloseTo((700 + 128) * COVER_BOUNDS_WIDTH / COVER_BOUNDS_HEIGHT);
    expect(fitted.x + fitted.width / 2).toBeCloseTo(90);
    expect(fitted.y + fitted.height / 2).toBeCloseTo(362);
    expect(fitted.width / fitted.height).toBeCloseTo(COVER_BOUNDS_WIDTH / COVER_BOUNDS_HEIGHT);
    // 锚点整体落在视口内并保留留白
    expect(fitted.y).toBeLessThanOrEqual(12 - 64 + 1e-6);
    expect(fitted.y + fitted.height).toBeGreaterThanOrEqual(712 + 64 - 1e-6);
  });

  it("实际锚点正常时保持原视口尺寸，仅以真实中心对齐", () => {
    const base = { x: -400, y: -250, width: COVER_BOUNDS_WIDTH, height: COVER_BOUNDS_HEIGHT };
    const fitted = fitCoverBoundsToAnchor(base, { x: 10, y: 20, width: 100, height: 60 });
    // 锚点中心 (60, 50)，视口中心对齐到该点
    expect(fitted).toEqual({ x: -420, y: -250, width: COVER_BOUNDS_WIDTH, height: COVER_BOUNDS_HEIGHT });
  });
});
