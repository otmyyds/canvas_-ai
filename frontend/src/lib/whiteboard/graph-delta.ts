import type { BoardEdge, BoardShape } from "@/lib/types";

/** 按 id 合并节点：已有节点原位更新，新节点追加到末尾 */
export function mergeShapesById(current: BoardShape[], changed: BoardShape[]): BoardShape[] {
  if (changed.length === 0) {
    return current;
  }
  const byId = new Map(current.map((shape) => [shape.id, shape]));
  for (const shape of changed) {
    byId.set(shape.id, shape);
  }
  return [...byId.values()];
}

/** 按 id 合并连线：已有连线原位更新，新连线追加到末尾 */
export function mergeEdgesById(current: BoardEdge[], changed: BoardEdge[]): BoardEdge[] {
  if (changed.length === 0) {
    return current;
  }
  const byId = new Map(current.map((edge) => [edge.id, edge]));
  for (const edge of changed) {
    byId.set(edge.id, edge);
  }
  return [...byId.values()];
}

/** tldraw document 变更集的结构化描述（只读取用到的字段，避免依赖 tldraw 类型） */
export type DocumentChanges = {
  added?: Record<string, unknown>;
  updated?: Record<string, unknown>;
  removed?: Record<string, unknown>;
};

/**
 * 判断一次 tldraw document 变更是否包含需要整画布保存的自由元素/绑定。
 * 结构化节点与结构连线的修改由 PATCH /api/shapes 单独回写，不再触发多余的 PUT /canvas；
 * 自由图形、文本、图片、手绘、自由箭头等仍走规范化画布保存。
 */
export function diffTouchesFreeCanvas(
  changes: DocumentChanges | null | undefined,
  structuredRecordIds: Set<string>
): boolean {
  if (!changes) {
    return false;
  }
  for (const bucket of [changes.added, changes.updated, changes.removed]) {
    if (!bucket) {
      continue;
    }
    for (const value of Object.values(bucket)) {
      if (!value || typeof value !== "object") {
        continue;
      }
      const record = value as { typeName?: unknown; id?: unknown; fromId?: unknown };
      if (record.typeName === "shape") {
        if (typeof record.id === "string" && structuredRecordIds.has(record.id)) {
          continue;
        }
        return true;
      }
      if (record.typeName === "binding") {
        const fromId = typeof record.fromId === "string" ? record.fromId : "";
        if (fromId && structuredRecordIds.has(fromId)) {
          continue;
        }
        return true;
      }
    }
  }
  return false;
}
