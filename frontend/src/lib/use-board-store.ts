"use client";

import { create } from "zustand";
import type { AiTask, Board, BoardAsset, BoardEdge, BoardShape, ShapeMutationDelta, SourceFile } from "@/lib/types";
import { mergeEdgesById, mergeShapesById } from "@/lib/whiteboard/graph-delta";

type BoardState = {
  board?: Board;
  edges: BoardEdge[];
  shapes: BoardShape[];
  tasks: AiTask[];
  files: SourceFile[];
  assets: BoardAsset[];
  setBoard: (board: Board) => void;
  setEdges: (edges: BoardEdge[]) => void;
  setShapes: (shapes: BoardShape[]) => void;
  setTasks: (tasks: AiTask[]) => void;
  setFiles: (files: SourceFile[]) => void;
  setAssets: (assets: BoardAsset[]) => void;
  upsertTask: (task: AiTask) => void;
  /** 合并新建节点的增量，一次 set 同时更新 nodes/edges，避免触发两轮全量对账 */
  applyShapeDelta: (delta: ShapeMutationDelta) => void;
};

export const useBoardStore = create<BoardState>((set) => ({
  edges: [],
  shapes: [],
  tasks: [],
  files: [],
  assets: [],
  setBoard: (board) => set({ board }),
  setEdges: (edges) => set({ edges }),
  setShapes: (shapes) => set({ shapes }),
  setTasks: (tasks) => set({ tasks }),
  setFiles: (files) => set({ files }),
  setAssets: (assets) => set({ assets }),
  applyShapeDelta: (delta) =>
    set((state) => ({
      shapes: mergeShapesById(state.shapes, delta.changedShapes),
      edges: mergeEdgesById(state.edges, delta.changedEdges)
    })),
  upsertTask: (task) =>
    set((state) => ({
      tasks: [task, ...state.tasks.filter((item) => item.id !== task.id)]
    }))
}));
