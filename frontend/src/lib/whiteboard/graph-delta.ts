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
