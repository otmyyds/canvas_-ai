"use client";

import { create } from "zustand";
import type {
  AiTask,
  Board,
  BoardAsset,
  BoardCanvasBinding,
  BoardCanvasElement,
  BoardEdge,
  BoardMutationDelta,
  BoardShape,
  SourceFile
} from "@/lib/types";
import { mergeEdgesById, mergeShapesById } from "@/lib/whiteboard/graph-delta";

type BoardState = {
  board?: Board;
  edges: BoardEdge[];
  shapes: BoardShape[];
  canvasElements: BoardCanvasElement[];
  canvasBindings: BoardCanvasBinding[];
  tasks: AiTask[];
  files: SourceFile[];
  assets: BoardAsset[];
  setBoard: (board: Board) => void;
  /** 单调更新画布 revision：只接受不小于当前值的版本，避免晚到的旧响应让 revision 倒退 */
  setBoardRevision: (revision: number) => void;
  setEdges: (edges: BoardEdge[]) => void;
  setShapes: (shapes: BoardShape[]) => void;
  setCanvasElements: (elements: BoardCanvasElement[]) => void;
  setCanvasBindings: (bindings: BoardCanvasBinding[]) => void;
  setTasks: (tasks: AiTask[]) => void;
  setFiles: (files: SourceFile[]) => void;
  setAssets: (assets: BoardAsset[]) => void;
  upsertTask: (task: AiTask) => void;
  /** 合并统一增量：一次 set 同时更新 nodes/edges 并处理删除，避免触发两轮全量对账；过期 revision 的增量直接忽略 */
  applyBoardMutation: (delta: BoardMutationDelta) => void;
};

/** 增量 revision 是否已落后于当前画布版本（落后说明是乱序到达的旧响应） */
function isStaleRevision(current: number | undefined, incoming: number | undefined): boolean {
  return current !== undefined && incoming !== undefined && incoming < current;
}

export const useBoardStore = create<BoardState>((set) => ({
  edges: [],
  shapes: [],
  canvasElements: [],
  canvasBindings: [],
  tasks: [],
  files: [],
  assets: [],
  setBoard: (board) => set({ board }),
  setBoardRevision: (revision) =>
    set((state) => {
      const current = state.board?.revision;
      if (!state.board || (current !== undefined && revision <= current)) {
        return state;
      }
      return { board: { ...state.board, revision } };
    }),
  setEdges: (edges) => set({ edges }),
  setShapes: (shapes) => set({ shapes }),
  setCanvasElements: (canvasElements) => set({ canvasElements }),
  setCanvasBindings: (canvasBindings) => set({ canvasBindings }),
  setTasks: (tasks) => set({ tasks }),
  setFiles: (files) => set({ files }),
  setAssets: (assets) => set({ assets }),
  applyBoardMutation: (delta) =>
    set((state) => {
      // 乱序到达的旧响应不能覆盖较新的增量，也不能把 revision 写回旧值
      if (isStaleRevision(state.board?.revision, delta.revision)) {
        return state;
      }
      const removedShapes = new Set(delta.removedShapeIds ?? []);
      const removedEdges = new Set(delta.removedEdgeIds ?? []);
      const shapes = mergeShapesById(state.shapes, delta.changedShapes)
        .filter((shape) => !removedShapes.has(shape.id));
      const edges = mergeEdgesById(state.edges, delta.changedEdges)
        .filter((edge) => !removedEdges.has(edge.id));
      return {
        shapes,
        edges,
        board: state.board && delta.revision !== undefined
          ? { ...state.board, revision: delta.revision }
          : state.board
      };
    }),
  upsertTask: (task) =>
    set((state) => ({
      tasks: [task, ...state.tasks.filter((item) => item.id !== task.id)]
    }))
}));
