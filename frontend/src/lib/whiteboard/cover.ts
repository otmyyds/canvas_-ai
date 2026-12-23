import type { BoardEdge, BoardShape } from "@/lib/types";
import { hiddenShapeIds } from "@/lib/whiteboard/shape-render";

/** 封面固定视口（页面坐标，16:10，与工作台卡片比例一致） */
export const COVER_BOUNDS_WIDTH = 960;
export const COVER_BOUNDS_HEIGHT = 600;
/** 锚点大于默认视口时四周保留的留白 */
export const COVER_PADDING = 64;
/** 最后一次编辑/保存后触发自动封面刷新的空闲时间 */
export const COVER_IDLE_DELAY_MS = 60_000;
/** 非强制封面刷新的最小间隔，避免高频请求 */
export const COVER_MIN_INTERVAL_MS = 30_000;

export type CoverRect = { x: number; y: number; width: number; height: number };
export type CoverBounds = CoverRect;
export type CoverDecision = "skip" | "upload" | "delete";

export type CoverInput = {
  shapes: BoardShape[];
  edges: BoardEdge[];
  /** 自由元素包围盒（由 tldraw store 中当前全部自由元素计算，不依赖视口挂载数量） */
  freeRects: CoverRect[];
};

/**
 * 选择封面锚点：稳定的「最靠右的中心节点」。
 * 1. 在所有可见结构化节点里取 level === 0 的中心节点，选择中心 X 最大（最靠右）的一个；
 * 2. 没有中心节点（异常数据）时退到最靠右的可见结构化节点；
 * 3. 没有结构化节点时使用自由元素整体包围盒；
 * 4. 后端 shapes 与自由元素都为空时返回 null（空画布）。
 */
export function chooseCoverAnchor({ shapes, edges, freeRects }: CoverInput): CoverRect | null {
  if (shapes.length === 0 && freeRects.length === 0) {
    return null;
  }
  const hidden = hiddenShapeIds(shapes, edges);
  const visible = shapes.filter((shape) => !hidden.has(shape.id));
  const centers = visible.filter((shape) => shape.level === 0);
  const candidates = centers.length > 0 ? centers : visible;
  if (candidates.length > 0) {
    let rightmost = candidates[0];
    let rightmostCenterX = rightmost.x + rightmost.width / 2;
    for (const shape of candidates.slice(1)) {
      const centerX = shape.x + shape.width / 2;
      if (centerX > rightmostCenterX) {
        rightmost = shape;
        rightmostCenterX = centerX;
      }
    }
    return { x: rightmost.x, y: rightmost.y, width: rightmost.width, height: rightmost.height };
  }
  let minX = Number.POSITIVE_INFINITY;
  let minY = Number.POSITIVE_INFINITY;
  let maxX = Number.NEGATIVE_INFINITY;
  let maxY = Number.NEGATIVE_INFINITY;
  for (const rect of freeRects) {
    if (![rect.x, rect.y, rect.width, rect.height].every(Number.isFinite)) {
      continue;
    }
    minX = Math.min(minX, rect.x);
    minY = Math.min(minY, rect.y);
    maxX = Math.max(maxX, rect.x + rect.width);
    maxY = Math.max(maxY, rect.y + rect.height);
  }
  if (!Number.isFinite(minX)) {
    // 有自由元素但缺少有效几何信息：给一个稳定小区域，避免把非空画布误判成空画布
    return { x: 0, y: 0, width: 1, height: 1 };
  }
  return { x: minX, y: minY, width: Math.max(1, maxX - minX), height: Math.max(1, maxY - minY) };
}

/**
 * 计算固定尺寸的封面视口：以锚点中心为中心，锚点本身超过默认视口时按需扩大。
 * 返回 null 表示空画布。
 */
export function computeCoverBounds(input: CoverInput): CoverBounds | null {
  const anchor = chooseCoverAnchor(input);
  if (!anchor) {
    return null;
  }
  const width = Math.max(COVER_BOUNDS_WIDTH, anchor.width + COVER_PADDING * 2);
  const height = Math.max(COVER_BOUNDS_HEIGHT, anchor.height + COVER_PADDING * 2);
  const centerX = anchor.x + anchor.width / 2;
  const centerY = anchor.y + anchor.height / 2;
  return { x: centerX - width / 2, y: centerY - height / 2, width, height };
}

/** 空画布判断：只看后端全量 shapes 与当前自由元素，不使用已挂载 shape 数量 */
export function isEmptyCanvas(shapes: BoardShape[], freeRects: CoverRect[]): boolean {
  return shapes.length === 0 && freeRects.length === 0;
}

/**
 * 封面刷新决策：
 * - force 时忽略节流与 revision 比较，直接按内容选择 upload / delete；
 * - 非 force 时内容 revision 与上次封面一致则跳过；距上次尝试不足 minInterval 也跳过
 *   （事件驱动且需要立即刷新的场景可传 ignoreInterval 跳过最小间隔）；
 * - 空画布返回 delete，否则 upload。
 */
export function decideCoverRefresh(params: {
  force: boolean;
  revision: number;
  lastCoverRevision: number | null;
  now: number;
  lastAttemptAt: number;
  empty: boolean;
  minIntervalMs?: number;
  ignoreInterval?: boolean;
}): CoverDecision {
  const {
    force,
    revision,
    lastCoverRevision,
    now,
    lastAttemptAt,
    empty,
    minIntervalMs = COVER_MIN_INTERVAL_MS,
    ignoreInterval = false
  } = params;
  if (!force) {
    if (lastCoverRevision === revision) {
      return "skip";
    }
    if (!ignoreInterval && now - lastAttemptAt < minIntervalMs) {
      return "skip";
    }
  }
  return empty ? "delete" : "upload";
}
