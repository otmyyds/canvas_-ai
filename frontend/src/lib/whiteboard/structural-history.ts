import type { Editor as TldrawEditor } from "@tldraw/editor";
import type { BoardEdge, BoardShape } from "@/lib/types";

/** 结构快照：后端 shapes / edges 的完整只读状态 */
export type StructuralSnapshot = {
  shapes: BoardShape[];
  edges: BoardEdge[];
};

/** 一次结构补丁：按 id 写入/删除节点与连线，后端按原 id 精确恢复 */
export type StructuralPatch = {
  upsertShapes: BoardShape[];
  removeShapeIds: string[];
  upsertEdges: BoardEdge[];
  removeEdgeIds: string[];
};

/** 结构撤销栈条目：同时保存撤销与重做方向的补丁 */
export type StructuralHistoryEntry = {
  label: string;
  undo: StructuralPatch;
  redo: StructuralPatch;
  /** 压入该条目时 tldraw 历史中的撤销深度，用来判断免费元素编辑是否更新 */
  tldrawUndoDepth: number;
  /** 被撤销时的全局顺序号，用于与 tldraw 重做栈比较先后 */
  redoOrder: number;
};

/** 捕获当前结构状态；数组浅拷贝即可，节点/连线对象本身不会被原地修改 */
export function captureStructuralSnapshot(shapes: BoardShape[], edges: BoardEdge[]): StructuralSnapshot {
  return { shapes: [...shapes], edges: [...edges] };
}

function sameVisual(a: BoardShape["visual"], b: BoardShape["visual"]): boolean {
  if (a === b) {
    return true;
  }
  const aMissing = a == null;
  const bMissing = b == null;
  if (aMissing || bMissing) {
    return aMissing && bMissing;
  }
  const aKeys = Object.keys(a);
  if (aKeys.length !== Object.keys(b).length) {
    return false;
  }
  for (const key of aKeys) {
    if (!Object.prototype.hasOwnProperty.call(b, key) || a[key] !== b[key]) {
      return false;
    }
  }
  return true;
}

function sameShape(a: BoardShape, b: BoardShape): boolean {
  // 未修改的节点在合并增量时保持同一对象引用，直接命中快路径
  if (a === b) {
    return true;
  }
  return a.id === b.id
    && (a.boardId ?? "") === (b.boardId ?? "")
    && a.title === b.title
    && a.shape === b.shape
    && a.level === b.level
    && a.x === b.x
    && a.y === b.y
    && a.width === b.width
    && a.height === b.height
    && Boolean(a.collapsed) === Boolean(b.collapsed)
    && Boolean(a.manualSize) === Boolean(b.manualSize)
    && (a.createdAt ?? "") === (b.createdAt ?? "")
    && sameVisual(a.visual, b.visual);
}

function sameEdge(a: BoardEdge, b: BoardEdge): boolean {
  if (a === b) {
    return true;
  }
  return a.id === b.id
    && (a.boardId ?? "") === (b.boardId ?? "")
    && a.fromShapeId === b.fromShapeId
    && a.toShapeId === b.toShapeId
    && (a.label ?? null) === (b.label ?? null)
    && (a.style ?? null) === (b.style ?? null)
    && (a.color ?? null) === (b.color ?? null)
    && (a.weight ?? null) === (b.weight ?? null)
    && (a.sortOrder ?? 0) === (b.sortOrder ?? 0)
    && (a.side ?? null) === (b.side ?? null)
    && (a.createdAt ?? "") === (b.createdAt ?? "");
}

/** 补丁是否包含任何实际改动 */
export function hasStructuralPatchChanges(patch: StructuralPatch): boolean {
  return patch.upsertShapes.length > 0
    || patch.removeShapeIds.length > 0
    || patch.upsertEdges.length > 0
    || patch.removeEdgeIds.length > 0;
}

