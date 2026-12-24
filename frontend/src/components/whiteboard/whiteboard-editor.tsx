"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Box,
  Tldraw,
  createShapeId,
  createTLStore,
  toRichText
} from "tldraw";
import type { Editor as TldrawEditor } from "@tldraw/editor";
import { useEditorComponents } from "@tldraw/editor";
import {
  ArrowRight,
  ChevronDown,
  ChevronUp,
  Download,
  FileImage,
  FolderOpen,
  GitBranch,
  Hand,
  LayoutGrid,
  ListTree,
  LocateFixed,
  Minus,
  MoreHorizontal,
  MousePointer2,
  Network,
  Plus,
  RefreshCw,
  Save,
  Shield,
  Square,
  Text,
  Trash2,
  Upload,
  X
} from "lucide-react";
import type {
  AiTask,
  AssistResult,
  BoardAsset,
  BoardCanvasBinding,
  BoardCanvasElement,
  BoardEdge,
  BoardLayoutStyle,
  BoardLayoutUpdateResponse,
  BoardMutationDelta,
  BoardShape,
  ProjectCamera,
  ProjectImportResponse,
  ShapeMutationDelta,
  SourceFile
} from "@/lib/types";
import { api, isApiConflict } from "@/lib/api";
import { GhostButton, IconButton, ToolButton } from "@/components/ui";
import { SourcePanel } from "@/components/board/source-panel";
import { TaskPanel } from "@/components/board/task-panel";
import { ExportDialog, type ExportFormat, type ExportScope } from "@/components/board/export-dialog";
import { ImportProjectDialog } from "@/components/board/import-project-dialog";
import { takeImportedCamera, type ProjectFilePreview } from "@/lib/project-file";
import { ElementInspector } from "@/components/whiteboard/element-inspector";
import { MindmapCollapse } from "@/components/whiteboard/mindmap-collapse";
import { CanvasNavigation, CanvasNavigationDataProvider, focusRootNode } from "@/components/whiteboard/canvas-navigation";
import {
  deleteShapesForced,
  geoVisualFingerprint,
  hiddenShapeIds,
  shapeStateFingerprint,
  syncGraphDelta,
  syncGraphVisuals,
  type GraphViewport
} from "@/lib/whiteboard/shape-render";
import { exportGraphImage } from "@/lib/whiteboard/export-graph-image";
import {
  LogicSelectionForeground,
  clearResizePreviewEnd,
  clearSubtreeDragEnd,
  getResizePreviewShapeId,
  isSubtreeDragActive,
  setResizePreviewEnd,
  setSubtreeDragEnd,
  whiteboardBindingUtils,
  whiteboardShapeUtils
} from "@/lib/whiteboard/mindmap-shapes";
import {
  clearReorderCommit,
  setReorderCommit,
  setStructureContext
} from "@/lib/whiteboard/logic-reorder";
import { diffTouchesFreeCanvas, mergeEdgesById, mergeShapesById, type DocumentChanges } from "@/lib/whiteboard/graph-delta";
import {
  captureStructuralSnapshot,
  clearTldrawRedoHistory,
  diffStructuralSnapshots,
  flushTldrawPendingHistory,
  getTldrawHistorySignature,
  getTldrawRedoDepth,
  getTldrawUndoDepth,
  structuralHistoryEntrySize,
  type StructuralHistoryEntry,
  type StructuralSnapshot
} from "@/lib/whiteboard/structural-history";
import { adoptFreeStructures } from "@/lib/whiteboard/structure-adoption";
import {
  applyInitialCamera,
  renderViewportForEditor,
  waitForViewportSize
} from "@/lib/whiteboard/viewport";
import {
  COVER_IDLE_DELAY_MS,
  chooseCoverAnchorWithId,
  computeCoverBounds,
  coverExportViewport,
  decideCoverRefresh,
  fitCoverBoundsToAnchor,
  isEmptyCanvas,
  rectIntersectsViewport,
  type CoverRect
} from "@/lib/whiteboard/cover";

/** 匹配 AI 元素的真实 id（标准 uuid），用于区分 AI 生成的图形节点与手动绘制的元素 */
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * tldraw 的 ContextMenu 组件本身负责包住 Canvas；直接替换成 null 会导致画布不渲染。
 * 这里保留 Canvas，只禁用默认右键菜单，避免默认删除/导出绕过后端逻辑。
 */
function CanvasOnlyContextMenu() {
  const { Canvas } = useEditorComponents();
  return Canvas ? <Canvas /> : null;
}

/** 活跃任务状态：计划执行期间暂停快照保存，避免中间状态落库 */
const ACTIVE_TASK_STATUSES = new Set(["CREATED", "QUEUED", "RUNNING", "ABORTING"]);

/** 状态提示条展开状态持久化 key：用户隐藏后刷新页面仍然保持隐藏（与 AI 助手面板一致） */
const STATUS_OPEN_KEY = "dc_status_open";

function loadStatusOpen(): boolean {
  try {
    return window.localStorage.getItem(STATUS_OPEN_KEY) !== "0";
  } catch {
    return true;
  }
}
/** 相机停止变化后补载视口的防抖时间 */
const VIEWPORT_SYNC_DELAY_MS = 120;
/** 结构撤销栈保留最近的结构操作次数 */
const MAX_STRUCTURAL_HISTORY = 20;
/** 结构历史补丁总条目上限：只约束超大整理/批量删除，普通操作仍保留完整 20 条 */
const MAX_STRUCTURAL_HISTORY_ITEMS = 200_000;

type WhiteboardEditorProps = {
  boardId: string;
  boardTitle?: string;
  boardRevision?: number;
  /** 当前画布是否已有封面：用于初始化“上次封面 revision”基线 */
  hasCover?: boolean;
  /** 重载原因：rollback=AI 回退；conflict=revision 冲突后只载入服务端最新内容 */
  reloadKind?: "rollback" | "conflict";
  /** AI 任务收尾/回滚后递增，触发封面刷新 */
  coverSignal?: number;
  projectMaxImages?: number;
  onProjectImported: (result: ProjectImportResponse) => Promise<void>;
  edges: BoardEdge[];
  shapes: BoardShape[];
  canvasElements: BoardCanvasElement[];
  canvasBindings: BoardCanvasBinding[];
  assets: BoardAsset[];
  files: SourceFile[];
  tasks: AiTask[];
  connection: string;
  canvasRevision?: number;
  /** 清空画布信号：CLEAR_CANVAS 步骤完成时递增，触发白板清空 tldraw 元素 */
  clearSignal?: number;
  /** 画布重载信号：任务失败/中断或 409 冲突时递增，强制白板重新载入服务端数据 */
  reloadSignal?: number;
  onRefresh: () => Promise<void>;
  /** 合并用户手动修改返回的增量（新建/删除/排序/折叠/布局），避免重新拉取整张画布 */
  onBoardMutation: (delta: BoardMutationDelta) => void;
  /** 画布保存 / 增量响应返回最新 revision 时写回 store */
  onRevisionChange?: (revision: number) => void;
  /** 收到 409 冲突时由父组件重新拉取服务端数据并触发 reloadSignal */
  onConflict: () => Promise<void>;
  onAssist: (prompt: string) => Promise<AssistResult>;
  onAbortTask: (taskId: string) => Promise<void>;
  onUploadFile: (file: File) => Promise<void>;
  onDeleteFile: (fileId: string) => Promise<void>;
  /** 重建资料向量索引（向量化失败后重试） */
  onReindexFile?: (fileId: string) => Promise<void>;
  /** 选中变化回调：上报当前选中的图形节点真实 id（供「编辑选中元素」使用） */
  onSelectionChange?: (selection: { shapeIds: string[] }) => void;
  /** 当前选中的元素数量（用于 AI 助手面板提示） */
  selectionCount?: number;
  /** 当前画布的思维导图排布风格 */
  layoutStyle?: BoardLayoutStyle;
  /** 节点总数超过该值后只允许逻辑图 */
  radialMaxNodes?: number;
  /** 切换布局风格：父组件调用后端重排并返回增量，编辑器负责合并与同步 */
  onLayoutStyleChange?: (style: BoardLayoutStyle, expectedRevision: number) => Promise<BoardLayoutUpdateResponse>;
  /** 注册退出画布前的保存函数：返回是否保存成功，失败时父组件阻止离开 */
  onFlushReady?: (flush: (() => Promise<boolean>) | null) => void;
  /** 是否启用 AI 助手/任务面板 */
  aiEnabled: boolean;
  /** 是否启用资料上传 */
  sourceUploadEnabled: boolean;
  /** 是否启用图片上传 */
  imageUploadEnabled: boolean;
};

type SaveStatus = "idle" | "saving" | "saved" | "error";

/** 回写后端的图形节点编辑体（标题/位置/尺寸/视觉属性） */
type ShapeUpdate = {
  title: string;
  x: number;
  y: number;
  width: number;
  height: number;
  /** geo 的视觉属性；mindmap-node 传 null 表示不改 */
  visual: Record<string, string> | null;
};

const SHAPE_TYPES: Array<{ value: string; label: string; icon: string }> = [
  { value: "rectangle", label: "矩形", icon: "▭" },
  { value: "ellipse", label: "椭圆", icon: "◯" },
  { value: "triangle", label: "三角", icon: "△" },
  { value: "diamond", label: "菱形", icon: "◇" },
  { value: "pentagon", label: "五边", icon: "⬠" },
  { value: "hexagon", label: "六边", icon: "⬡" },
  { value: "octagon", label: "八边", icon: "⏢" },
  { value: "star", label: "星形", icon: "★" },
  { value: "cloud", label: "云朵", icon: "☁" },
  { value: "heart", label: "心形", icon: "♥" },
  { value: "rhombus", label: "梯形", icon: "⯁" },
  { value: "oval", label: "胶囊", icon: "⭘" }
];

/**
 * 主编辑器组件：tldraw 无限画布 + 白板交互 + 数据同步。
 *
 * 职责：
 * 1. 初始化 tldraw store（默认图形 + 图片上传到 RustFS）
 * 2. 加载画布快照 + 后端图形/连线 → 渲染到画布（hydration）
 * 3. 监听画布变更 → 防抖保存 snapshot
 * 4. 监听 AI 任务完成 → 增量同步新图形节点
 * 5. 工具栏：选择/平移/文本/图形/线条/箭头/图片/删除/刷新/整理/导出
 *
 * 状态协调：
 * - 结构化节点/连线以 shapes/board_edges 为准，前端 Zustand 保存完整数据，tldraw 只挂载视口内节点
 * - 自由元素/绑定写 board_canvas_elements/board_canvas_bindings
 * - 手动修改统一返回增量由 applyBoardMutationInternal 合并
 *
 * @param boardId 画布 id
 * @param edges 后端连线列表
 * @param shapes 后端图形节点列表（思维导图/流程图节点）
 * @param canvasRevision AI 任务完成后递增，触发增量同步 effect
 */
