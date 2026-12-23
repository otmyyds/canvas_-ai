import { beforeEach, describe, expect, it } from "vitest";

import type { Board, BoardShape } from "@/lib/types";
import { useBoardStore } from "@/lib/use-board-store";

function board(revision: number): Board {
  return {
    id: "board-1",
    title: "画布",
    visibility: "PRIVATE",
    layoutStyle: "RADIAL",
    radialMaxNodes: 40,
    coverVersion: 0,
    hasCover: false,
    revision,
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z"
  };
}

function shape(id: string, title = id): BoardShape {
  return {
    id,
    boardId: "board-1",
    title,
    shape: "rectangle",
    level: 0,
    x: 0,
    y: 0,
    width: 100,
    height: 60
  };
}

describe("useBoardStore revision 并发保护", () => {
  beforeEach(() => {
    useBoardStore.setState({
      board: board(5),
      edges: [],
      shapes: [shape("s1")],
      canvasElements: [],
      canvasBindings: [],
      tasks: [],
      files: [],
      assets: []
    });
  });

  it("晚到的旧 revision 增量被忽略，不覆盖较新的形状与 revision", () => {
    const store = useBoardStore.getState();
    store.applyBoardMutation({
      revision: 6,
      changedShapes: [shape("s1", "新标题")],
      changedEdges: [],
      removedShapeIds: [],
      removedEdgeIds: []
    });
    // 旧响应 revision=5 晚到
    useBoardStore.getState().applyBoardMutation({
      revision: 5,
      changedShapes: [shape("s1", "旧标题")],
      changedEdges: [],
      removedShapeIds: ["s1"],
      removedEdgeIds: []
    });
    const state = useBoardStore.getState();
    expect(state.board?.revision).toBe(6);
    expect(state.shapes).toHaveLength(1);
    expect(state.shapes[0].title).toBe("新标题");
  });

  it("setBoardRevision 单调递增，不接受倒退版本", () => {
    useBoardStore.getState().setBoardRevision(7);
    expect(useBoardStore.getState().board?.revision).toBe(7);
    useBoardStore.getState().setBoardRevision(6);
    expect(useBoardStore.getState().board?.revision).toBe(7);
    useBoardStore.getState().setBoardRevision(7);
    expect(useBoardStore.getState().board?.revision).toBe(7);
    useBoardStore.getState().setBoardRevision(8);
    expect(useBoardStore.getState().board?.revision).toBe(8);
  });
});