/** 补丁条目数，用于限制结构历史的总体内存占用 */
function structuralPatchSize(patch: StructuralPatch): number {
  return patch.upsertShapes.length
    + patch.removeShapeIds.length
    + patch.upsertEdges.length
    + patch.removeEdgeIds.length;
}

/** 计算一次结构操作前后的双向补丁；前后完全一致时返回 null */
export function diffStructuralSnapshots(
  before: StructuralSnapshot,
  after: StructuralSnapshot
): { undo: StructuralPatch; redo: StructuralPatch } | null {
  const beforeShapes = new Map(before.shapes.map((shape) => [shape.id, shape]));
  const afterShapes = new Map(after.shapes.map((shape) => [shape.id, shape]));
  const beforeEdges = new Map(before.edges.map((edge) => [edge.id, edge]));
  const afterEdges = new Map(after.edges.map((edge) => [edge.id, edge]));

  const upsertShapesUndo: BoardShape[] = [];
  const removeShapeIdsUndo: string[] = [];
  const upsertShapesRedo: BoardShape[] = [];
  const removeShapeIdsRedo: string[] = [];
  // 先按 after 顺序收集新增/变化项，再按 before 顺序收集删除/变化项，保持补丁原有顺序
  const changedShapeIds = new Set<string>();
  for (const shape of after.shapes) {
    const previous = beforeShapes.get(shape.id);
    if (previous === undefined) {
      upsertShapesRedo.push(shape);
      removeShapeIdsUndo.push(shape.id);
    } else if (!sameShape(previous, shape)) {
      changedShapeIds.add(shape.id);
      upsertShapesRedo.push(shape);
    }
  }
  for (const shape of before.shapes) {
    if (!afterShapes.has(shape.id)) {
      upsertShapesUndo.push(shape);
      removeShapeIdsRedo.push(shape.id);
    } else if (changedShapeIds.has(shape.id)) {
      upsertShapesUndo.push(shape);
    }
  }

  const upsertEdgesUndo: BoardEdge[] = [];
  const removeEdgeIdsUndo: string[] = [];
  const upsertEdgesRedo: BoardEdge[] = [];
  const removeEdgeIdsRedo: string[] = [];
  const changedEdgeIds = new Set<string>();
  for (const edge of after.edges) {
    const previous = beforeEdges.get(edge.id);
    if (previous === undefined) {
      upsertEdgesRedo.push(edge);
      removeEdgeIdsUndo.push(edge.id);
    } else if (!sameEdge(previous, edge)) {
      changedEdgeIds.add(edge.id);
      upsertEdgesRedo.push(edge);
    }
  }
  for (const edge of before.edges) {
    if (!afterEdges.has(edge.id)) {
      upsertEdgesUndo.push(edge);
      removeEdgeIdsRedo.push(edge.id);
    } else if (changedEdgeIds.has(edge.id)) {
      upsertEdgesUndo.push(edge);
    }
  }

  const undo: StructuralPatch = {
    upsertShapes: upsertShapesUndo,
    removeShapeIds: removeShapeIdsUndo,
    upsertEdges: upsertEdgesUndo,
    removeEdgeIds: removeEdgeIdsUndo
  };
  const redo: StructuralPatch = {
    upsertShapes: upsertShapesRedo,
    removeShapeIds: removeShapeIdsRedo,
    upsertEdges: upsertEdgesRedo,
    removeEdgeIds: removeEdgeIdsRedo
  };
  if (!hasStructuralPatchChanges(undo) && !hasStructuralPatchChanges(redo)) {
    return null;
  }
  return { undo, redo };
}

/** 一条结构历史记录包含的补丁条目总数 */
export function structuralHistoryEntrySize(entry: StructuralHistoryEntry): number {
  return structuralPatchSize(entry.undo) + structuralPatchSize(entry.redo);
}

/**
 * tldraw 3.15 的 HistoryManager 是 editor 的 protected 字段，但运行时可直接访问。
 * 这里集中封装少量内部能力：读取撤销/重做深度、把挂起 diff 落成历史条目、清空重做栈。
 */