export function WhiteboardEditor({
  boardId,
  boardTitle,
  boardRevision,
  hasCover,
  reloadKind = "rollback",
  coverSignal = 0,
  projectMaxImages = 10,
  onProjectImported,
  edges,
  shapes,
  canvasElements,
  canvasBindings,
  assets,
  files,
  tasks,
  connection,
  canvasRevision = 0,
  clearSignal = 0,
  reloadSignal = 0,
  onRefresh,
  onBoardMutation,
  onRevisionChange,
  onConflict,
  onAssist,
  onAbortTask,
  onUploadFile,
  onDeleteFile,
  onReindexFile,
  onSelectionChange,
  selectionCount = 0,
  layoutStyle = "RADIAL",
  radialMaxNodes = 40,
  onLayoutStyleChange,
  onFlushReady,
  aiEnabled,
  sourceUploadEnabled,
  imageUploadEnabled
}: WhiteboardEditorProps) {
  /**
   * tldraw store：画布的底层数据源。
   * - 默认图形 utils + 逻辑图自定义图形（mindmap-node/mindmap-edge）
   * - 图片资产上传到后端（RustFS）
   * 注意：useMemo 保证 store 只创建一次（随 boardId 变化重建）
   */
  const store = useMemo(
    () =>
      createTLStore({
        shapeUtils: whiteboardShapeUtils,
        bindingUtils: whiteboardBindingUtils,
        assets: {
          async upload(_asset, file) {
            const uploaded = await api.uploadFile(boardId, file);
            return {
              src: api.fileContentUrl(boardId, uploaded.id),
              meta: {
                boardId,
                fileId: uploaded.id
              }
            };
          },
          resolve(asset) {
            return asset.props.src ?? null;
          }
        },
        defaultName: boardTitle ?? "文档画布"
      }),
    // 只随 boardId 重建 store：boardTitle 变化（重命名）不能重建 store，否则画布内容会被清空成白板
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [boardId]
  );

  const editorRef = useRef<TldrawEditor | null>(null);
  const saveTimerRef = useRef<number | null>(null);
  const mountedRef = useRef(false);
  const hydratedBoardRef = useRef<string | null>(null);
  // 用户连续点击新建时串行发请求，避免多个刷新响应乱序覆盖画布
  const createQueueRef = useRef<Promise<void>>(Promise.resolve());
  // 结构编辑撤销/重做栈：补丁由操作前后完整结构差异计算，tldraw 历史只负责文本/自由元素
  const structuralUndoStackRef = useRef<StructuralHistoryEntry[]>([]);
  const structuralRedoStackRef = useRef<StructuralHistoryEntry[]>([]);
  // 每次由键盘撤销/重做推入 tldraw 重做栈的顺序号，与结构重做条目的 redoOrder 比较先后
  const tldrawRedoOrderRef = useRef<number[]>([]);
  const historyOrderSeqRef = useRef(0);
  // 正在执行整画布撤销/重做时，store 监听不能把这次历史回放当成新编辑清空重做栈
  const historyOperationRef = useRef(false);
  // tldraw 实际编辑步数/重做步数签名：签名变化才说明用户产生了新的自由元素或文本编辑
  const tldrawHistorySignatureRef = useRef("");
  // 首次进入画布时把视图对准内容，避免布局坐标从 (120,120) 开始时整张图缩在左上角
  const fittedBoardRef = useRef<string | null>(null);
  const edgesRef = useRef(edges);
  const shapesRef = useRef(shapes);
  const canvasNavData = useMemo(() => ({ shapes, edges }), [shapes, edges]);
  const canvasElementsRef = useRef(canvasElements);
  const canvasBindingsRef = useRef(canvasBindings);
  const assetsRef = useRef(assets);
  const filesRef = useRef(files);
  // 当前后端结构化 shape id 集合：只有这里的 geo/mindmap 节点才走 shapes 回写与删除接口
  const backendShapeIdsRef = useRef<Set<string>>(new Set());
  // 当前后端结构化图形的完整 record id（shape:<节点id> 与 shape:<连线id>），用于区分自由元素保存
  const structuredRecordIdsRef = useRef<Set<string>>(new Set());
  // 曾经属于后端结构（节点/连线/资产）的 id：只清理这些 id 的残留，避免误删手绘自由元素
  const knownCanvasIdsRef = useRef<Set<string>>(new Set());
  const knownCanvasBoardRef = useRef<string>(boardId);
  // 已从服务端加载过的自由元素/绑定 id，用于删除服务端已移除的自由记录
  const knownFreeShapeIdsRef = useRef<Set<string>>(new Set());
  const knownFreeBindingIdsRef = useRef<Set<string>>(new Set());
  // 连续添加元素的累计序号：每次手动添加递增，避免用画布元素总数当偏移导致越加越远
  const addPlacementRef = useRef(0);
  // 已回写到后端的 AI 图形节点状态指纹（原始 id -> JSON），避免首次加载误回写
  const syncedShapeRef = useRef<Map<string, string>>(new Map());
  // 待回写后端的节点编辑（原始 id -> 编辑体），防抖后批量提交
  const pendingShapeSyncRef = useRef<Map<string, ShapeUpdate>>(new Map());
  const shapeSyncTimerRef = useRef<number | null>(null);
  const shapeSavePromiseRef = useRef<Promise<void> | null>(null);
  // 覆盖导入期间锁住编辑器与自动保存，防止旧状态回写盖掉导入结果
  const importLockedRef = useRef(false);
  const pendingCameraRef = useRef<ProjectCamera | null>(null);
  const skipSaveAfterReloadRef = useRef(false);
  // 后端当前标题：判断本次编辑是否改了标题，只有标题变化才需要刷新布局
  const backendTitleRef = useRef<Map<string, string>>(new Map());
  // 文字编辑期间收到的 PATCH 响应增量先暂存，编辑结束后再合并，避免重排打断输入
  const deferredMutationRef = useRef<BoardMutationDelta | null>(null);
  // 上一帧正在编辑的图形 id，用于识别“编辑结束”的瞬间
  const editingShapeRef = useRef<string | null>(null);
  // 当前布局风格：布局切换响应应用时先于 React props 更新同步到这里
  const layoutStyleRef = useRef<BoardLayoutStyle>(layoutStyle);
  layoutStyleRef.current = layoutStyle;
  // 程序化同步 tldraw（视口补载、增量合并）期间抑制保存/节点回写监听
  const suppressEditorEventsRef = useRef(0);
  // 上次视口同步覆盖的带缓冲页面范围，新的可视区域仍在其中时无需重复同步
  const lastSyncedViewportRef = useRef<GraphViewport | null>(null);
  const viewportSyncTimerRef = useRef<number | null>(null);
  // 计划执行期间挂起的保存标记：计划结束后再统一落盘，避免回退前的中间状态覆盖恢复出的快照
  const pendingSaveRef = useRef(false);
  // 画布编辑版本：保存期间如果又发生编辑，保存完成后不能把 dirty 误清掉
  const dirtyRef = useRef(false);
  const editVersionRef = useRef(0);
  const saveInFlightRef = useRef<Promise<boolean> | null>(null);
  const planActiveRef = useRef(false);
  const prevPlanActiveRef = useRef(false);
  // 当前画布内容 revision：结构编辑 / 画布保存必须携带，响应返回后立即更新保证连续请求一致
  const boardRevisionRef = useRef<number>(boardRevision ?? 0);
  // 最近一次从 store 同步过来的服务端 revision（重载完成时以此为准回写 boardRevisionRef）
  const latestBoardRevisionRef = useRef<number | undefined>(boardRevision);
  latestBoardRevisionRef.current = boardRevision;
  const revisionBoardRef = useRef(boardId);
  if (revisionBoardRef.current !== boardId) {
    // 同一实例跨画布复用时，旧画布的 revision 不能沿用到新画布
    revisionBoardRef.current = boardId;
    boardRevisionRef.current = boardRevision ?? 0;
  } else if (boardRevision !== undefined && boardRevision > boardRevisionRef.current) {
    boardRevisionRef.current = boardRevision;
  }
  // 服务端自由元素版本号（elementId -> version）：已存在元素保存时必须回传
  const serverElementVersionsRef = useRef<Map<string, number>>(new Map());
  const lastServerElementsRef = useRef<BoardCanvasElement[] | null>(null);
  if (canvasElements !== lastServerElementsRef.current) {
    lastServerElementsRef.current = canvasElements;
    for (const element of canvasElements) {
      const current = serverElementVersionsRef.current.get(element.elementId);
      const next = element.version ?? 0;
      serverElementVersionsRef.current.set(element.elementId, Math.max(current ?? 0, next));
    }
  }
  // 保存失败重试与 409 冲突重载的状态
  const retryTimerRef = useRef<number | null>(null);
  const retryAttemptRef = useRef(0);
  const scheduleSaveRetryRef = useRef<() => void>(() => undefined);
  const conflictReloadPromiseRef = useRef<Promise<void> | null>(null);
  // 封面刷新队列：水合导出/封面互斥，避免互相删除对方临时水合的节点
  const visualExportQueueRef = useRef<Promise<unknown>>(Promise.resolve());
  // 导出/封面水合期间暂停视口同步，避免异步导出过程中视口裁剪把待渲染节点删掉
  const visualExportActiveRef = useRef(0);
  const pendingViewportSyncRef = useRef(false);
  const scheduleIdleCoverRef = useRef<() => void>(() => undefined);
  const updateCoverRef = useRef<(force?: boolean, ignoreInterval?: boolean) => Promise<void>>(() => Promise.resolve());
  // 已完成的强制重载信号值，避免同一信号重复载入（严格模式下首次被取消时可重试）
  const completedReloadRef = useRef(0);
  // 已处理过的外部 canvasRevision：只有外部刷新/AI 修改递增它时才需要清空结构撤销历史
  const historyCanvasRevisionRef = useRef(canvasRevision);
  // 水合完成后建立回写基线：记录当前所有 AI 图形节点的状态指纹，避免首次编辑被当成基线而丢失
  const seedSyncedShapes = useCallback((editor: TldrawEditor, ids?: string[]) => {
    const targets = ids
      ? ids.map((id) => editor.getShape(createShapeId(id))).filter((shape) => shape != null)
      : editor.getCurrentPageShapes();
    for (const shape of targets) {
      if (!shape || (shape.type !== "geo" && shape.type !== "mindmap-node")) {
        continue;
      }
      const rawId = String(shape.id).replace(/^shape:/, "");
      if (!UUID_PATTERN.test(rawId) || !backendShapeIdsRef.current.has(rawId)) {
        continue;
      }
      const props = shape.props as { w?: number; h?: number; geo?: string; color?: string; fill?: string; dash?: string };
      const title = editor.getShapeUtil(shape).getText(shape) ?? "";
      const visual = shape.type === "geo" ? geoVisualFingerprint(props) : "";
      syncedShapeRef.current.set(rawId,
        shapeStateFingerprint(shape.x, shape.y, props.w ?? 0, props.h ?? 0, title, visual));
    }
  }, []);

  /** 清空结构撤销/重做历史，并丢弃 tldraw 重做栈，避免外部刷新后按旧补丁回退 */
  const clearStructuralHistory = useCallback(() => {
    structuralUndoStackRef.current = [];
    structuralRedoStackRef.current = [];
    tldrawRedoOrderRef.current = [];
    const editor = editorRef.current;
    if (editor) {
      clearTldrawRedoHistory(editor);
      tldrawHistorySignatureRef.current = getTldrawHistorySignature(editor);
    }
  }, []);

  /** 只清空重做分支：新的自由元素/文本编辑或结构操作都会让旧重做失效 */
  const clearStructuralRedo = useCallback(() => {
    structuralRedoStackRef.current = [];
    tldrawRedoOrderRef.current = [];
  }, []);

  /** 把一次结构操作的前后差异压入撤销栈，同时让 tldraw 旧重做分支失效 */
  const recordStructuralHistory = useCallback((label: string, before: StructuralSnapshot) => {
    const editor = editorRef.current;
    const after = captureStructuralSnapshot(shapesRef.current, edgesRef.current);
    const diffs = diffStructuralSnapshots(before, after);
    if (!diffs) {
      return;
    }
    if (editor) {
      flushTldrawPendingHistory(editor);
      clearTldrawRedoHistory(editor);
    }
    clearStructuralRedo();
    const stack = structuralUndoStackRef.current;
    stack.push({
      label,
      undo: diffs.undo,
      redo: diffs.redo,
      tldrawUndoDepth: editor ? getTldrawUndoDepth(editor) : 0,
      redoOrder: 0
    });
    if (editor) {
      tldrawHistorySignatureRef.current = getTldrawHistorySignature(editor);
    }
    let historyItems = 0;
    for (const entry of stack) {
      historyItems += structuralHistoryEntrySize(entry);
    }
    // 始终保留最新一条；条数超限或超大补丁总量超限时淘汰最旧记录
    while (stack.length > 1
      && (stack.length > MAX_STRUCTURAL_HISTORY || historyItems > MAX_STRUCTURAL_HISTORY_ITEMS)) {
      const removed = stack.shift();
      if (removed) {
        historyItems -= structuralHistoryEntrySize(removed);
      }
    }
  }, [clearStructuralRedo]);

  /** 当前可视区域是否已经落在上次同步覆盖的带缓冲范围内 */
  const isViewportCovered = useCallback((editor: TldrawEditor) => {
    const last = lastSyncedViewportRef.current;
    if (!last) {
      return false;
    }
    const bounds = editor.getViewportPageBounds();
    return bounds.minX >= last.minX && bounds.minY >= last.minY
      && bounds.maxX <= last.maxX && bounds.maxY <= last.maxY;
  }, []);

  /** 图片 shape 对应的后端 Asset id：优先 shape id，其次 tldraw asset meta，最后按图片 URL 匹配 */
  const resolveImageAssetId = useCallback((editor: TldrawEditor, shape: { id: string; props: Record<string, unknown> }) => {
    const assetIds = new Set(assetsRef.current.map((asset) => asset.id));
    const rawId = String(shape.id).replace(/^shape:/, "");
    if (assetIds.has(rawId)) {
      return rawId;
    }
    const tldrawAsset = shape.props.assetId
      ? editor.getAsset(shape.props.assetId as never) as { meta?: { fileId?: unknown }; props?: { src?: string } } | undefined
      : undefined;
    const meta = tldrawAsset?.meta;
    if (typeof meta?.fileId === "string" && assetIds.has(meta.fileId)) {
      return meta.fileId;
    }
    const src = typeof shape.props.url === "string" ? shape.props.url : tldrawAsset?.props?.src;
    if (typeof src === "string") {
      const matched = assetsRef.current.find((asset) => src === api.assetContentUrl(boardId, asset.id));
      if (matched) {
        return matched.id;
      }
    }
    return null;
  }, [boardId]);

  /** 画布上是否已有引用该后端图片资产的 image shape，避免刷新后重复生成 */
  const hasAssetShape = useCallback((editor: TldrawEditor, assetId: string) => {
    if (editor.getShape(createShapeId(assetId))) {
      return true;
    }
    const assetRecordId = `asset:${assetId}`;
    const url = api.assetContentUrl(boardId, assetId);
    return editor.getCurrentPageShapes().some((shape) => {
      if (shape.type !== "image") {
        return false;
      }
      const props = shape.props as { assetId?: string; url?: string };
      return props.assetId === assetRecordId || props.url === url;
    });
  }, [boardId]);

  /**
   * 把后端规范化自由元素/绑定写回 tldraw store。
   * 图片元素按后端 assets 重建稳定的 tldraw asset record，并把老 assetId 改写到稳定 id，
   * 避免离开页面再回来时 tldraw 资产引用丢失。
   */
  const syncCanvasElements = useCallback(async (
    editor: TldrawEditor,
    targetBoardId: string,
    elements: BoardCanvasElement[],
    bindings: BoardCanvasBinding[]
  ) => {
    const assetById = new Map(assetsRef.current.map((asset) => [asset.id, asset]));
    const records: unknown[] = [];
    const currentElementIds = new Set<string>();
    for (const element of elements) {
      let record: Record<string, unknown>;
      try {
        record = JSON.parse(element.recordJson) as Record<string, unknown>;
      } catch {
        continue;
      }
      if (!record || typeof record !== "object") {
        continue;
      }
      if (!record.typeName) {
        record.typeName = "shape";
      }
      if (record.typeName !== "shape" || typeof record.id !== "string") {
        continue;
      }
      currentElementIds.add(record.id);
      if (record.type === "image" || element.elementType === "image") {
        const rawId = record.id.replace(/^shape:/, "");
        const serverAssetId = element.assetId ?? (assetById.has(rawId) ? rawId : null);
        const serverAsset = serverAssetId ? assetById.get(serverAssetId) : undefined;
        if (serverAsset) {
          const assetRecordId = `asset:${serverAsset.id}`;
          const src = api.assetContentUrl(targetBoardId, serverAsset.id);
          if (!editor.getAsset(assetRecordId as never)) {
            editor.createAssets([{
              id: assetRecordId,
              typeName: "asset",
              type: "image",
              props: {
                name: serverAsset.id,
                src,
                w: serverAsset.width ?? 512,
                h: serverAsset.height ?? 512,
                mimeType: serverAsset.mimeType,
                isAnimated: false
              },
              meta: { boardId: targetBoardId, fileId: serverAsset.id }
            } as never]);
          }
          record.props = {
            ...(record.props as Record<string, unknown> | undefined),
            assetId: assetRecordId,
            url: src
          };
        }
      }
      records.push(record);
    }
    const currentBindingIds = new Set<string>();
    for (const binding of bindings) {
      let record: Record<string, unknown>;
      try {
        record = JSON.parse(binding.recordJson) as Record<string, unknown>;
      } catch {
        continue;
      }
      if (!record || typeof record !== "object") {
        continue;
      }
      if (!record.typeName) {
        record.typeName = "binding";
      }
      if (record.typeName !== "binding" || typeof record.id !== "string") {
        continue;
      }
      currentBindingIds.add(record.id);
      records.push(record);
    }
    if (records.length > 0) {
      editor.run(() => {
        editor.store.put(records as never);
      }, { history: "ignore" });
    }

    // 清理服务端已经删除的自由元素/绑定；只处理曾从服务端加载过的 id，避免误删尚未保存的手绘内容
    const structuredFullIds = new Set<string>();
    for (const shape of shapesRef.current) {
      structuredFullIds.add(`shape:${shape.id}`);
    }
    for (const edge of edgesRef.current) {
      structuredFullIds.add(`shape:${edge.id}`);
    }
    const removedShapes = [...knownFreeShapeIdsRef.current].filter((id) =>
      !currentElementIds.has(id) && !structuredFullIds.has(id) && editor.getShape(id as never)
    );
    if (removedShapes.length > 0) {
      deleteShapesForced(editor, removedShapes as never);
    }
    const structuredEdgeIds = new Set(edgesRef.current.map((edge) => `shape:${edge.id}`));
    const removedBindings = [...knownFreeBindingIdsRef.current].filter((id) => {
      if (currentBindingIds.has(id)) {
        return false;
      }
      const binding = editor.getBinding(id as never);
      return Boolean(binding) && !structuredEdgeIds.has(binding?.fromId ?? "");
    });
    if (removedBindings.length > 0) {
      editor.deleteBindings(removedBindings as never);
    }
    knownFreeShapeIdsRef.current = currentElementIds;
    knownFreeBindingIdsRef.current = currentBindingIds;
    return records.length;
  }, []);

  /**
   * 判断是否是撤销恢复出来的结构化幽灵节点：
   * UUID 形式的结构类型图形（geo/mindmap-node/arrow/mindmap-edge）本应全部来自后端结构，
   * 一旦不在后端结构集合中、也不是从服务端加载的自由元素，就是被 Ctrl+Z 恢复出来的幽灵。
   */
  const isGhostStructuredShape = useCallback(
    (shape: { id: string; type: string }, structuredShapeIds: Set<string>) => {
      if (structuredShapeIds.has(shape.id)) {
        return false;
      }
      if (shape.type !== "geo" && shape.type !== "mindmap-node"
        && shape.type !== "arrow" && shape.type !== "mindmap-edge") {
        return false;
      }
      const rawId = String(shape.id).replace(/^shape:/, "");
      return UUID_PATTERN.test(rawId) && !knownFreeShapeIdsRef.current.has(String(shape.id));
    },
    []
  );

  /** 收集当前全部自由元素包围盒（用于封面锚点/空画布判断，自由元素不受视口裁剪影响） */
  const collectFreeElementRects = useCallback((editor: TldrawEditor): CoverRect[] => {
    const structuredShapeIds = new Set<string>();
    for (const shape of shapesRef.current) {
      structuredShapeIds.add(`shape:${shape.id}`);
    }
    for (const edge of edgesRef.current) {
      structuredShapeIds.add(`shape:${edge.id}`);
    }
    const rects: CoverRect[] = [];
    for (const shape of editor.getCurrentPageShapes()) {
      if (structuredShapeIds.has(shape.id)) {
        continue;
      }
      if (isGhostStructuredShape({ id: String(shape.id), type: shape.type }, structuredShapeIds)) {
        continue;
      }
      const bounds = editor.getShapePageBounds(shape.id);
      if (!bounds) {
        continue;
      }
      rects.push({ x: bounds.minX, y: bounds.minY, width: bounds.width, height: bounds.height });
    }
    return rects;
  }, [isGhostStructuredShape]);

  /** 服务端保存响应返回的元素版本号：整体替换本地版本表（包含本次新插入的元素） */
  const applyServerElementVersions = useCallback(
    (versions: { elementId: string; version: number }[]) => {
      const next = new Map<string, number>();
      for (const item of versions) {
        next.set(item.elementId, item.version);
      }
      serverElementVersionsRef.current = next;
    },
    []
  );

  /**
   * 从 tldraw store 提取自由 shape / binding，结构化节点与连线不重复写入规范表。
   * 撤销恢复出的 UUID 结构化幽灵节点不进入保存载荷，并从 store 中回收。
   * 已存在的自由元素带上服务端版本号，供后端做逐元素乐观锁校验。
   */
  const collectCanvasPayload = useCallback((editor: TldrawEditor) => {
    const structuredShapeIds = new Set<string>();
    for (const shape of shapesRef.current) {
      structuredShapeIds.add(`shape:${shape.id}`);
    }
    for (const edge of edgesRef.current) {
      structuredShapeIds.add(`shape:${edge.id}`);
    }
    const elements: BoardCanvasElement[] = [];
    const bindings: BoardCanvasBinding[] = [];
    const records = editor.store.allRecords();
    const ghostIds = new Set<string>();
    const ghostShapeIds: ReturnType<typeof createShapeId>[] = [];
    for (const record of records) {
      if (record.typeName !== "shape") {
        continue;
      }
      if (structuredShapeIds.has(record.id)) {
        continue;
      }
      const shape = record as typeof record & { type: string; x: number; y: number; props: Record<string, unknown> };
      if (isGhostStructuredShape({ id: String(shape.id), type: shape.type }, structuredShapeIds)) {
        ghostIds.add(String(shape.id));
        ghostShapeIds.push(shape.id as ReturnType<typeof createShapeId>);
        continue;
      }
      const props = shape.props ?? {};
      const width = typeof props.w === "number" ? props.w : null;
      const height = typeof props.h === "number" ? props.h : null;
      const assetId = shape.type === "image"
        ? resolveImageAssetId(editor, { id: String(shape.id), props })
        : null;
      const elementId = String(shape.id);
      const version = serverElementVersionsRef.current.get(elementId);
      elements.push({
        elementId,
        elementType: shape.type,
        recordJson: JSON.stringify(record),
        x: typeof shape.x === "number" ? shape.x : null,
        y: typeof shape.y === "number" ? shape.y : null,
        width,
        height,
        assetId,
        ...(version !== undefined ? { version } : {})
      });
    }
    for (const record of records) {
      if (record.typeName !== "binding") {
        continue;
      }
      const binding = record as typeof record & { fromId: string; type: string };
      // 结构化连线重建出的 binding 由后端 edges 决定，不作为自由绑定持久化
      if (structuredShapeIds.has(binding.fromId) || ghostIds.has(binding.fromId)) {
        continue;
      }
      bindings.push({
        bindingId: String(record.id),
        bindingType: binding.type,
        recordJson: JSON.stringify(record)
      });
    }
    if (ghostShapeIds.length > 0) {
      // 回收幽灵节点时不触发保存监听，避免回收动作再次排一次保存
      suppressEditorEventsRef.current += 1;
      try {
        deleteShapesForced(editor, ghostShapeIds);
      } finally {
        suppressEditorEventsRef.current -= 1;
      }
    }
    return { elements, bindings };
  }, [isGhostStructuredShape, resolveImageAssetId]);

  /** 把统一增量合并进本地完整结构化数据，并更新标题/删除集合相关缓存 */
  const mergeMutationIntoRefs = useCallback((delta: BoardMutationDelta) => {
    const removedShapes = new Set(delta.removedShapeIds ?? []);
    const removedEdges = new Set(delta.removedEdgeIds ?? []);
    const nextShapes = mergeShapesById(shapesRef.current, delta.changedShapes)
      .filter((shape) => !removedShapes.has(shape.id));
    const nextEdges = mergeEdgesById(edgesRef.current, delta.changedEdges)
      .filter((edge) => !removedEdges.has(edge.id));
    shapesRef.current = nextShapes;
    edgesRef.current = nextEdges;
    backendShapeIdsRef.current = new Set(nextShapes.map((shape) => shape.id));
    for (const shape of delta.changedShapes) {
      backendTitleRef.current.set(shape.id, shape.title);
    }
    for (const id of removedShapes) {
      backendTitleRef.current.delete(id);
      syncedShapeRef.current.delete(id);
    }
    for (const id of removedEdges) {
      syncedShapeRef.current.delete(id);
    }
    // 自由元素/绑定 id 不能与结构 id 冲突：被删除的结构 id 不再从 known 集合误判
    for (const id of removedShapes) {
      knownCanvasIdsRef.current.delete(id);
    }
    for (const id of removedEdges) {
      knownCanvasIdsRef.current.delete(id);
    }
    return { nextShapes, nextEdges, removedShapes, removedEdges };
  }, []);

  type ApplyMutationOptions = {
    /** 布局风格切换时使用响应里的新风格同步，不等 React props 更新 */
    layoutStyle?: BoardLayoutStyle;
    /** 文字编辑期间暂存增量，编辑结束后统一应用 */
    deferIfEditing?: boolean;
    /** 结构操作标签：传入时自动把本次增量的前后差异记入结构撤销栈 */
    historyLabel?: string;
    /** 跳过自动记录（批量或外部驱动的结构操作由调用方处理） */
    skipHistory?: boolean;
  };

  /** 只有当前画布编辑器仍挂载且已水合时才把 revision 写回全局 store，避免旧画布晚到的响应污染新画布 */
  const notifyRevisionChange = useCallback((revision: number) => {
    if (!mountedRef.current || hydratedBoardRef.current !== boardId) {
      return;
    }
    onRevisionChange?.(revision);
  }, [boardId, onRevisionChange]);

  /**
   * 应用一次手动修改增量：合并结构化数据、同步 tldraw、清理删除元素。
   * 视口裁剪下 changedShapes 里视口外的节点只更新 Zustand，不写入 tldraw。
   */
  const applyBoardMutationInternal = useCallback(async (delta: BoardMutationDelta, options: ApplyMutationOptions = {}) => {
    // 已卸载或已切到别的画布：旧画布晚到的响应直接丢弃，不能改写新画布的 store 与 revision
    if (!mountedRef.current || hydratedBoardRef.current !== boardId) {
      return;
    }
    // 乱序到达的旧响应直接丢弃，既不能覆盖较新的本地状态，也不能把 revision 写回旧值
    if (delta.revision !== undefined && delta.revision < boardRevisionRef.current) {
      return;
    }
    const editor = editorRef.current;
    if (options.deferIfEditing && editor?.getEditingShapeId()) {
      deferredMutationRef.current = combineBoardDeltas(deferredMutationRef.current, delta);
      return;
    }
    if (delta.revision !== undefined) {
      boardRevisionRef.current = Math.max(boardRevisionRef.current, delta.revision);
      notifyRevisionChange(delta.revision);
      // 结构修改后 60s 空闲触发一次封面刷新
      scheduleIdleCoverRef.current();
    }
    const historyBefore = options.historyLabel && !options.skipHistory
      ? captureStructuralSnapshot(shapesRef.current, edgesRef.current)
      : null;
    const merged = mergeMutationIntoRefs(delta);
    onBoardMutation(delta);
    if (historyBefore && options.historyLabel) {
      recordStructuralHistory(options.historyLabel, historyBefore);
    }
    if (!editor) {
      return;
    }
    const style = options.layoutStyle ?? layoutStyleRef.current;
    suppressEditorEventsRef.current += 1;
    try {
      const removeIds = [...merged.removedShapes, ...merged.removedEdges]
        .map((id) => createShapeId(id))
        .filter((id) => editor.getShape(id) != null);
      if (removeIds.length > 0) {
        deleteShapesForced(editor, removeIds);
      }
      const editingRaw = editor.getEditingShapeId()
        ? String(editor.getEditingShapeId()).replace(/^shape:/, "")
        : null;
      const pendingIds = pendingShapeSyncRef.current;
      const syncShapes = delta.changedShapes.filter((shape) => !pendingIds.has(shape.id) && shape.id !== editingRaw);
      const syncEdges = delta.changedEdges.filter((edge) =>
        !pendingIds.has(edge.fromShapeId) && !pendingIds.has(edge.toShapeId));
      const viewport = renderViewportForEditor(editor);
      await syncGraphDelta(editor, syncShapes, syncEdges, merged.nextShapes, merged.nextEdges, style, {
        viewport,
        baseline: syncedShapeRef.current,
        // 封面/整图导出期间只更新视口内节点，不能删除水合出来供导出的视口外节点
        keepExisting: visualExportActiveRef.current > 0
      });
      if (!mountedRef.current || hydratedBoardRef.current !== boardId) {
        return;
      }
      seedSyncedShapes(editor);
      lastSyncedViewportRef.current = viewport;
    } finally {
      suppressEditorEventsRef.current -= 1;
    }
  }, [boardId, mergeMutationIntoRefs, notifyRevisionChange, onBoardMutation, recordStructuralHistory, seedSyncedShapes]);

  /** 应用文字编辑结束后暂存的增量 */
  const flushDeferredMutation = useCallback(() => {
    const pending = deferredMutationRef.current;
    if (!pending) {
      return Promise.resolve();
    }
    deferredMutationRef.current = null;
    return applyBoardMutationInternal(pending);
  }, [applyBoardMutationInternal]);

  /** 视口变化后补载当前可视区域的结构化节点，并移出缓冲区外的旧节点 */
  const syncStructuredViewport = useCallback(async () => {
    const editor = editorRef.current;
    if (!editor || !mountedRef.current || hydratedBoardRef.current !== boardId || importLockedRef.current) {
      return;
    }
    if (visualExportActiveRef.current > 0) {
      pendingViewportSyncRef.current = true;
      return;
    }
    const viewport = renderViewportForEditor(editor);
    suppressEditorEventsRef.current += 1;
    try {
      await syncGraphVisuals(editor, shapesRef.current, edgesRef.current, layoutStyleRef.current, {
        viewport,
        baseline: syncedShapeRef.current
      });
      if (!mountedRef.current || hydratedBoardRef.current !== boardId) {
        return;
      }
      seedSyncedShapes(editor);
      lastSyncedViewportRef.current = viewport;
    } finally {
      suppressEditorEventsRef.current -= 1;
    }
  }, [boardId, seedSyncedShapes]);

  /** 相机变化后防抖补载视口；当前视口仍在已同步缓冲范围内时跳过 */
  const scheduleViewportSync = useCallback(() => {
    const editor = editorRef.current;
    if (!editor || !mountedRef.current || importLockedRef.current) {
      return;
    }
    if (visualExportActiveRef.current > 0) {
      pendingViewportSyncRef.current = true;
      return;
    }
    if (isViewportCovered(editor)) {
      return;
    }
    if (viewportSyncTimerRef.current != null) {
      window.clearTimeout(viewportSyncTimerRef.current);
    }
    viewportSyncTimerRef.current = window.setTimeout(() => {
      viewportSyncTimerRef.current = null;
      if (visualExportActiveRef.current > 0) {
        pendingViewportSyncRef.current = true;
        return;
      }
      void syncStructuredViewport();
    }, VIEWPORT_SYNC_DELAY_MS);
  }, [isViewportCovered, syncStructuredViewport]);

  // 合并 AI 生成图片资产到画布（以 image shape 渲染，id=shape:<assetId> 去重）
  const mergeAssets = useCallback(async (editor: TldrawEditor, boardAssets: BoardAsset[]) => {
    let added = 0;
    for (const asset of boardAssets) {
      if (hasAssetShape(editor, asset.id)) {
        continue;
      }
      const shapeId = createShapeId(asset.id);
      const url = api.assetContentUrl(boardId, asset.id);
      const tldrawAsset = await editor.getAssetForExternalContent({ type: "url", url });
      if (!tldrawAsset) {
        continue;
      }
      editor.createAssets([tldrawAsset]);
      const base = viewportPlacement(editor, addPlacementRef.current++);
      editor.createShape({
        id: shapeId,
        type: "image",
        x: base.x,
        y: base.y,
        props: {
          w: 512,
          h: 512,
          playing: false,
          url,
          assetId: tldrawAsset.id,
          crop: null,
          flipX: false,
          flipY: false,
          altText: "AI 生成图片"
        }
      });
      added += 1;
    }
    return added;
  }, [boardId, hasAssetShape]);

  const [editorReady, setEditorReady] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [importBusy, setImportBusy] = useState(false);
  const [exportImageCount, setExportImageCount] = useState(0);
  const [saveStatus, setSaveStatus] = useState<SaveStatus>("idle");
  const [message, setMessage] = useState("滚轮/中键拖动平移画布，滚轮缩放已改为平移；选中元素按 Delete 删除");

  edgesRef.current = edges;
  shapesRef.current = shapes;
  canvasElementsRef.current = canvasElements;
  canvasBindingsRef.current = canvasBindings;
  assetsRef.current = assets;
  filesRef.current = files;
  if (knownCanvasBoardRef.current !== boardId) {
    knownCanvasBoardRef.current = boardId;
    knownCanvasIdsRef.current = new Set();
    knownFreeShapeIdsRef.current = new Set();
    knownFreeBindingIdsRef.current = new Set();
  }
  backendShapeIdsRef.current = new Set(shapes.map((shape) => shape.id));
  const structuredRecordIds = new Set<string>();
  for (const shape of shapes) {
    structuredRecordIds.add(`shape:${shape.id}`);
    knownCanvasIdsRef.current.add(shape.id);
  }
  for (const edge of edges) {
    structuredRecordIds.add(`shape:${edge.id}`);
  }
  structuredRecordIdsRef.current = structuredRecordIds;
  for (const edge of edges) {
    knownCanvasIdsRef.current.add(edge.id);
  }
  for (const asset of assets) {
    knownCanvasIdsRef.current.add(asset.id);
  }
  // 后端标题只在 shapes 变化时重建索引，避免每次 store 事件都扫描全部节点
  useEffect(() => {
    backendTitleRef.current = new Map(shapes.map((shape) => [shape.id, shape.title]));
  }, [shapes]);
  // 是否存在正在执行的计划任务：渲染期同步到 ref，供保存监听即时判断
  const planActive = tasks.some((task) => task.type === "AGENT_PLAN" && ACTIVE_TASK_STATUSES.has(task.status));
  planActiveRef.current = planActive;

  // 封面刷新策略：手动按钮 / 退出画布 / AI 任务收尾 / 覆盖导入完成时刷新，
  // 自动路径只在内容 revision 变化且满足最小间隔（或空闲 60s）时触发，不再每次保存都上传。
  const coverBusyRef = useRef(false);
  const coverPromiseRef = useRef<Promise<void> | null>(null);
  const lastCoverRevisionRef = useRef<number | null>(null);
  const lastCoverAttemptAtRef = useRef(0);
  const coverHasCoverRef = useRef(Boolean(hasCover));
  const coverBaselineBoardRef = useRef<string | null>(null);
  const idleCoverTimerRef = useRef<number | null>(null);
  if (coverBaselineBoardRef.current !== boardId && boardRevision !== undefined) {
    coverBaselineBoardRef.current = boardId;
    lastCoverRevisionRef.current = hasCover ? boardRevision : null;
    coverHasCoverRef.current = Boolean(hasCover);
  }

  /**
   * 临时水合结构化节点后执行整张导出/封面渲染，结束后恢复当前视口裁剪状态。
   * viewport 为 null 时水合全部节点（整张导出）；传区间时只补载该区域附近节点且保留当前视口已挂载节点，
   * 避免大画布生成封面时把整张画布塞进 tldraw 阻塞主线程。
   * 水合期间递增 visualExportActiveRef，阻止相机防抖/定时视口同步在异步导出时删除待渲染节点。
   */
  const runWithHydration = useCallback(<T,>(editor: TldrawEditor, viewport: GraphViewport | null,
      action: () => Promise<T>): Promise<T> => {
    const run = async (): Promise<T> => {
      if (!mountedRef.current || hydratedBoardRef.current !== boardId) {
        return undefined as T;
      }
      const allShapes = shapesRef.current;
      const allEdges = edgesRef.current;
      const style = layoutStyleRef.current;
      visualExportActiveRef.current += 1;
      suppressEditorEventsRef.current += 1;
      try {
        await syncGraphVisuals(editor, allShapes, allEdges, style,
          viewport ? { viewport, keepExisting: true } : {});
        return await action();
      } finally {
        try {
          if (mountedRef.current && hydratedBoardRef.current === boardId) {
            const visibleViewport = renderViewportForEditor(editor);
            await syncGraphVisuals(editor, allShapes, allEdges, style, {
              viewport: visibleViewport,
              baseline: syncedShapeRef.current
            });
            if (mountedRef.current && hydratedBoardRef.current === boardId) {
              seedSyncedShapes(editor);
              lastSyncedViewportRef.current = visibleViewport;
            }
          }
        } finally {
          suppressEditorEventsRef.current -= 1;
          visualExportActiveRef.current = Math.max(0, visualExportActiveRef.current - 1);
          if (pendingViewportSyncRef.current && visualExportActiveRef.current === 0
              && mountedRef.current && !importLockedRef.current) {
            pendingViewportSyncRef.current = false;
            scheduleViewportSync();
          }
        }
      }
    };
    // 同一时间只允许一个水合任务，避免两次导出/封面互相删除对方刚水合的节点
    const next = visualExportQueueRef.current.catch(() => undefined).then(run);
    visualExportQueueRef.current = next.catch(() => undefined);
    return next;
  }, [boardId, scheduleViewportSync, seedSyncedShapes]);

  const withFullCanvasHydrated = useCallback(<T,>(editor: TldrawEditor, action: () => Promise<T>): Promise<T> =>
    runWithHydration(editor, null, action), [runWithHydration]);

  const updateCover = useCallback((force = false, ignoreInterval = false): Promise<void> => {
    const editor = editorRef.current;
    if (!editor || !mountedRef.current || hydratedBoardRef.current !== boardId
        || editor.getEditingShapeId() || isSubtreeDragActive(editor)) {
      return Promise.resolve();
    }
    if (coverBusyRef.current) {
      const running = coverPromiseRef.current ?? Promise.resolve();
      // 强制刷新或事件驱动刷新等当前任务结束后补做一次，保证拿到最新内容
      return force || ignoreInterval
        ? running.catch(() => undefined).then(() => updateCoverRef.current(force, ignoreInterval))
        : running;
    }
    const revision = boardRevisionRef.current;
    const currentShapes = shapesRef.current;
    const currentEdges = edgesRef.current;
    const freeRects = collectFreeElementRects(editor);
    const empty = isEmptyCanvas(currentShapes, freeRects);
    const decision = decideCoverRefresh({
      force,
      revision,
      lastCoverRevision: lastCoverRevisionRef.current,
      now: Date.now(),
      lastAttemptAt: lastCoverAttemptAtRef.current,
      empty,
      ignoreInterval
    });
    if (decision === "skip") {
      return Promise.resolve();
    }
    if (decision === "delete" && !coverHasCoverRef.current && lastCoverRevisionRef.current === null) {
      // 从未生成过封面且当前为空：无需请求删除
      lastCoverRevisionRef.current = revision;
      return Promise.resolve();
    }
    coverBusyRef.current = true;
    const task = (async () => {
      try {
        lastCoverAttemptAtRef.current = Date.now();
        if (decision === "delete") {
          await api.deleteCover(boardId);
          coverHasCoverRef.current = false;
          lastCoverRevisionRef.current = revision;
          if (force) {
            setMessage("画布已清空，封面已清除");
          }
          return;
        }
        const coverInput = { shapes: currentShapes, edges: currentEdges, freeRects };
        const bounds = computeCoverBounds(coverInput);
        if (!bounds) {
          lastCoverRevisionRef.current = revision;
          return;
        }
        const anchor = chooseCoverAnchorWithId(coverInput);
        // 封面口径：只临时水合封面视口附近的结构化节点并保留当前视口已挂载节点，
        // 以最靠右的中心节点真实渲染包围盒为中心裁剪，不依赖当前相机且不被视口裁剪/并发同步裁掉中心节点
        const hydrationRegion = coverExportViewport(bounds);
        const result = await runWithHydration(editor, hydrationRegion, async () => {
          if (!mountedRef.current) {
            return null;
          }
          const anchorShapeId = anchor?.shapeId ? createShapeId(anchor.shapeId) : null;
          const actualAnchor = anchorShapeId ? editor.getShapePageBounds(anchorShapeId) : undefined;
          const finalBounds = actualAnchor
            ? fitCoverBoundsToAnchor(bounds, {
                x: actualAnchor.minX,
                y: actualAnchor.minY,
                width: actualAnchor.width,
                height: actualAnchor.height
              })
            : bounds;
          const exportViewport = coverExportViewport(finalBounds);
          const exportIds = editor.getCurrentPageShapes()
            .filter((shape) => {
              const pageBounds = editor.getShapePageBounds(shape.id);
              return pageBounds !== undefined
                && rectIntersectsViewport(
                  { x: pageBounds.minX, y: pageBounds.minY, width: pageBounds.width, height: pageBounds.height },
                  exportViewport
                );
            })
            .map((shape) => shape.id);
          if (exportIds.length === 0) {
            return null;
          }
          return editor.toImage(exportIds, {
            format: "png",
            pixelRatio: 1,
            background: true,
            bounds: new Box(finalBounds.x, finalBounds.y, finalBounds.width, finalBounds.height),
            padding: 0
          });
        });
        if (!result) {
          lastCoverRevisionRef.current = revision;
          return;
        }
        const bitmap = await createImageBitmap(result.blob);
        const scale = Math.min(1, 640 / bitmap.width, 400 / bitmap.height);
        const canvas = document.createElement("canvas");
        canvas.width = Math.max(1, Math.round(bitmap.width * scale));
        canvas.height = Math.max(1, Math.round(bitmap.height * scale));
        const context = canvas.getContext("2d");
        if (!context) {
          throw new Error("封面生成失败");
        }
        context.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
        const blob = await new Promise<Blob>((resolve, reject) => {
          canvas.toBlob((value) => {
            if (value) {
              resolve(value);
            } else {
              reject(new Error("封面生成失败"));
            }
          }, "image/png");
        });
        await api.uploadCover(boardId, blob);
        coverHasCoverRef.current = true;
        lastCoverRevisionRef.current = revision;
        if (force) {
          setMessage("画布封面已更新");
        }
      } catch (error) {
        lastCoverAttemptAtRef.current = Date.now();
        console.warn(decision === "delete" ? "删除画布封面失败" : "更新画布封面失败", error);
        if (force) {
          setMessage(decision === "delete" ? "封面清除失败，请稍后重试" : "封面更新失败，请稍后重试");
        }
      } finally {
        coverBusyRef.current = false;
        coverPromiseRef.current = null;
      }
    })();
    coverPromiseRef.current = task;
    return task;
  }, [boardId, collectFreeElementRects, runWithHydration]);
  updateCoverRef.current = updateCover;

  /** 最后一次编辑/保存后空闲 60s 再刷新封面（期间有新编辑会重新计时） */
  const scheduleIdleCover = useCallback(() => {
    if (idleCoverTimerRef.current != null) {
      window.clearTimeout(idleCoverTimerRef.current);
    }
    idleCoverTimerRef.current = window.setTimeout(() => {
      idleCoverTimerRef.current = null;
      void updateCover(false);
    }, COVER_IDLE_DELAY_MS);
  }, [updateCover]);
  scheduleIdleCoverRef.current = scheduleIdleCover;

  /** 收到 409 冲突时丢弃本地未保存修改，通知父组件重新拉取服务端最新画布并重载 */
  const triggerConflictReload = useCallback((): Promise<void> => {
    if (conflictReloadPromiseRef.current) {
      return conflictReloadPromiseRef.current;
    }
    dirtyRef.current = false;
    pendingSaveRef.current = false;
    pendingShapeSyncRef.current.clear();
    deferredMutationRef.current = null;
    if (shapeSyncTimerRef.current != null) {
      window.clearTimeout(shapeSyncTimerRef.current);
      shapeSyncTimerRef.current = null;
    }
    if (saveTimerRef.current != null) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
    if (retryTimerRef.current != null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    const task = (async () => {
      try {
        await onConflict();
      } catch {
        setMessage("画布最新内容加载失败，请刷新页面重试");
      } finally {
        conflictReloadPromiseRef.current = null;
      }
    })();
    conflictReloadPromiseRef.current = task;
    return task;
  }, [onConflict]);

  /** 统一处理结构/保存错误：409 触发冲突重载并返回 true，其余只展示错误信息 */
  const reportMutationError = useCallback((error: unknown, fallback: string): boolean => {
    if (isApiConflict(error)) {
      setMessage("画布内容已在其他窗口更新，正在重新加载");
      void triggerConflictReload();
      return true;
    }
    setMessage(error instanceof Error ? error.message : fallback);
    return false;
  }, [triggerConflictReload]);

  /** 把当前挂起的结构化节点编辑一次性提交给后端，按顺序合并响应里的重排增量 */
  const runPendingShapeUpdates = useCallback((): Promise<void> => {
    const previous = shapeSavePromiseRef.current;
    let tracked: Promise<void>;
    tracked = (async () => {
      // 上一轮在途请求完成后再收集本轮挂起项，避免两轮请求携带同一个 expectedRevision 触发 409
      if (previous) {
        await previous.catch(() => undefined);
      }
      const updates = [...pendingShapeSyncRef.current];
      pendingShapeSyncRef.current.clear();
      if (updates.length === 0) {
        return;
      }
      let collected: BoardMutationDelta | null = null;
      let abortedByConflict = false;
      for (const [id, update] of updates) {
        if (abortedByConflict) {
          break;
        }
        try {
          const response = await api.updateShape(id, {
            ...update,
            expectedRevision: boardRevisionRef.current
          });
          // 连续提交多个节点编辑时立即推进 revision，避免第二个请求仍带旧版本
          if (response.revision !== undefined) {
            boardRevisionRef.current = Math.max(boardRevisionRef.current, response.revision);
            notifyRevisionChange(response.revision);
          }
          collected = combineBoardDeltas(collected, response);
        } catch (error) {
          if (reportMutationError(error, "节点保存失败")) {
            abortedByConflict = true;
          }
        }
      }
      if (!collected) {
        return;
      }
      const editor = editorRef.current;
      if (editor?.getEditingShapeId()) {
        deferredMutationRef.current = combineBoardDeltas(deferredMutationRef.current, collected);
        return;
      }
      await applyBoardMutationInternal(collected);
    })().finally(() => {
      if (shapeSavePromiseRef.current === tracked) {
        shapeSavePromiseRef.current = null;
      }
    });
    shapeSavePromiseRef.current = tracked;
    return tracked;
  }, [applyBoardMutationInternal, notifyRevisionChange, reportMutationError]);

  /** 等待所有挂起/在途的节点编辑落库（导出、导入、AI 提交前调用） */
  const flushPendingShapeEdits = useCallback(async () => {
    if (shapeSyncTimerRef.current != null) {
      window.clearTimeout(shapeSyncTimerRef.current);
      shapeSyncTimerRef.current = null;
    }
    for (let guard = 0; guard < 20; guard++) {
      if (pendingShapeSyncRef.current.size > 0) {
        await runPendingShapeUpdates();
      } else if (shapeSavePromiseRef.current) {
        await shapeSavePromiseRef.current;
      } else {
        return;
      }
    }
  }, [runPendingShapeUpdates]);

  /** 串行执行结构请求（新建/删除/排序/折叠/撤销重做）：连续操作按顺序提交，避免响应乱序覆盖画布 */
  const enqueueCreate = useCallback((run: () => Promise<void>) => {
    const next = createQueueRef.current
      .catch(() => undefined)
      .then(async () => {
        // 结构操作前先落盘挂起的节点编辑，避免后端按旧尺寸/旧 revision 重排或直接 409
        await flushPendingShapeEdits();
        await run();
      });
    createQueueRef.current = next.catch(() => undefined);
    return next;
  }, [flushPendingShapeEdits]);

  /**
   * 保存自由元素/绑定：携带 expectedRevision 与逐元素 version，成功后写回最新 revision 与元素版本。
   * 失败时进入指数退避自动重试（2s/4s/8s/16s/30s 封顶），成功后重置；409 冲突改为重载服务端最新画布。
   * 返回是否保存成功。
   */
  const saveCanvasState = useCallback(async (force = false): Promise<boolean> => {
    const editor = editorRef.current;
    if (!editor) {
      return true;
    }
    if (!force && !dirtyRef.current && !pendingSaveRef.current) {
      return true;
    }
    if (saveInFlightRef.current) {
      await saveInFlightRef.current;
      if (!force && !dirtyRef.current && !pendingSaveRef.current) {
        return true;
      }
    }

    const version = editVersionRef.current;
    const task = (async (): Promise<boolean> => {
      try {
        if (retryTimerRef.current != null) {
          window.clearTimeout(retryTimerRef.current);
          retryTimerRef.current = null;
        }
        const payload = collectCanvasPayload(editor);
        const response = await api.saveBoardCanvas(boardId, {
          expectedRevision: boardRevisionRef.current,
          elements: payload.elements,
          bindings: payload.bindings
        });
        applyServerElementVersions(response.elementVersions);
        if (response.revision !== undefined) {
          boardRevisionRef.current = Math.max(boardRevisionRef.current, response.revision);
          notifyRevisionChange(response.revision);
        }
        if (editVersionRef.current === version) {
          dirtyRef.current = false;
          pendingSaveRef.current = false;
        } else {
          // 保存期间用户又改了画布：保留 dirty，后续防抖会再保存一次
          dirtyRef.current = true;
        }
        retryAttemptRef.current = 0;
        setSaveStatus("saved");
        setMessage("画布已保存");
        scheduleIdleCoverRef.current();
        return true;
      } catch (error) {
        if (isApiConflict(error)) {
          setSaveStatus("idle");
          setMessage("画布内容已在其他窗口更新，正在重新加载");
          void triggerConflictReload();
          return false;
        }
        setSaveStatus("error");
        setMessage("画布保存失败，正在重试");
        scheduleSaveRetryRef.current();
        return false;
      }
    })();
    saveInFlightRef.current = task;
    try {
      return await task;
    } finally {
      if (saveInFlightRef.current === task) {
        saveInFlightRef.current = null;
      }
    }
  }, [applyServerElementVersions, boardId, collectCanvasPayload, notifyRevisionChange, triggerConflictReload]);

  /** 安排下一次保存重试（指数退避，最长 30 秒） */
  const scheduleSaveRetry = useCallback(() => {
    if (retryTimerRef.current != null) {
      return;
    }
    if (!mountedRef.current || importLockedRef.current || planActiveRef.current) {
      return;
    }
    if (!dirtyRef.current && !pendingSaveRef.current) {
      return;
    }
    const attempt = retryAttemptRef.current;
    retryAttemptRef.current = attempt + 1;
    const delay = Math.min(30_000, 2_000 * 2 ** Math.min(attempt, 4));
    retryTimerRef.current = window.setTimeout(() => {
      retryTimerRef.current = null;
      void saveCanvasState();
    }, delay);
  }, [saveCanvasState]);
  scheduleSaveRetryRef.current = scheduleSaveRetry;

  /**
   * 退出画布：等待保存与节点编辑落库，返回是否成功（失败由父组件弹确认阻止离开）。
   * 退出属于事件驱动刷新，按 revision 判断且不受最小间隔限制；
   * 封面按封面区域局部渲染，等待完成可确保编辑器仍挂载时提取样式，工作台也能拿到最新封面。
   */
  const flushForExit = useCallback(async (): Promise<boolean> => {
    if (saveTimerRef.current) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
    if (retryTimerRef.current != null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    if (viewportSyncTimerRef.current != null) {
      window.clearTimeout(viewportSyncTimerRef.current);
      viewportSyncTimerRef.current = null;
    }
    if (idleCoverTimerRef.current != null) {
      window.clearTimeout(idleCoverTimerRef.current);
      idleCoverTimerRef.current = null;
    }
    pendingViewportSyncRef.current = false;
    const editor = editorRef.current;
    if (!editor) {
      return true;
    }
    if (saveInFlightRef.current) {
      await saveInFlightRef.current;
    }
    // 连续点新建节点会串行排队请求：退出前等队列清空，避免旧画布的新建响应在切到别的画布后才回来
    await createQueueRef.current.catch(() => undefined);
    await flushPendingShapeEdits();
    if (dirtyRef.current || pendingSaveRef.current) {
      const saved = await saveCanvasState(true);
      if (!saved || dirtyRef.current || pendingSaveRef.current) {
        return false;
      }
    }
    // 退出属于事件驱动刷新，按 revision 判断且不受最小间隔限制
    await updateCover(false, true).catch(() => undefined);
    return true;
  }, [flushPendingShapeEdits, saveCanvasState, updateCover]);

  useEffect(() => {
    onFlushReady?.(flushForExit);
    return () => onFlushReady?.(null);
  }, [flushForExit, onFlushReady]);

  /**
   * 立即落盘规范化画布（提交 AI 任务/导出导入前调用）。
   * 失败必须抛出，让上层中止提交，避免后端检查点抓到旧数据。
   */
  const flushCanvasState = useCallback(async () => {
    if (saveTimerRef.current) {
      window.clearTimeout(saveTimerRef.current);
      saveTimerRef.current = null;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const version = editVersionRef.current;
    try {
      await flushPendingShapeEdits();
      const payload = collectCanvasPayload(editor);
      const response = await api.saveBoardCanvas(boardId, {
        expectedRevision: boardRevisionRef.current,
        elements: payload.elements,
        bindings: payload.bindings
      });
      applyServerElementVersions(response.elementVersions);
      if (response.revision !== undefined) {
        boardRevisionRef.current = Math.max(boardRevisionRef.current, response.revision);
        notifyRevisionChange(response.revision);
      }
      if (editVersionRef.current === version) {
        dirtyRef.current = false;
        pendingSaveRef.current = false;
      } else {
        dirtyRef.current = true;
      }
      retryAttemptRef.current = 0;
      setSaveStatus("saved");
      setMessage("画布已保存");
      scheduleIdleCoverRef.current();
    } catch (error) {
      if (isApiConflict(error)) {
        setMessage("画布内容已在其他窗口更新，正在重新加载");
        void triggerConflictReload();
        throw error;
      }
      setSaveStatus("error");
      setMessage("画布保存失败，无法提交 AI 任务");
      throw error;
    }
  }, [applyServerElementVersions, boardId, collectCanvasPayload, flushPendingShapeEdits, notifyRevisionChange,
    triggerConflictReload]);

  const queueSave = useCallback(() => {
    if (importLockedRef.current) {
      return;
    }
    if (retryTimerRef.current != null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    editVersionRef.current += 1;
    dirtyRef.current = true;
    // 计划执行期间不写服务端：回退会重建画布，中间快照落库会覆盖恢复结果
    if (planActiveRef.current) {
      pendingSaveRef.current = true;
      return;
    }
    if (saveTimerRef.current) {
      window.clearTimeout(saveTimerRef.current);
    }
    setSaveStatus("saving");
    saveTimerRef.current = window.setTimeout(() => {
      void saveCanvasState();
    }, 1000);
  }, [saveCanvasState]);

  // 提交任务前先落盘快照：后端检查点依赖最新 tldraw 快照，不能拿到 1 秒防抖前的旧数据
  const assistWithCanvas = useCallback(
    async (prompt: string) => {
      await flushCanvasState();
      return onAssist(prompt);
    },
    [flushCanvasState, onAssist]
  );

  useEffect(() => {
    if (!editorReady) {
      return;
    }

    // 已初始化过当前画布则跳过（避免重复 hydration）
    if (hydratedBoardRef.current === boardId) {
      return;
    }

    let cancelled = false;
    const initialize = async () => {
      const editor = editorRef.current;
      if (!editor) {
        return;
      }

      mountedRef.current = false;
      await waitForViewportSize(editor);
      if (cancelled) {
        return;
      }
      const currentEdges = edgesRef.current;
      const currentShapes = shapesRef.current;
      const currentElements = canvasElementsRef.current;
      const currentBindings = canvasBindingsRef.current;

      // 先确定初始相机，再按视口同步结构化节点，避免万节点一次性写入 tldraw
      const importedCamera = takeImportedCamera(boardId);
      if (importedCamera) {
        fittedBoardRef.current = boardId;
        editor.setCamera(importedCamera);
      } else if (fittedBoardRef.current !== boardId) {
        fittedBoardRef.current = boardId;
        applyInitialCamera(editor, currentShapes, currentEdges);
      }
      suppressEditorEventsRef.current += 1;
      try {
        const viewport = renderViewportForEditor(editor);
        await syncGraphVisuals(editor, currentShapes, currentEdges, layoutStyleRef.current, { viewport });
        if (cancelled) {
          return;
        }
        await syncCanvasElements(editor, boardId, currentElements, currentBindings);
        if (cancelled) {
          return;
        }
        const freeIds = freeShapeRawIds(currentElements);
        removeOrphanShapes(editor, currentShapes, currentEdges, assetsRef.current, freeIds, knownCanvasIdsRef.current);
        editor.clearHistory();
        clearStructuralHistory();
        editor.selectNone();
        hydratedBoardRef.current = boardId;
        mountedRef.current = true;
        seedSyncedShapes(editor);
        lastSyncedViewportRef.current = viewport;
      } finally {
        suppressEditorEventsRef.current -= 1;
      }
      const assetAdded = await mergeAssets(editor, assetsRef.current);
      if (cancelled) {
        return;
      }
      if (assetAdded > 0) {
        queueSave();
      }
      setMessage("已载入画布");
    };

    void initialize();

    return () => {
      cancelled = true;
    };
  }, [boardId, boardTitle, clearStructuralHistory, editorReady, mergeAssets, queueSave, seedSyncedShapes,
    syncCanvasElements]);

  // 计划结束时处理执行期间挂起的保存：成功的计划才落盘；
  // 失败/中断时后端已回退画布，由 reloadSignal 载入恢复后的快照，本地状态直接丢弃
  useEffect(() => {
    const wasActive = prevPlanActiveRef.current;
    prevPlanActiveRef.current = planActive;
    if (!wasActive || planActive || !pendingSaveRef.current) {
      return;
    }
    pendingSaveRef.current = false;
    const latestPlan = tasks.find((task) => task.type === "AGENT_PLAN");
    if (latestPlan?.status === "SUCCEEDED") {
      queueSave();
    }
  }, [planActive, queueSave, tasks]);

  // 任务失败/中断后强制重载：丢弃失败前的本地状态，从后端规范表恢复画布
  useEffect(() => {
    if (reloadSignal <= 0 || !editorReady || completedReloadRef.current === reloadSignal) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    let cancelled = false;
    const reload = async () => {
      // 停止保存并丢弃挂起标记，阻止重载过程中的 store 变更回写服务端
      if (saveTimerRef.current) {
        window.clearTimeout(saveTimerRef.current);
        saveTimerRef.current = null;
      }
      if (retryTimerRef.current != null) {
        window.clearTimeout(retryTimerRef.current);
        retryTimerRef.current = null;
      }
      if (shapeSyncTimerRef.current != null) {
        window.clearTimeout(shapeSyncTimerRef.current);
        shapeSyncTimerRef.current = null;
      }
      pendingShapeSyncRef.current.clear();
      deferredMutationRef.current = null;
      retryAttemptRef.current = 0;
      dirtyRef.current = false;
      pendingSaveRef.current = false;
      setSaveStatus("idle");
      mountedRef.current = false;
      await waitForViewportSize(editor);
      if (cancelled) {
        return;
      }
      const importing = skipSaveAfterReloadRef.current;
      // 覆盖导入时导入请求阶段编辑器只读，重载前先恢复可写，否则 tldraw 会跳过重建图形
      if (importing) {
        editor.updateInstanceState({ isReadonly: false });
        const camera = pendingCameraRef.current;
        pendingCameraRef.current = null;
        if (camera) {
          editor.setCamera(camera);
        }
      }
      suppressEditorEventsRef.current += 1;
      try {
        const viewport = renderViewportForEditor(editor);
        await syncGraphVisuals(editor, shapesRef.current, edgesRef.current, layoutStyleRef.current, { viewport });
        if (cancelled) {
          return;
        }
        const currentElements = canvasElementsRef.current;
        await syncCanvasElements(editor, boardId, currentElements, canvasBindingsRef.current);
        if (cancelled) {
          return;
        }
        removeOrphanShapes(editor, shapesRef.current, edgesRef.current, assetsRef.current,
          freeShapeRawIds(currentElements), knownCanvasIdsRef.current);
        await mergeAssets(editor, assetsRef.current);
        if (cancelled) {
          return;
        }
        editor.clearHistory();
        clearStructuralHistory();
        editor.selectNone();
        hydratedBoardRef.current = boardId;
        mountedRef.current = true;
        seedSyncedShapes(editor);
        lastSyncedViewportRef.current = viewport;
      } finally {
        suppressEditorEventsRef.current -= 1;
      }
      // 重载后服务端 revision 才是权威值：boardRevisionRef 只增不减，若残留了比服务端更高的
      // 版本（例如误用了旧画布版本），不强制回写会导致之后所有写请求持续 409、重载后仍无法操作
      if (latestBoardRevisionRef.current !== undefined) {
        boardRevisionRef.current = latestBoardRevisionRef.current;
      }
      completedReloadRef.current = reloadSignal;
      if (importing) {
        skipSaveAfterReloadRef.current = false;
        importLockedRef.current = false;
        setImportBusy(false);
        editor.updateInstanceState({ isReadonly: false });
        setMessage("项目已导入，画布已重新载入");
        // 覆盖导入服务端已清封面，重载后后台重新生成
        void updateCover(true);
      } else if (reloadKind === "conflict") {
        // 409 冲突重载：已丢弃过期的本地修改并载入服务端最新内容，不再把本地状态写回
        setMessage("画布内容已在其他窗口更新，已载入最新内容");
      } else {
        setMessage("画布已回退到计划开始前");
        queueSave();
      }
    };
    void reload();
    return () => {
      cancelled = true;
    };
  }, [reloadSignal, reloadKind, boardId, clearStructuralHistory, editorReady, mergeAssets, queueSave,
    seedSyncedShapes, syncCanvasElements, updateCover]);

  // AI 任务收尾/回滚后刷新封面（覆盖导入已在重载分支里强制刷新）
  const coverSignalHandledRef = useRef(0);
  useEffect(() => {
    if (coverSignal <= 0 || coverSignalHandledRef.current === coverSignal) {
      return;
    }
    if (!editorReady || hydratedBoardRef.current !== boardId || !mountedRef.current) {
      return;
    }
    coverSignalHandledRef.current = coverSignal;
    // AI 任务收尾/回滚属于事件驱动刷新，不受最小间隔限制
    void updateCover(false, true);
  }, [boardId, coverSignal, editorReady, updateCover]);

  // 卸载时清理自动保存重试、视口补载与空闲封面定时器，并标记组件已卸载
  useEffect(() => () => {
    mountedRef.current = false;
    pendingViewportSyncRef.current = false;
    if (retryTimerRef.current != null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    if (idleCoverTimerRef.current != null) {
      window.clearTimeout(idleCoverTimerRef.current);
      idleCoverTimerRef.current = null;
    }
    if (viewportSyncTimerRef.current != null) {
      window.clearTimeout(viewportSyncTimerRef.current);
      viewportSyncTimerRef.current = null;
    }
  }, []);

  // 刷新/关闭页面保护：有未保存修改时提示；pagehide 用 keepalive 请求尽力落盘一次
  useEffect(() => {
    if (!editorReady) {
      return;
    }
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      if (dirtyRef.current || pendingSaveRef.current || saveInFlightRef.current
          || pendingShapeSyncRef.current.size > 0 || shapeSavePromiseRef.current) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    const onPageHide = () => {
      const editor = editorRef.current;
      if (!editor || importLockedRef.current || planActiveRef.current) {
        return;
      }
      if (!dirtyRef.current && !pendingSaveRef.current) {
        return;
      }
      const payload = collectCanvasPayload(editor);
      api.saveBoardCanvasKeepalive(boardId, {
        expectedRevision: boardRevisionRef.current,
        elements: payload.elements,
        bindings: payload.bindings
      });
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    window.addEventListener("pagehide", onPageHide);
    return () => {
      window.removeEventListener("beforeunload", onBeforeUnload);
      window.removeEventListener("pagehide", onPageHide);
    };
  }, [boardId, collectCanvasPayload, editorReady]);

  // AI 任务完成后把后端图形节点增量同步进 tldraw（新增 + 清理被删除的残留）
  useEffect(() => {
    if (historyCanvasRevisionRef.current !== canvasRevision) {
      historyCanvasRevisionRef.current = canvasRevision;
      if (editorReady && hydratedBoardRef.current === boardId && mountedRef.current) {
        // 外部刷新或 AI 步骤修改了后端结构，旧撤销补丁不再可信
        clearStructuralHistory();
      }
    }
    if (!editorReady || hydratedBoardRef.current !== boardId || !mountedRef.current) {
      return;
    }

    const editor = editorRef.current;
    if (!editor) {
      return;
    }

    // 只响应外部刷新（canvasRevision / assets）触发的对账，不能把 shapes/edges 变化列入依赖：
    // 本地拖拽缩放、挂起保存期间任何 store 合并都会改变 shapes 引用，全量同步会用旧尺寸覆盖画布
    const latestShapes = shapesRef.current;
    const latestEdges = edgesRef.current;
    let cancelled = false;
    const sync = async () => {
      suppressEditorEventsRef.current += 1;
      let synced = 0;
      let removed = 0;
      try {
        const viewport = renderViewportForEditor(editor);
        synced = await syncGraphVisuals(editor, latestShapes, latestEdges, layoutStyleRef.current, {
          updateExisting: false,
          viewport,
          keepExisting: visualExportActiveRef.current > 0
        });
        if (cancelled || !mountedRef.current) {
          return;
        }
        const currentElements = canvasElementsRef.current;
        await syncCanvasElements(editor, boardId, currentElements, canvasBindingsRef.current);
        if (cancelled || !mountedRef.current) {
          return;
        }
        // 后端已删除、但本地仍残留的结构图形节点/连线需一并清理
        removed = removeOrphanShapes(editor, latestShapes, latestEdges, assets,
          freeShapeRawIds(currentElements), knownCanvasIdsRef.current);
        seedSyncedShapes(editor);
        lastSyncedViewportRef.current = viewport;
      } finally {
        suppressEditorEventsRef.current -= 1;
      }
      if (cancelled || !mountedRef.current) {
        return;
      }
      if (synced > 0 || removed > 0) {
        setMessage(
          synced > 0
            ? `已同步 ${synced} 个图形元素到画布`
            : `已清理 ${removed} 个残留元素`
        );
        queueSave();
      }
    };
    void sync();
    return () => {
      cancelled = true;
    };
  }, [assets, boardId, canvasRevision, clearStructuralHistory, editorReady, queueSave, seedSyncedShapes,
    syncCanvasElements]);

  // AI 任务完成后把新生成的图片资产并入画布
  useEffect(() => {
    if (!editorReady || hydratedBoardRef.current !== boardId || !mountedRef.current) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const newAssets = assets.filter((asset) => !hasAssetShape(editor, asset.id));
    if (newAssets.length === 0) {
      return;
    }
    void mergeAssets(editor, newAssets).then((added) => {
      if (added > 0) {
        setMessage(`已同步 ${added} 张生成图片到画布`);
        queueSave();
      }
    });
  }, [boardId, canvasRevision, assets, editorReady, hasAssetShape, mergeAssets, queueSave]);

  // AI 任务完成后，把后端已存在节点的新坐标/标题同步回 tldraw
  // （整理画布的重排坐标、update_shape 改写的标题都属于这条路径）
  useEffect(() => {
    if (canvasRevision <= 0 || !editorReady || hydratedBoardRef.current !== boardId || !mountedRef.current) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    let cancelled = false;
    const sync = async () => {
      suppressEditorEventsRef.current += 1;
      let updated = 0;
      try {
        // 只读取本次对账时刻的最新数据，effect 本身只由 canvasRevision 等外部信号触发
        const viewport = renderViewportForEditor(editor);
        updated = await syncGraphVisuals(editor, shapesRef.current, edgesRef.current, layoutStyleRef.current, {
          baseline: syncedShapeRef.current,
          viewport,
          keepExisting: visualExportActiveRef.current > 0
        });
        if (cancelled || !mountedRef.current) {
          return;
        }
        // 同步后刷新回写基线，避免监听器把这些后端值当成用户编辑再写回去
        seedSyncedShapes(editor);
        lastSyncedViewportRef.current = viewport;
      } finally {
        suppressEditorEventsRef.current -= 1;
      }
      if (updated > 0) {
        setMessage(`已同步 ${updated} 个图形元素的样式`);
        queueSave();
      }
    };
    void sync();
    return () => {
      cancelled = true;
    };
  }, [canvasRevision, editorReady, boardId, queueSave, seedSyncedShapes]);

  // 清空画布：CLEAR_CANVAS 任务完成时清空 tldraw 全部元素，并保存空快照
  useEffect(() => {
    if (clearSignal <= 0 || !editorReady) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const shapeIds = [...editor.getCurrentPageShapeIds()];
    if (shapeIds.length > 0) {
      // 结构连线已锁定，清空必须忽略锁
      deleteShapesForced(editor, shapeIds);
    }
    editor.clearHistory();
    clearStructuralHistory();
    setMessage("画布已清空");
    queueSave();
  }, [clearSignal, clearStructuralHistory, editorReady, queueSave]);

  useEffect(() => {
    const unlisten = store.listen((entry) => {
      if (!mountedRef.current || suppressEditorEventsRef.current > 0) {
        return;
      }
      // 结构化节点拖拽/改字由 PATCH /api/shapes 单独回写；没有自由元素变化时不排多余的整画布保存
      if (!diffTouchesFreeCanvas(entry.changes as DocumentChanges, structuredRecordIdsRef.current)) {
        return;
      }
      queueSave();
    }, { scope: "document" });

    return () => {
      unlisten();
      if (saveTimerRef.current) {
        window.clearTimeout(saveTimerRef.current);
      }
    };
  }, [queueSave, store]);

  // 相机变化（平移/缩放）后防抖补载视口；程序化同步和导入锁定期间不触发
  useEffect(() => {
    if (!editorReady) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const onCameraChange = () => {
      if (!mountedRef.current || importLockedRef.current || suppressEditorEventsRef.current > 0) {
        return;
      }
      scheduleViewportSync();
    };
    const onResize = () => {
      if (mountedRef.current && !importLockedRef.current) {
        scheduleViewportSync();
      }
    };
    const unlisten = editor.store.listen(onCameraChange, { scope: "session" });
    window.addEventListener("resize", onResize);
    return () => {
      unlisten();
      window.removeEventListener("resize", onResize);
      if (viewportSyncTimerRef.current != null) {
        window.clearTimeout(viewportSyncTimerRef.current);
        viewportSyncTimerRef.current = null;
      }
    };
  }, [editorReady, scheduleViewportSync]);

  // 用户拖动/改字/改尺寸 AI 图形节点 → 防抖回写 shapes 表（统一 tldraw 快照与 shapes 双状态源）
  const collectUserEdits = useCallback((editor: TldrawEditor) => {
    // 逻辑图子树拖拽期间全是预览位置：既不该落库，也不该进入回写基线。
    // 拖拽结束时由 setSubtreeDragEnd 注册的回调统一刷新基线。
    if (isSubtreeDragActive(editor)) {
      return;
    }
    // 改宽预览期间后代位置只是临时跟随，不算用户编辑；只回写被拖拽节点自身
    const previewShapeId = getResizePreviewShapeId(editor);
    for (const shape of editor.getCurrentPageShapes()) {
      if (shape.type !== "geo" && shape.type !== "mindmap-node") {
        continue;
      }
      const rawId = String(shape.id).replace(/^shape:/, "");
      if (previewShapeId !== null && rawId !== previewShapeId) {
        continue;
      }
      if (!UUID_PATTERN.test(rawId) || !backendShapeIdsRef.current.has(rawId)) {
        continue;
      }
      const props = shape.props as { w?: number; h?: number; geo?: string; color?: string; fill?: string; dash?: string };
      const title = editor.getShapeUtil(shape).getText(shape) ?? "";
      const isGeo = shape.type === "geo";
      const visual = isGeo
        ? { geo: props.geo ?? "", color: props.color ?? "", fill: props.fill ?? "", dash: props.dash ?? "" }
        : null;
      const fingerprint = shapeStateFingerprint(shape.x, shape.y, props.w ?? 0, props.h ?? 0, title,
        visual ? geoVisualFingerprint(visual) : "");
      const prev = syncedShapeRef.current.get(rawId);
      syncedShapeRef.current.set(rawId, fingerprint);
      if (prev === undefined || prev === fingerprint) {
        continue;
      }
      pendingShapeSyncRef.current.set(rawId, {
        title,
        x: shape.x,
        y: shape.y,
        width: props.w ?? 0,
        height: props.h ?? 0,
        visual
      });
    }
    if (pendingShapeSyncRef.current.size > 0 && shapeSyncTimerRef.current == null) {
      const flushWhenIdle = () => {
        if (!mountedRef.current) {
          shapeSyncTimerRef.current = null;
          return;
        }
        // 拖拽缩放和原地编辑文字期间先不提交：逻辑图 fork 节点改尺寸/标题后后端会重排分量，
        // 若还在操作中就回写节点坐标，会与当前拖拽或光标互相覆盖，连线也会来回跳
        if (editor.isIn("select.resizing") || editor.getEditingShapeId()) {
          shapeSyncTimerRef.current = window.setTimeout(flushWhenIdle, 150);
          return;
        }
        shapeSyncTimerRef.current = null;
        void runPendingShapeUpdates();
      };
      shapeSyncTimerRef.current = window.setTimeout(flushWhenIdle, 500);
    }
  }, [runPendingShapeUpdates]);

  useEffect(() => {
    const unlisten = store.listen(() => {
      const editor = editorRef.current;
      if (!editor || !mountedRef.current || importLockedRef.current
        || suppressEditorEventsRef.current > 0) {
        return;
      }
      // 只有 tldraw 历史签名变化（真实 diff/pending 变化）才说明用户产生了新的自由元素或文本编辑；
      // 同步/视口裁剪走 history ignore，签名不变，不会误清整画布重做栈
      if (!historyOperationRef.current) {
        const signature = getTldrawHistorySignature(editor);
        if (signature !== tldrawHistorySignatureRef.current) {
          tldrawHistorySignatureRef.current = signature;
          clearStructuralRedo();
        }
      }
      collectUserEdits(editor);
      // 文字编辑结束的瞬间应用暂存的 PATCH 重排结果，避免输入过程中打断光标
      const editing = editor.getEditingShapeId();
      if (!editing && editingShapeRef.current != null) {
        void flushDeferredMutation();
      }
      editingShapeRef.current = editing ? String(editing) : null;
    }, { scope: "document" });

    return () => {
      unlisten();
      if (shapeSyncTimerRef.current != null) {
        window.clearTimeout(shapeSyncTimerRef.current);
      }
    };
  }, [clearStructuralRedo, collectUserEdits, flushDeferredMutation, store]);

  // 子树拖拽结束后按当前画布状态重建回写基线：预览位置不算用户编辑，
  // 否则松手后会把这些中间坐标批量 PATCH 给后端，下一次重排就会读出错乱的位置。
  useEffect(() => {
    if (!editorReady) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    setSubtreeDragEnd(editor, () => seedSyncedShapes(editor));
    setResizePreviewEnd(editor, () => seedSyncedShapes(editor));
    return () => {
      clearSubtreeDragEnd(editor);
      clearResizePreviewEnd(editor);
    };
  }, [editorReady, seedSyncedShapes]);

  /**
   * 逻辑图拖动排序的上下文与提交回调：
   * 拖拽过程中按当前结构（后端 shapes/edges）计算目标顺序，松手后提交并刷新画布。
   */
  useEffect(() => {
    if (!editorReady) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    setStructureContext(editor, { shapes, edges });
    setReorderCommit(editor, (plan) => {
      void enqueueCreate(async () => {
        const delta = await api.reorderChildren(boardId, {
          parentId: plan.parentId,
          children: plan.children.map((child) => ({ edgeId: child.edgeId, side: child.side })),
          expectedRevision: boardRevisionRef.current
        });
        await applyBoardMutationInternal(delta, { historyLabel: "调整顺序" });
      }).catch((err) => reportMutationError(err, "调整顺序失败"));
    });
    return () => clearReorderCommit(editor);
  }, [applyBoardMutationInternal, boardId, edges, editorReady, enqueueCreate, reportMutationError, shapes]);

  const onMount = useCallback((editor: TldrawEditor) => {
    editorRef.current = editor;
    // 让画布获得焦点，保证 Delete/空格 快捷键首击即生效
    editor.focus();
    // 滚轮直接平移画布（默认是缩放），配合手工具/中键拖动
    editor.setCameraOptions({ wheelBehavior: "pan" });
    // 画布固定浅色：节点默认样式按浅色配色设计，跟随系统暗色会导致文字对比度失效
    editor.user.updateUserPreferences({ colorScheme: "light" });
    setEditorReady(true);
  }, []);

  // 监听选中变化，把选中的图形节点真实 id 上报给父组件
  // 映射规则与 deleteSelected 一致：geo 节点去掉 "shape:" 前缀取真实 id
  useEffect(() => {
    if (!editorReady) {
      return;
    }
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    // 选中态存在 session 域的 instance_page_state 里，只监听 document 收不到点选/取消选中，
    // 会出现属性面板、导出选中项、AI 选中上下文要等拖动节点触发 document 变更后才更新。
    let lastHasSelection: boolean | null = null;
    let lastKey: string | null = null;
    const sync = () => {
      const selectedIds = editor.getSelectedShapeIds();
      const hasSelection = selectedIds.length > 0;
      if (hasSelection !== lastHasSelection) {
        lastHasSelection = hasSelection;
        setHasCanvasSelection(hasSelection);
      }
      if (!onSelectionChange) {
        return;
      }
      const shapeIds: string[] = [];
      for (const id of selectedIds) {
        const shape = editor.getShape(id);
        if (!shape) {
          continue;
        }
        if (shape.type === "geo" || shape.type === "mindmap-node") {
          const rawId = String(id).replace(/^shape:/, "");
          if (UUID_PATTERN.test(rawId) && backendShapeIdsRef.current.has(rawId)) {
            shapeIds.push(rawId);
          }
        }
      }
      shapeIds.sort();
      const key = shapeIds.join(",");
      if (key === lastKey) {
        return;
      }
      lastKey = key;
      onSelectionChange({ shapeIds });
    };
    sync();
    const unlistenDocument = editor.store.listen(sync, { scope: "document" });
    const unlistenSession = editor.store.listen(sync, { scope: "session" });
    return () => {
      unlistenDocument();
      unlistenSession();
    };
  }, [editorReady, onSelectionChange]);

  // 工具按钮的高亮状态：只跟踪工具栏切换，键盘快捷键切换不在此处同步
  const [activeTool, setActiveTool] = useState("select");

  const setTool = useCallback((toolId: string, hint: string) => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    editor.setCurrentTool(toolId);
    setActiveTool(toolId);
    setMessage(hint);
  }, []);

  const addText = useCallback(() => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const id = createShapeId();
    const base = viewportPlacement(editor, addPlacementRef.current++);
    editor.createShape({
      id,
      type: "text",
      x: base.x + 24,
      y: base.y + 24,
      props: {
        color: "black",
        size: "m",
        font: "draw",
        textAlign: "middle",
        w: 240,
        richText: toRichText("文本"),
        scale: 1,
        autoSize: true
      }
    });
    editor.select(id);
    setMessage("已添加文本");
  }, []);

  const addShape = useCallback(
    (geo: string = "rectangle") => {
      const editor = editorRef.current;
      if (!editor) {
        return;
      }
      const id = createShapeId();
      const base = viewportPlacement(editor, addPlacementRef.current++);
      editor.createShape({
        id,
        type: "geo",
        x: base.x,
        y: base.y,
        props: {
          geo,
          dash: "draw",
          url: "",
          w: 220,
          h: 140,
          growY: 0,
          scale: 1,
          labelColor: "black",
          // 手绘图形默认色改为蓝色，与旧版默认的绿色区分开
          color: "blue",
          fill: "none",
          size: "m",
          font: "draw",
          align: "middle",
          verticalAlign: "middle",
          richText: toRichText(geo)
        }
      });
      editor.select(id);
      setMessage(`已添加 ${geo} 图形`);
    },
    []
  );

  /** 新建节点响应直接走统一增量合并，父节点折叠时由后端返回展开后的完整重排结果 */
  const applyShapeMutation = useCallback(async (delta: ShapeMutationDelta, label: string) => {
    await applyBoardMutationInternal(delta, { historyLabel: label });
  }, [applyBoardMutationInternal]);

  /** 新建节点：无选中时创建根节点，选中 1 个节点时在其下新建子节点 */
  const addChildNode = useCallback(async () => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const selected = editor.getSelectedShapeIds();

    // 未选中任何元素：在画布上新建独立根节点
    if (selected.length === 0) {
      await enqueueCreate(async () => {
        try {
          const delta = await api.createShape(boardId, {
            parentId: null,
            title: "中心主题",
            expectedRevision: boardRevisionRef.current
          });
          await applyShapeMutation(delta, "新建根节点");
          setMessage(`已新建根节点：${delta.created.title}`);
        } catch (err) {
          reportMutationError(err, "新建根节点失败");
        }
      });
      return;
    }

    if (selected.length > 1) {
      setMessage("请最多选择一个节点作为父节点");
      return;
    }
    const shape = editor.getShape(selected[0]);
    if (!shape || (shape.type !== "geo" && shape.type !== "mindmap-node")) {
      setMessage("请先选中一个图形节点作为父节点");
      return;
    }
    const parentId = String(selected[0]).replace(/^shape:/, "");
    if (!UUID_PATTERN.test(parentId) || !backendShapeIdsRef.current.has(parentId)) {
      setMessage("该元素不是画布结构节点，无法新建子节点");
      return;
    }
    const parentTitle = editor.getShapeUtil(shape).getText(shape) || "选中节点";
    await enqueueCreate(async () => {
      try {
        const delta = await api.createShape(boardId, {
          parentId,
          title: "新节点",
          expectedRevision: boardRevisionRef.current
        });
        await applyShapeMutation(delta, "新建子节点");
        setMessage(`已在「${parentTitle}」下新建节点：${delta.created.title}`);
      } catch (err) {
        reportMutationError(err, "新建节点失败");
      }
    });
  }, [applyShapeMutation, boardId, enqueueCreate, reportMutationError]);

  /** 新建兄弟节点：找到选中节点的父节点，再在父节点下创建一个同层节点 */
  const addSiblingNode = useCallback(async () => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const selected = editor.getSelectedShapeIds();
    if (selected.length !== 1) {
      setMessage("请先选中一个节点，再新建兄弟节点");
      return;
    }
    const shape = editor.getShape(selected[0]);
    if (!shape || (shape.type !== "geo" && shape.type !== "mindmap-node")) {
      setMessage("请先选中一个图形节点");
      return;
    }
    const shapeId = String(selected[0]).replace(/^shape:/, "");
    if (!UUID_PATTERN.test(shapeId) || !backendShapeIdsRef.current.has(shapeId)) {
      setMessage("该元素不是画布结构节点，无法新建兄弟节点");
      return;
    }
    // 兄弟节点的父节点就是当前节点的入边起点；没有入边说明当前是根节点
    const parentEdge = edgesRef.current.find((edge) => edge.toShapeId === shapeId);
    if (!parentEdge) {
      setMessage("根节点没有兄弟节点，可在其下新建子节点");
      return;
    }
    await enqueueCreate(async () => {
      try {
        const delta = await api.createShape(boardId, {
          parentId: parentEdge.fromShapeId,
          title: "新节点",
          expectedRevision: boardRevisionRef.current
        });
        await applyShapeMutation(delta, "新建兄弟节点");
        setMessage("已新建兄弟节点");
      } catch (err) {
        reportMutationError(err, "新建兄弟节点失败");
      }
    });
  }, [applyShapeMutation, boardId, enqueueCreate, reportMutationError]);

  const addLine = useCallback(() => {
    setTool("line", "已切换到线条工具");
  }, [setTool]);

  const addArrow = useCallback(() => {
    setTool("arrow", "已切换到箭头工具");
  }, [setTool]);

  const addImage = useCallback(async (file: File) => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    try {
      // 先上传到后端，再由 URL 创建 tldraw asset；不要把图片 data URL 塞进快照
      const uploaded = await api.uploadImage(boardId, file);
      const url = api.assetContentUrl(boardId, uploaded.id);
      const asset = await editor.getAssetForExternalContent({ type: "url", url });
      if (!asset) {
        setMessage("图片加载失败");
        return;
      }
      editor.createAssets([asset]);
      // 用 asset id 作为 tldraw shape id，刷新时 mergeAssets 能识别并去重
      const id = createShapeId(uploaded.id);
      const base = viewportPlacement(editor, addPlacementRef.current++);
      editor.createShape({
        id,
        type: "image",
        x: base.x,
        y: base.y,
        props: {
          w: 360,
          h: 240,
          playing: false,
          url: asset.props.src ?? url,
          assetId: asset.id,
          crop: null,
          flipX: false,
          flipY: false,
          altText: file.name
        }
      });
      editor.select(id);
      setMessage("已添加图片");
    } catch (err) {
      setMessage(err instanceof Error ? err.message : "图片上传失败");
    }
  }, [boardId]);

  const deleteSelected = useCallback(() => {
    const editor = editorRef.current;
    if (!editor) {
      return;
    }
    const ids = [...editor.getSelectedShapeIds()];
    if (!ids.length) {
      setMessage("请先选中要删除的元素");
      return;
    }
    // 结构连线（mindmap-edge 或后端连线对应的箭头）是节点结构的产物，不允许单独删除
    const edgeIds = new Set(edges.map((edge) => edge.id));
    // 同步删除后端记录（图形节点 + 图片资产），避免刷新后 mergeMissingShapes/mergeAssets 让已删元素复活
    const shapeIdsToDelete: string[] = [];
    const assetIdsToDelete: string[] = [];
    const deleteIds: (typeof ids)[number][] = [];
    let blockedEdges = 0;
    for (const id of ids) {
      const shape = editor.getShape(id);
      if (!shape) {
        continue;
      }
      // shape.id 是 "shape:<uuid>" 格式，去掉前缀取真实 UUID
      const rawId = String(id).replace(/^shape:/, "");
      // 图形节点（思维导图/流程图节点，含逻辑图 fork 节点）→ 只有后端结构节点才删 shapes 表记录
      if (shape.type === "geo" || shape.type === "mindmap-node") {
        if (backendShapeIdsRef.current.has(rawId)) {
          shapeIdsToDelete.push(rawId);
        }
        deleteIds.push(id);
      }
      // 图片 → 只删除属于当前画布后端资产的记录；自由元素本身随保存移除
      else if (shape.type === "image") {
        const assetId = resolveImageAssetId(editor, {
          id: String(shape.id),
          props: shape.props as Record<string, unknown>
        });
        if (assetId) {
          assetIdsToDelete.push(assetId);
        }
        deleteIds.push(id);
      }
      // 结构连线只能通过删除节点移除
      else if (shape.type === "mindmap-edge" || edgeIds.has(rawId)) {
        blockedEdges++;
      } else {
        deleteIds.push(id);
      }
    }
    if (deleteIds.length === 0) {
      setMessage(blockedEdges > 0 ? "连线由结构决定，请删除节点" : "请先选中要删除的元素");
      return;
    }
    // 服务端结构节点/资产驱动的删除忽略撤销历史，避免 Ctrl+Z 恢复出与后端脱节的双源节点；
    // 手绘自由元素保留普通撤销历史
    const serverDeleteIds = deleteIds.filter((id) => {
      const rawId = String(id).replace(/^shape:/, "");
      return backendShapeIdsRef.current.has(rawId) || assetIdsToDelete.includes(rawId);
    });
    const freeDeleteIds = deleteIds.filter((id) => !serverDeleteIds.includes(id));
    if (freeDeleteIds.length > 0) {
      editor.deleteShapes(freeDeleteIds);
    }
    if (serverDeleteIds.length > 0) {
      deleteShapesForced(editor, serverDeleteIds);
    }
    if (shapeIdsToDelete.length > 0) {
      // 即将删除的节点不再回写尺寸，避免删除请求和挂起的 PATCH 竞争（PATCH 会 404 并把节点短暂同步回来）
      for (const shapeId of shapeIdsToDelete) {
        pendingShapeSyncRef.current.delete(shapeId);
      }
      // 节点删除会连带子树/连线并重排分量：串行提交并按响应顺序合并增量
      void enqueueCreate(async () => {
        const before = captureStructuralSnapshot(shapesRef.current, edgesRef.current);
        let applied = false;
        for (const shapeId of shapeIdsToDelete) {
          try {
            const delta = await api.deleteShape(shapeId, boardRevisionRef.current);
            await applyBoardMutationInternal(delta, { skipHistory: true });
            applied = true;
          } catch (err) {
            if (reportMutationError(err, "删除节点失败")) {
              break;
            }
          }
        }
        if (applied) {
          // 一次框选/多选删除合并成一条撤销记录，Ctrl+Z 一次恢复整批节点
          recordStructuralHistory("删除节点", before);
        }
      });
    }
    if (assetIdsToDelete.length > 0) {
      void Promise.allSettled(assetIdsToDelete.map((assetId) => api.deleteAsset(boardId, assetId)));
    }

    const syncedCount = shapeIdsToDelete.length + assetIdsToDelete.length;
    setMessage(
      blockedEdges > 0
        ? "连线由结构决定，已删除节点，连线随结构一起移除"
        : syncedCount > 0
          ? `已删除 ${deleteIds.length} 个元素（同步后端）`
          : "已删除选中元素"
    );
  }, [applyBoardMutationInternal, boardId, edges, enqueueCreate, recordStructuralHistory, reportMutationError,
    resolveImageAssetId]);

  /**
   * 统一撤销/重做入口：
   * - 文本编辑、节点拖动/缩放、自由元素仍由 tldraw 历史负责；
   * - 新建/删除/排序/折叠/整理等结构编辑由后端补丁恢复；
   * - 通过 tldraw 撤销深度与全局顺序号比较，保证两种历史按真实操作先后回退。
   */
  const dispatchHistory = useCallback((direction: "undo" | "redo") => {
    void enqueueCreate(async () => {
      const editor = editorRef.current;
      if (!editor) {
        return;
      }
      if (direction === "undo") {
        const top = structuralUndoStackRef.current.at(-1);
        const tldrawDepth = getTldrawUndoDepth(editor);
        const preferTldraw = (!top || tldrawDepth > top.tldrawUndoDepth)
          && (tldrawDepth > 0 || editor.getCanUndo());
        if (preferTldraw) {
          const redoBefore = getTldrawRedoDepth(editor);
          historyOperationRef.current = true;
          try {
            editor.undo();
          } finally {
            historyOperationRef.current = false;
          }
          tldrawHistorySignatureRef.current = getTldrawHistorySignature(editor);
          if (getTldrawRedoDepth(editor) > redoBefore) {
            tldrawRedoOrderRef.current.push(++historyOrderSeqRef.current);
          }
          return;
        }
        if (!top) {
          return;
        }
        try {
          const delta = await api.patchStructure(boardId, {
            expectedRevision: boardRevisionRef.current,
            ...top.undo
          });
          // 后端已经恢复，先移动历史栈再同步界面，避免同步过程中重复触发撤销
          structuralUndoStackRef.current.pop();
          structuralRedoStackRef.current.push({ ...top, redoOrder: ++historyOrderSeqRef.current });
          await applyBoardMutationInternal(delta, { skipHistory: true });
          setMessage(`已撤销：${top.label}`);
        } catch (err) {
          reportMutationError(err, "撤销失败");
        }
        return;
      }

      const top = structuralRedoStackRef.current.at(-1);
      const canTldrawRedo = editor.getCanRedo();
      let redoTldraw = false;
      if (!top) {
        redoTldraw = canTldrawRedo;
      } else if (canTldrawRedo) {
        const tldrawSeq = tldrawRedoOrderRef.current.at(-1) ?? -1;
        redoTldraw = tldrawSeq > top.redoOrder;
      }
      if (redoTldraw) {
        historyOperationRef.current = true;
        try {
          editor.redo();
        } finally {
          historyOperationRef.current = false;
        }
        tldrawHistorySignatureRef.current = getTldrawHistorySignature(editor);
        if (tldrawRedoOrderRef.current.length > 0) {
          tldrawRedoOrderRef.current.pop();
        }
        return;
      }
      if (!top) {
        return;
      }
      try {
        const delta = await api.patchStructure(boardId, {
          expectedRevision: boardRevisionRef.current,
          ...top.redo
        });
        structuralRedoStackRef.current.pop();
        structuralUndoStackRef.current.push({
          ...top,
          tldrawUndoDepth: getTldrawUndoDepth(editor),
          redoOrder: 0
        });
        await applyBoardMutationInternal(delta, { skipHistory: true });
        setMessage(`已重做：${top.label}`);
      } catch (err) {
        reportMutationError(err, "重做失败");
      }
    }).catch((err) => reportMutationError(err, direction === "undo" ? "撤销失败" : "重做失败"));
  }, [applyBoardMutationInternal, boardId, enqueueCreate, reportMutationError]);

  // 全局 Delete/Backspace 删除选中的元素（hideUi 移除了 tldraw 内置快捷键）
  const deleteRef = useRef(deleteSelected);
  deleteRef.current = deleteSelected;
  const historyActionRef = useRef(dispatchHistory);
  historyActionRef.current = dispatchHistory;
  useEffect(() => {
    const handler = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      // 输入框、文本域或可编辑区域（含 tldraw 图形内文字编辑）不触发，避免编辑文字时误删图形
      if (target && (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.isContentEditable)) {
        return;
      }
      const editor = editorRef.current;
      if (!editor) {
        return;
      }
      // 正在编辑图形内文字（tldraw 编辑态），Backspace 删除字符而非图形
      if (editor.getEditingShapeId()) {
        return;
      }
      const mod = event.ctrlKey || event.metaKey;
      if (mod && event.key.toLowerCase() === "z") {
        event.preventDefault();
        historyActionRef.current(event.shiftKey ? "redo" : "undo");
        return;
      }
      if (event.key === "Delete" || event.key === "Backspace") {
        event.preventDefault();
        deleteRef.current();
      }
    };
    window.addEventListener("keydown", handler);
    return () => window.removeEventListener("keydown", handler);
  }, []);

  const refresh = useCallback(async () => {
    clearStructuralHistory();
    await onRefresh();
    setMessage("已刷新画布数据");
  }, [clearStructuralHistory, onRefresh]);

  const [insertOpen, setInsertOpen] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const toolbarRef = useRef<HTMLDivElement | null>(null);
  const [exportOpen, setExportOpen] = useState(false);
  const [exportBusy, setExportBusy] = useState(false);
  const [hasCanvasSelection, setHasCanvasSelection] = useState(false);
  const [layoutOpen, setLayoutOpen] = useState(false);
  const [layoutBusy, setLayoutBusy] = useState(false);
  const [collapseBusy, setCollapseBusy] = useState(false);

  // 点击工具栏外部时统一收起下拉菜单（避免旧版只能点其他按钮才能关掉菜单）
  useEffect(() => {
    if (!insertOpen && !moreOpen && !layoutOpen) {
      return;
    }
    const onPointerDown = (event: PointerEvent) => {
      const root = toolbarRef.current;
      if (root && event.target instanceof Node && !root.contains(event.target)) {
        setInsertOpen(false);
        setMoreOpen(false);
        setLayoutOpen(false);
      }
    };
    document.addEventListener("pointerdown", onPointerDown);
    return () => document.removeEventListener("pointerdown", onPointerDown);
  }, [insertOpen, moreOpen, layoutOpen]);

  /** 折叠/展开节点：后端重排后直接合并增量，隐藏的后代由完整 context 同步流程移出 tldraw */
  const toggleCollapse = useCallback(
    (shapeId: string, collapsed: boolean) => {
      if (collapseBusy) {
        return;
      }
      setCollapseBusy(true);
      void enqueueCreate(async () => {
        const delta = await api.setCollapsed(boardId, shapeId, collapsed, boardRevisionRef.current);
        await applyBoardMutationInternal(delta, { historyLabel: collapsed ? "折叠节点" : "展开节点" });
      })
        .catch((err) => reportMutationError(err, "折叠失败"))
        .finally(() => setCollapseBusy(false));
    },
    [applyBoardMutationInternal, boardId, collapseBusy, enqueueCreate, reportMutationError]
  );
  // 任务执行中禁止切换布局：后端落库与布局重排共用画布行锁，避免互相覆盖
  const taskRunning = tasks.some((task) => ACTIVE_TASK_STATUSES.has(task.status));
  const radialDisabled = shapes.length > radialMaxNodes;

  /** 整理画布：先把自由图形/箭头纳管为后端结构，再让后端按连通分量重排整张画布 */
  const arrangeBoard = useCallback(async () => {
    const editor = editorRef.current;
    if (!editor || layoutBusy || taskRunning) {
      return;
    }
    setLayoutBusy(true);
    try {
      await enqueueCreate(async () => {
        const adoption = await adoptFreeStructures(editor, boardId,
          { shapes: shapesRef.current, edges: edgesRef.current }, boardRevisionRef.current);
        if (adoption) {
          await applyBoardMutationInternal({
            revision: adoption.revision,
            changedShapes: adoption.nodes.map((node) => node.shape),
            changedEdges: adoption.edges,
            removedShapeIds: [],
            removedEdgeIds: []
          }, { skipHistory: true });
          // 纳管会删掉自由图形及其绑定，无法只靠结构补丁还原，清空旧结构历史避免半恢复
          clearStructuralHistory();
        }
        const layoutDelta = await api.applyBoardLayout(boardId, boardRevisionRef.current);
        await applyBoardMutationInternal(layoutDelta, adoption ? { skipHistory: true } : { historyLabel: "整理画布" });
        setMessage(adoption ? `已纳管 ${adoption.count} 个自由图形并整理画布` : "已整理画布");
      });
    } catch (err) {
      reportMutationError(err, "整理画布失败");
    } finally {
      setLayoutBusy(false);
    }
  }, [applyBoardMutationInternal, boardId, clearStructuralHistory, enqueueCreate, layoutBusy, reportMutationError,
    taskRunning]);

  /** 切换排布风格：后端立即重排并返回变更节点，编辑器直接合并增量并按新风格同步 */
  const changeLayout = useCallback(
    async (style: BoardLayoutStyle) => {
      setLayoutOpen(false);
      if (!onLayoutStyleChange || layoutBusy) {
        return;
      }
      setLayoutBusy(true);
      try {
        await enqueueCreate(async () => {
          // 切换布局会整体改坐标与风格，旧结构补丁不再适用于新布局，直接清空结构历史
          clearStructuralHistory();
          // 切换前先纳管画布上手绘的图形与箭头，让它们参与布局
          const editor = editorRef.current;
          if (editor) {
            const adoption = await adoptFreeStructures(editor, boardId,
              { shapes: shapesRef.current, edges: edgesRef.current }, boardRevisionRef.current);
            if (adoption) {
              await applyBoardMutationInternal({
                revision: adoption.revision,
                changedShapes: adoption.nodes.map((node) => node.shape),
                changedEdges: adoption.edges,
                removedShapeIds: [],
                removedEdgeIds: []
              }, { skipHistory: true });
              setMessage(`已纳管 ${adoption.count} 个自由图形，正在按新布局重排`);
            }
          }
          const result = await onLayoutStyleChange(style, boardRevisionRef.current);
          const nextStyle = result.board.layoutStyle;
          layoutStyleRef.current = nextStyle;
          await applyBoardMutationInternal({
            revision: result.revision,
            changedShapes: result.changedShapes,
            changedEdges: [],
            removedShapeIds: [],
            removedEdgeIds: []
          }, { layoutStyle: nextStyle, skipHistory: true });
          setMessage(style === "RADIAL" ? "已切换为树形图布局" : "已切换为逻辑图布局");
        });
      } catch (err) {
        reportMutationError(err, "切换布局失败");
      } finally {
        setLayoutBusy(false);
      }
    },
    [applyBoardMutationInternal, boardId, clearStructuralHistory, enqueueCreate, layoutBusy, onLayoutStyleChange,
      reportMutationError]
  );

  /** 统一视觉导出：PNG/SVG 可按整张/选中/透明导出，Markdown 只导出结构化节点。 */
  const runExport = useCallback(
    async ({ format, scope, transparent }: { format: ExportFormat; scope: ExportScope; transparent: boolean }) => {
      const editor = editorRef.current;
      if (!editor) {
        return;
      }
      if (format === "project") {
        const payload = collectCanvasPayload(editor);
        const imageCount = payload.elements.filter((element) => element.elementType === "image").length;
        if (imageCount > projectMaxImages) {
          setMessage(`当前画布有 ${imageCount} 个图片元素，超过项目 JSON 导出上限 ${projectMaxImages} 个，图片数量超限，无法导出`);
          return;
        }
        setExportBusy(true);
        try {
          // 先落盘节点编辑和自由元素，再用刚返回的最新 revision 导出同一版本
          await flushCanvasState();
          const camera = editor.getCamera();
          const project = await api.exportBoardProject(boardId, {
            camera: { x: camera.x, y: camera.y, z: camera.z },
            expectedRevision: boardRevisionRef.current
          });
          downloadBlob(
            new Blob([JSON.stringify(project)], { type: "application/json;charset=utf-8" }),
            `${boardTitle || "画布"}.doccanvas.json`
          );
          setMessage("项目文件已导出");
          setExportOpen(false);
        } catch (err) {
          reportMutationError(err, "项目文件导出失败");
        } finally {
          setExportBusy(false);
        }
        return;
      }

      const selectedIds = editor.getSelectedShapeIds();
      if (scope === "selection" && selectedIds.length === 0) {
        setMessage("请先选中要导出的元素");
        return;
      }

      if (format === "markdown") {
        const selectedRawIds = scope === "selection"
          ? new Set(selectedIds.map((id) => String(id).replace(/^shape:/, "")))
          : null;
        const lines: string[] = [];
        for (const node of shapes) {
          if (selectedRawIds && !selectedRawIds.has(node.id)) {
            continue;
          }
          let title = node.title;
          const shape = editor.getShape(createShapeId(node.id));
          if (shape && (shape.type === "geo" || shape.type === "mindmap-node")) {
            title = editor.getShapeUtil(shape).getText(shape) ?? node.title;
          }
          const depth = Math.min(Math.max(node.level, 0), 5);
          lines.push(`${"#".repeat(depth + 1)} ${title}`);
        }
        if (lines.length === 0) {
          setMessage("没有可导出的结构化节点");
          return;
        }
        downloadBlob(
          new Blob([lines.join("\n\n")], { type: "text/markdown;charset=utf-8" }),
          `${boardTitle || "画布"}.md`
        );
        setMessage("画布已导出为 Markdown");
        setExportOpen(false);
        return;
      }

      // 纯结构化导图（不含手绘自由元素/图片）：直接用全量节点/边数据拼原生 SVG，跳过全量水合与 foreignObject 样式内联
      const structuredIds = structuredRecordIdsRef.current;
      const allShapes = shapesRef.current;
      const allEdges = edgesRef.current;
      const hasFreeElements = scope === "all"
        ? editor.getCurrentPageShapes().some((item) => !structuredIds.has(String(item.id)))
        : selectedIds.some((id) => !structuredIds.has(String(id)));

      if (!hasFreeElements) {
        const selectedShapeRecordIds = new Set(selectedIds.map(String));
        const selectedNodeIds = new Set<string>();
        if (scope === "selection") {
          for (const node of allShapes) {
            if (selectedShapeRecordIds.has(`shape:${node.id}`)) {
              selectedNodeIds.add(node.id);
            }
          }
          // 若用户选中了结构连线本身，把连线两端节点也纳入导出范围
          for (const edge of allEdges) {
            if (selectedShapeRecordIds.has(`shape:${edge.id}`)) {
              selectedNodeIds.add(edge.fromShapeId);
              selectedNodeIds.add(edge.toShapeId);
            }
          }
          if (selectedNodeIds.size === 0) {
            setMessage("请选中要导出的节点");
            return;
          }
        }

        setExportBusy(true);
        try {
          // 先让出一帧让“导出中”提示渲染出来，再执行同步 SVG 拼接
          await new Promise((resolve) => window.setTimeout(resolve, 16));
          const result = await exportGraphImage({
            shapes: allShapes,
            edges: allEdges,
            layoutStyle: layoutStyleRef.current,
            scope,
            selectedNodeIds,
            background: !transparent,
            format: format as "png" | "svg"
          });
          if (!result || result.nodeCount === 0) {
            setMessage("没有可导出的结构化节点");
            return;
          }
          downloadBlob(result.blob, `${boardTitle || "画布"}.${format}`);
          setMessage(`画布已导出为 ${format.toUpperCase()}（${result.nodeCount} 个节点）`);
          setExportOpen(false);
        } catch (err) {
          reportMutationError(err, `${format.toUpperCase()} 导出失败`);
        } finally {
          setExportBusy(false);
        }
        return;
      }

      // 含自由元素（手绘便签、图片等）的导出：沿用 tldraw toImage，但限制像素上限并补上选区内的结构连线
      setExportBusy(true);
      try {
        const renderImage = async () => {
          const ids: typeof selectedIds = scope === "selection" ? [...selectedIds] : [...editor.getCurrentPageShapeIds()];
          if (scope === "selection") {
            const idSet = new Set(ids.map(String));
            const selectedRaw = new Set(
              ids.filter((id) => !allEdges.some((edge) => `shape:${edge.id}` === String(id)))
                .map((id) => String(id).replace(/^shape:/, ""))
            );
            for (const edge of allEdges) {
              const eid = String(createShapeId(edge.id));
              if (!idSet.has(eid) && selectedRaw.has(edge.fromShapeId) && selectedRaw.has(edge.toShapeId)) {
                ids.push(createShapeId(edge.id));
              }
            }
          }
          if (ids.length === 0) {
            setMessage("画布暂无元素可导出");
            return null;
          }
          let maxDim = 1000;
          for (const id of ids) {
            const b = editor.getShapePageBounds(id);
            if (b) {
              maxDim = Math.max(maxDim, b.maxX - b.minX, b.maxY - b.minY);
            }
          }
          const pixelRatio = Math.max(0.15, Math.min(2, 6000 / maxDim));
          return editor.toImage(ids, { format, background: !transparent, pixelRatio });
        };
        const result = scope === "selection"
          ? await renderImage()
          : await withFullCanvasHydrated(editor, renderImage);
        if (!result) {
          return;
        }
        downloadBlob(result.blob, `${boardTitle || "画布"}.${format}`);
        setMessage(`画布已导出为 ${format.toUpperCase()}`);
        setExportOpen(false);
      } catch (err) {
        reportMutationError(err, `${format.toUpperCase()} 导出失败`);
      } finally {
        setExportBusy(false);
      }
    },
    [boardId, boardTitle, collectCanvasPayload, flushCanvasState, projectMaxImages, reportMutationError, shapes,
      withFullCanvasHydrated]
  );

  /** 覆盖导入：先 flush 本地修改并获取最新 revision，再锁住编辑器提交导入 */
  const importProjectOverwrite = useCallback(
    async ({ text }: { text: string; preview: ProjectFilePreview; title?: string }) => {
      const editor = editorRef.current;
      if (!editor) {
        throw new Error("画布尚未就绪");
      }
      if (saveTimerRef.current) {
        window.clearTimeout(saveTimerRef.current);
        saveTimerRef.current = null;
      }
      if (saveInFlightRef.current) {
        await saveInFlightRef.current;
      }
      // 提交前保存节点编辑和自由元素，确保 expectedRevision 对应当前界面内容
      await flushCanvasState();
      const expectedRevision = boardRevisionRef.current;

      importLockedRef.current = true;
      setImportBusy(true);
      editor.updateInstanceState({ isReadonly: true });
      try {
        const result = await api.importProjectOverwrite(boardId, expectedRevision, text);
        pendingCameraRef.current = result.camera ?? null;
        skipSaveAfterReloadRef.current = true;
        await onProjectImported(result);
        setImportOpen(false);
        setMessage("项目已导入，正在重新载入画布");
      } catch (error) {
        importLockedRef.current = false;
        setImportBusy(false);
        pendingCameraRef.current = null;
        skipSaveAfterReloadRef.current = false;
        editor.updateInstanceState({ isReadonly: false });
        if (isApiConflict(error)) {
          void triggerConflictReload();
        }
        throw error;
      }
    },
    [boardId, flushCanvasState, onProjectImported, triggerConflictReload]
  );

  const fileInputRef = useRef<HTMLInputElement>(null);
  const [sourceOpen, setSourceOpen] = useState(false);
  const [toolbarHidden, setToolbarHidden] = useState(false);
  // 状态提示条可隐藏：收起后只留一个小图标按钮，避免提示文字遮挡节点文字
  const [statusOpen, setStatusOpen] = useState(() => (typeof window === "undefined" ? true : loadStatusOpen()));
  const toggleStatusOpen = useCallback((next: boolean) => {
    setStatusOpen(next);
    try {
      window.localStorage.setItem(STATUS_OPEN_KEY, next ? "1" : "0");
    } catch {
      // 存储失败只影响刷新后的默认状态，当前会话仍然生效
    }
  }, []);

  return (
    <div className="flex min-h-0 flex-1 overflow-hidden">
      {sourceUploadEnabled && sourceOpen ? (
        <>
          {/* 遮罩：点击面板外任意处关闭 */}
          <div
            className="absolute inset-0 z-20"
            onClick={() => setSourceOpen(false)}
            aria-label="关闭资料面板"
          />
          <div className={`absolute left-2 z-30 w-72 shrink-0 rounded-lg border border-ink/10 bg-white shadow-lg ${toolbarHidden ? "top-16" : "top-24"}`}>
            <SourcePanel files={files} onUpload={onUploadFile} onDelete={onDeleteFile} onReindex={onReindexFile} />
          </div>
        </>
      ) : null}

      <section
        className="relative min-h-0 flex-1 overflow-hidden bg-canvas"
        onClick={() => setSourceOpen(false)}
      >
        {toolbarHidden ? (
          <div className="absolute left-4 top-4 z-20" onClick={(event) => event.stopPropagation()}>
            <button
              type="button"
              onClick={() => setToolbarHidden(false)}
              className="inline-flex h-8 items-center gap-1.5 rounded-lg border border-ink/10 bg-white/95 px-2.5 text-xs font-medium text-ink/60 shadow-lg backdrop-blur transition hover:border-accent/40 hover:text-accent"
              title="显示工具栏"
            >
              <ChevronDown className="h-3.5 w-3.5" />
              工具栏
            </button>
          </div>
        ) : (
        <div
          ref={toolbarRef}
          className="absolute left-4 top-4 z-20 flex max-w-[calc(100%-2rem)] flex-wrap items-center gap-1 rounded-xl border border-ink/10 bg-white/95 p-1.5 shadow-lg backdrop-blur"
          onClick={(event) => event.stopPropagation()}
        >
          {/* 选择 / 平移：二选一的分段按钮 */}
          <div className="flex items-center gap-0.5 rounded-lg bg-ink/[0.04] p-0.5">
            <ToolButton
              active={activeTool === "select"}
              onClick={() => setTool("select", "已切换到选择工具")}
            >
              <MousePointer2 className="h-4 w-4" />
              选择
            </ToolButton>
            <ToolButton
              active={activeTool === "hand"}
              onClick={() => setTool("hand", "已切换到抓手工具：按住拖动可平移画布，滚轮缩放；切回选择可编辑")}
            >
              <Hand className="h-4 w-4" />
              平移
            </ToolButton>
          </div>

          <span className="mx-0.5 h-6 w-px bg-ink/10" />

          {/* 插入：文本、线条、箭头、图片、资料与图形收纳为一个下拉 */}
          <div className="relative">
            <ToolButton
              active={insertOpen}
              onClick={() => {
                setInsertOpen((value) => !value);
                setMoreOpen(false);
                setLayoutOpen(false);
              }}
              title="插入文本、线条、箭头、图片、资料或图形"
            >
              <Plus className="h-4 w-4" />
              插入
              <ChevronDown className="h-3 w-3 text-ink/35" />
            </ToolButton>
            {insertOpen ? (
              <div className="menu-panel absolute left-0 top-full z-30 mt-1 w-56 rounded-lg border border-ink/10 bg-white p-1.5 shadow-lg">
                <div className="grid grid-cols-2 gap-0.5">
                  <button
                    type="button"
                    onClick={() => {
                      setInsertOpen(false);
                      addText();
                    }}
                    className="flex items-center gap-1.5 rounded-md px-2 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                  >
                    <Text className="h-3.5 w-3.5 text-ink/50" />
                    文本
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      setInsertOpen(false);
                      addLine();
                    }}
                    className={`flex items-center gap-1.5 rounded-md px-2 py-1.5 text-left text-xs transition hover:bg-accent/5 ${
                      activeTool === "line" ? "bg-accent/10 font-medium text-accent" : "text-ink"
                    }`}
                  >
                    <Minus className="h-3.5 w-3.5 text-ink/50" />
                    线条
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      setInsertOpen(false);
                      addArrow();
                    }}
                    className={`flex items-center gap-1.5 rounded-md px-2 py-1.5 text-left text-xs transition hover:bg-accent/5 ${
                      activeTool === "arrow" ? "bg-accent/10 font-medium text-accent" : "text-ink"
                    }`}
                  >
                    <ArrowRight className="h-3.5 w-3.5 text-ink/50" />
                    箭头
                  </button>
                  {imageUploadEnabled ? (
                    <button
                      type="button"
                      onClick={() => {
                        setInsertOpen(false);
                        fileInputRef.current?.click();
                      }}
                      className="flex items-center gap-1.5 rounded-md px-2 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                    >
                      <FileImage className="h-3.5 w-3.5 text-ink/50" />
                      图片
                    </button>
                  ) : null}
                  {sourceUploadEnabled ? (
                    <button
                      type="button"
                      onClick={() => {
                        setInsertOpen(false);
                        setSourceOpen((value) => !value);
                      }}
                      className={`flex items-center gap-1.5 rounded-md px-2 py-1.5 text-left text-xs transition hover:bg-accent/5 ${
                        sourceOpen ? "bg-accent/10 font-medium text-accent" : "text-ink"
                      }`}
                    >
                      <FolderOpen className="h-3.5 w-3.5 text-ink/50" />
                      资料
                    </button>
                  ) : null}
                </div>

                <div className="my-1.5 h-px bg-ink/10" />
                <div className="mb-1 px-1 text-[11px] text-ink/45">图形</div>
                <div className="grid grid-cols-2 gap-0.5">
                  {SHAPE_TYPES.map((shape) => (
                    <button
                      key={shape.value}
                      type="button"
                      onClick={() => {
                        setInsertOpen(false);
                        addShape(shape.value);
                      }}
                      className="flex items-center gap-1.5 rounded-md px-1.5 py-1 text-left text-[11px] capitalize text-ink/80 transition hover:bg-accent/10 hover:text-accent"
                    >
                      {shape.icon}
                      <span>{shape.label}</span>
                    </button>
                  ))}
                </div>
              </div>
            ) : null}
          </div>

          <span className="mx-0.5 h-6 w-px bg-ink/10" />

          {/* 节点增删 */}
          <ToolButton
            onClick={() => void addChildNode()}
            title="未选中时新建根节点，选中节点时在其下新建子节点"
          >
            <GitBranch className="h-4 w-4" />
            子节点
          </ToolButton>
          <ToolButton onClick={() => void addSiblingNode()} title="在选中节点的同级新建节点">
            <ListTree className="h-4 w-4" />
            兄弟节点
          </ToolButton>
          <ToolButton
            className="w-8 px-0 !text-coral hover:!bg-coral/10 hover:!text-coral"
            onClick={deleteSelected}
            title="删除选中元素"
          >
            <Trash2 className="h-4 w-4" />
          </ToolButton>

          <span className="mx-0.5 h-6 w-px bg-ink/10" />

          {/* 结构：整理、回中心与布局切换 */}
          <ToolButton
            onClick={() => void arrangeBoard()}
            disabled={taskRunning || layoutBusy}
            title={taskRunning ? "任务执行中，暂不能整理画布" : "把手绘图形和箭头纳入结构并整张重排"}
          >
            <LayoutGrid className="h-4 w-4" />
            整理
          </ToolButton>
          <ToolButton
            onClick={() => {
              const editor = editorRef.current;
              if (editor) {
                focusRootNode(editor, shapesRef.current, edgesRef.current);
              }
            }}
            title="把视角定位到中心节点（当前选中树的根，否则最大树的根）"
          >
            <LocateFixed className="h-4 w-4" />
            中心
          </ToolButton>
          <div className="relative">
            <ToolButton
              active={layoutOpen}
              onClick={() => {
                setLayoutOpen((value) => !value);
                setInsertOpen(false);
                setMoreOpen(false);
              }}
              disabled={taskRunning || layoutBusy}
              title={taskRunning ? "任务执行中，暂不能切换布局" : "切换思维导图排布"}
            >
              <Network className="h-4 w-4" />
              布局
              <ChevronDown className="h-3 w-3 text-ink/35" />
            </ToolButton>
            {layoutOpen ? (
              <div className="menu-panel absolute left-0 top-full z-30 mt-1 w-56 rounded-lg border border-ink/10 bg-white p-1 shadow-lg">
                <button
                  type="button"
                  onClick={() => void changeLayout("LOGIC")}
                  className={`flex w-full items-center rounded-md px-2 py-1.5 text-left text-xs transition hover:bg-accent/5 ${
                    layoutStyle === "LOGIC" ? "bg-accent/10 font-medium text-accent" : "text-ink"
                  }`}
                >
                  逻辑图
                  <span className="ml-2 text-[10px] font-normal text-ink/45">根居中，分支左右展开</span>
                </button>
                <button
                  type="button"
                  disabled={radialDisabled}
                  onClick={() => void changeLayout("RADIAL")}
                  className={`flex w-full items-center rounded-md px-2 py-1.5 text-left text-xs transition hover:bg-accent/5 disabled:cursor-not-allowed disabled:opacity-45 ${
                    layoutStyle === "RADIAL" ? "bg-accent/10 font-medium text-accent" : "text-ink"
                  }`}
                >
                  树形图
                  <span className="ml-2 text-[10px] font-normal text-ink/45">
                    {radialDisabled ? `超过 ${radialMaxNodes} 个节点不可用` : "径向辐射"}
                  </span>
                </button>
              </div>
            ) : null}
          </div>

          <span className="mx-0.5 h-6 w-px bg-ink/10" />

          {/* 更多：刷新、保存、封面、导出、导入 */}
          <div className="relative">
            <ToolButton
              active={moreOpen || exportOpen || importOpen}
              onClick={() => {
                setMoreOpen((value) => !value);
                setInsertOpen(false);
                setLayoutOpen(false);
              }}
              title="更多画布操作（刷新、保存、封面、导出、导入）"
            >
              <MoreHorizontal className="h-4 w-4" />
              更多
              <ChevronDown className="h-3 w-3 text-ink/35" />
            </ToolButton>
            {moreOpen ? (
              <div className="menu-panel absolute right-0 top-full z-30 mt-1 w-44 rounded-lg border border-ink/10 bg-white p-1 shadow-lg">
                <button
                  type="button"
                  onClick={() => {
                    setMoreOpen(false);
                    void refresh();
                  }}
                  className="flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                >
                  <RefreshCw className="h-3.5 w-3.5 text-ink/50" />
                  刷新
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setMoreOpen(false);
                    void saveCanvasState(true);
                  }}
                  className="flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                >
                  <Save className="h-3.5 w-3.5 text-ink/50" />
                  立即保存
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setMoreOpen(false);
                    void updateCover(true);
                  }}
                  className="flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                >
                  <FileImage className="h-3.5 w-3.5 text-ink/50" />
                  更新封面
                </button>
                <div className="my-1 h-px bg-ink/10" />
                <button
                  type="button"
                  onClick={() => {
                    setMoreOpen(false);
                    const currentEditor = editorRef.current;
                    const payload = currentEditor ? collectCanvasPayload(currentEditor) : { elements: [] };
                    setExportImageCount(payload.elements.filter((element) => element.elementType === "image").length);
                    setExportOpen(true);
                    setImportOpen(false);
                  }}
                  className="flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5"
                >
                  <Download className="h-3.5 w-3.5 text-ink/50" />
                  导出
                </button>
                <button
                  type="button"
                  disabled={taskRunning || importBusy}
                  onClick={() => {
                    setMoreOpen(false);
                    setImportOpen(true);
                    setExportOpen(false);
                  }}
                  title={taskRunning ? "AI 任务运行中，暂不能覆盖导入" : "导入项目并覆盖当前画布"}
                  className="flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs text-ink transition hover:bg-accent/5 disabled:cursor-not-allowed disabled:opacity-45"
                >
                  <Upload className="h-3.5 w-3.5 text-ink/50" />
                  导入
                </button>
              </div>
            ) : null}
          </div>

          <ToolButton
            className="w-8 px-0"
            onClick={() => {
              setToolbarHidden(true);
              setInsertOpen(false);
              setMoreOpen(false);
              setLayoutOpen(false);
            }}
            title="隐藏工具栏"
          >
            <ChevronUp className="h-4 w-4" />
          </ToolButton>
          <input
            ref={fileInputRef}
            type="file"
            className="hidden"
            accept="image/*"
            onChange={(event) => {
              const file = event.target.files?.[0];
              if (file) {
                void addImage(file);
              }
              event.target.value = "";
            }}
          />
        </div>
        )}

        {statusOpen ? (
          <div className={`absolute left-4 z-20 flex max-w-[26rem] items-start gap-2 rounded-lg border border-ink/10 bg-white/95 px-3 py-2 text-xs text-ink/60 shadow-sm backdrop-blur ${toolbarHidden ? "top-16" : "top-24"}`}>
            <Shield className="mt-0.5 h-3.5 w-3.5 shrink-0" />
            <div className="min-w-0">
              <div className="break-words">{message}</div>
              <div className="mt-1 text-[11px] text-ink/45">{saveStatusText(saveStatus)}</div>
            </div>
            <IconButton
              className="h-6 w-6 shrink-0"
              title="隐藏状态提示"
              aria-label="隐藏状态提示"
              onClick={() => toggleStatusOpen(false)}
            >
              <X className="h-3.5 w-3.5" />
            </IconButton>
          </div>
        ) : (
          <IconButton
            className={`absolute left-4 z-20 h-8 w-8 ${toolbarHidden ? "top-16" : "top-24"}`}
            title="显示状态提示"
            aria-label="显示状态提示"
            onClick={() => toggleStatusOpen(true)}
          >
            <Shield className="h-3.5 w-3.5" />
          </IconButton>
        )}

        <div className="absolute inset-0">
          <CanvasNavigationDataProvider value={canvasNavData}>
            <Tldraw
              store={store}
              onMount={onMount}
              hideUi
              autoFocus={false}
              className="h-full w-full"
              shapeUtils={whiteboardShapeUtils}
              bindingUtils={whiteboardBindingUtils}
              components={{ ContextMenu: CanvasOnlyContextMenu, SelectionForeground: LogicSelectionForeground, InFrontOfTheCanvas: CanvasNavigation }}
            />
          </CanvasNavigationDataProvider>
          {taskRunning || importBusy ? (
            <div
              className="absolute inset-0 z-10 cursor-wait bg-white/5"
              title={importBusy ? "项目导入中，画布暂不可编辑" : "AI 任务执行中，画布暂不可编辑"}
            />
          ) : null}
          {/* 逻辑图折叠控件：覆盖在画布上，按节点位置实时定位 */}
          {layoutStyle === "LOGIC" && editorReady ? (
            <MindmapCollapse
              editor={editorRef.current}
              shapes={shapes}
              edges={edges}
              busy={collapseBusy}
              onToggle={toggleCollapse}
            />
          ) : null}
        </div>

        {editorReady ? <ElementInspector editor={editorRef.current} /> : null}
      </section>

      {aiEnabled ? (
        <TaskPanel
          boardId={boardId}
          tasks={tasks}
          connection={connection}
          onAssist={assistWithCanvas}
          onAbortTask={onAbortTask}
          selectionCount={selectionCount}
        />
      ) : null}

      <ExportDialog
        open={exportOpen}
        hasSelection={hasCanvasSelection}
        exporting={exportBusy}
        projectImageCount={exportImageCount}
        projectMaxImages={projectMaxImages}
        onClose={() => setExportOpen(false)}
        onExport={runExport}
      />
      <ImportProjectDialog
        open={importOpen}
        mode="overwrite"
        currentRevision={boardRevision}
        currentBoardId={boardId}
        confirmDisabled={taskRunning || importBusy}
        disabledHint={taskRunning ? "AI 任务运行中，暂不能覆盖导入" : undefined}
        onClose={() => setImportOpen(false)}
        onConfirm={importProjectOverwrite}
      />
    </div>
  );
}