type HistoryDiff = {
  added?: Record<string, unknown>;
  updated?: Record<string, unknown>;
  removed?: Record<string, unknown>;
};

type StackNode = {
  length: number;
  head: { type: "diff"; diff?: HistoryDiff } | { type: "stop"; id?: string } | null;
  tail: StackNode;
};

type HistoryStacks = {
  undos: StackNode;
  redos: StackNode;
};

type TldrawHistoryInternals = {
  getNumUndos(): number;
  getNumRedos(): number;
  flushPendingDiff(): void;
  pendingDiff: {
    debug(): { diff: HistoryDiff; isEmpty: boolean };
  };
  stacks: {
    get(): HistoryStacks;
    update(updater: (current: HistoryStacks) => HistoryStacks): void;
  };
};

function historyOf(editor: TldrawEditor): TldrawHistoryInternals {
  return (editor as unknown as { history: TldrawHistoryInternals }).history;
}

/** 判断变更值是否涉及真正的画布内容记录（shape / binding），忽略选中态等会话记录 */
function touchesContentRecord(value: unknown): boolean {
  if (Array.isArray(value)) {
    return value.some(touchesContentRecord);
  }
  if (value && typeof value === "object") {
    const typeName = (value as { typeName?: unknown }).typeName;
    return typeName === "shape" || typeName === "binding";
  }
  return false;
}

function diffTouchesContent(diff: HistoryDiff | null | undefined): boolean {
  if (!diff) {
    return false;
  }
  return [diff.added, diff.updated, diff.removed].some((bucket) =>
    bucket != null && Object.values(bucket).some(touchesContentRecord));
}

function countContentDiffs(stack: StackNode): number {
  let count = 0;
  let current: StackNode = stack;
  while (current.length > 0) {
    if (current.head?.type === "diff" && diffTouchesContent((current.head as { diff?: HistoryDiff }).diff)) {
      count += 1;
    }
    current = current.tail;
  }
  return count;
}

function hasPendingContentDiff(editor: TldrawEditor): boolean {
  const pending = historyOf(editor).pendingDiff.debug();
  return !pending.isEmpty && diffTouchesContent(pending.diff);
}

/** 把 tldraw 尚未成组的用户编辑落成一个历史条目，保证后续深度比较稳定 */
export function flushTldrawPendingHistory(editor: TldrawEditor): void {
  historyOf(editor).flushPendingDiff();
}

/** tldraw 中真正改动画布内容的可撤销步数（忽略选中态等会话记录与 stop 标记） */
export function getTldrawUndoDepth(editor: TldrawEditor): number {
  const history = historyOf(editor);
  const { undos } = history.stacks.get();
  return countContentDiffs(undos) + (hasPendingContentDiff(editor) ? 1 : 0);
}

/** tldraw 重做栈里真正改动画布内容的步数 */
export function getTldrawRedoDepth(editor: TldrawEditor): number {
  return countContentDiffs(historyOf(editor).stacks.get().redos);
}

/**
 * tldraw 历史内容签名：只统计改动 shape/binding 的 diff 与 pending，不把选中态和 stop 标记算进来。
 * 签名变化才说明用户产生了新的自由元素/文本编辑，可据此清空结构重做分支。
 */
export function getTldrawHistorySignature(editor: TldrawEditor): string {
  const history = historyOf(editor);
  const { undos, redos } = history.stacks.get();
  const pending = hasPendingContentDiff(editor) ? 1 : 0;
  return `${countContentDiffs(undos)}|${countContentDiffs(redos)}|${pending}`;
}

/** 清空 tldraw 重做栈但保留撤销栈：新的结构操作会开辟新分支，旧重做记录必须失效 */
export function clearTldrawRedoHistory(editor: TldrawEditor): void {
  const history = historyOf(editor);
  history.stacks.update(({ undos }) => {
    let empty = undos;
    while (empty.length > 0) {
      empty = empty.tail;
    }
    return { undos, redos: empty };
  });
}