/** 合并两次统一增量：changed 按 id 后到覆盖，删除集合取并集，revision 取最新值 */
function combineBoardDeltas(base: BoardMutationDelta | null, next: BoardMutationDelta): BoardMutationDelta {
  const shapeById = new Map<string, BoardShape>();
  const edgeById = new Map<string, BoardEdge>();
  const removedShapeIds = new Set<string>(base?.removedShapeIds ?? []);
  const removedEdgeIds = new Set<string>(base?.removedEdgeIds ?? []);
  for (const shape of base?.changedShapes ?? []) {
    shapeById.set(shape.id, shape);
  }
  for (const edge of base?.changedEdges ?? []) {
    edgeById.set(edge.id, edge);
  }
  for (const shape of next.changedShapes ?? []) {
    shapeById.set(shape.id, shape);
  }
  for (const edge of next.changedEdges ?? []) {
    edgeById.set(edge.id, edge);
  }
  for (const id of next.removedShapeIds ?? []) {
    removedShapeIds.add(id);
    shapeById.delete(id);
  }
  for (const id of next.removedEdgeIds ?? []) {
    removedEdgeIds.add(id);
    edgeById.delete(id);
  }
  return {
    changedShapes: [...shapeById.values()],
    changedEdges: [...edgeById.values()],
    removedShapeIds: [...removedShapeIds],
    removedEdgeIds: [...removedEdgeIds],
    revision: next.revision ?? base?.revision
  };
}

/**
 * 清理 tldraw 里"后端已删除、但本地仍残留"的结构元素。
 * 只清理曾经属于后端结构的 id（knownIds）：
 * - geo / mindmap-node 图形节点：uuid 不在后端可见 shapes → 删除
 * - arrow / mindmap-edge 连线：uuid 不在后端可见 edges → 删除
 * - image 图片：uuid 不在后端 assets → 删除
 * 当前自由元素（freeIds）和用户手绘元素不受影响。返回清理数量。
 */
function removeOrphanShapes(editor: TldrawEditor, shapes: BoardShape[], edges: BoardEdge[],
    assets: BoardAsset[], freeIds: Set<string>, knownIds: Set<string>): number {
  // 折叠节点的后代按"不存在"处理：本地删除，展开后由后端数据重建
  const hidden = hiddenShapeIds(shapes, edges);
  const shapeUuids = new Set(shapes.filter((s) => !hidden.has(s.id)).map((s) => s.id));
  const edgeUuids = new Set(edges
    .filter((e) => !hidden.has(e.fromShapeId) && !hidden.has(e.toShapeId))
    .map((e) => e.id));
  const assetUuids = new Set(assets.map((a) => a.id));
  const toDelete: ReturnType<typeof createShapeId>[] = [];
  for (const shape of editor.getCurrentPageShapes()) {
    const rawId = String(shape.id).replace(/^shape:/, "");
    if (freeIds.has(rawId) || !knownIds.has(rawId)) {
      continue;
    }
    if ((shape.type === "geo" || shape.type === "mindmap-node") && !shapeUuids.has(rawId)) {
      toDelete.push(shape.id);
    } else if ((shape.type === "arrow" || shape.type === "mindmap-edge") && !edgeUuids.has(rawId)) {
      toDelete.push(shape.id);
    } else if (shape.type === "image" && !assetUuids.has(rawId)) {
      toDelete.push(shape.id);
    }
  }
  if (toDelete.length > 0) {
    // 后端已删除的结构连线仍是锁定元素，普通删除会跳过
    deleteShapesForced(editor, toDelete);
  }
  return toDelete.length;
}

/** 自由元素 id（shape:xxx）转成 raw id 集合，供残留清理跳过当前自由元素 */
function freeShapeRawIds(elements: BoardCanvasElement[]): Set<string> {
  return new Set(elements
    .filter((element) => element.elementId.startsWith("shape:"))
    .map((element) => element.elementId.replace(/^shape:/, "")));
}

/**
 * 以当前视口中心为锚点计算新元素坐标（叠加数量偏移，连续添加向四周展开）。
 * 只用于用户交互式添加。
 */
function viewportPlacement(editor: TldrawEditor, index: number) {
  const center = editor.getViewportPageBounds().center;
  const column = index % 3;
  const row = Math.floor(index / 3) % 3;
  return {
    x: center.x - 170 + column * 240,
    y: center.y - 110 + row * 180
  };
}

/** 触发浏览器下载；导出统一走这里，避免各导出入口重复创建对象 URL。 */
function downloadBlob(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}

function saveStatusText(status: SaveStatus) {
  switch (status) {
    case "saving":
      return "正在保存";
    case "saved":
      return "已保存";
    case "error":
      return "保存失败，正在重试";
    case "idle":
    default:
      return "未保存";
  }
}
