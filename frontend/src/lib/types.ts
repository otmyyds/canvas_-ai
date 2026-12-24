/**
 * 前端全局类型定义。
 * 与后端 API 返回的 JSON 结构一一对应（后端 DTO 镜像）。
 * 改动时需与后端 DTO 保持同步。
 */

/** 画布：私有/只读分享 */
/** 思维导图排布风格：RADIAL 树形图（径向）/ LOGIC 逻辑图（根居中，分支左右展开） */
export type BoardLayoutStyle = "RADIAL" | "LOGIC";

/** 运行时能力开关（来自 GET /api/meta） */
export type MetaFeatures = {
  version: string;
  aiEnabled: boolean;
  sourceUploadEnabled: boolean;
  imageUploadEnabled: boolean;
  shareEnabled: boolean;
  registrationEnabled: boolean;
  setupEnabled: boolean;
  /** 项目 JSON 导出/导入允许的最大图片元素数量 */
  projectMaxImages: number;
};

export type Board = {
  id: string;
  title: string;
  visibility: "PRIVATE" | "SHARED_READONLY";
  /** 当前画布的思维导图排布风格 */
  layoutStyle: BoardLayoutStyle;
  /** 节点总数超过该值后只允许逻辑图 */
  radialMaxNodes: number;
  /** 封面版本，只用于给封面 URL 加 ?v= 绕开浏览器缓存，不代表有没有封面 */
  coverVersion: number;
  /** 当前画布是否真的有封面；删封面后 coverVersion 仍会递增，只能用这个字段判断 */
  hasCover: boolean;
  /** 画布内容 revision */
  revision?: number;
  createdAt: string;
  updatedAt: string;
};

/** 首页画布分页结果（GET /api/boards） */
export type BoardPage = {
  items: Board[];
  /** 当前页，从 1 开始 */
  page: number;
  size: number;
  total: number;
  totalPages: number;
};

/** 连线（连接两个图形节点） */
export type BoardEdge = {
  id: string;
  boardId: string;
  fromShapeId: string;
  toShapeId: string;
  label?: string;
  style?: string;
  color?: string;
  weight?: number;
  /** 同一父节点下的兄弟顺序，布局按它排列 */
  sortOrder: number;
  /** 逻辑图一级分支的固定侧；null 表示按两侧高度自动分配 */
  side?: "LEFT" | "RIGHT" | null;
  createdAt: string;
};

/** 图形节点（思维导图/流程图节点，存 shapes 表） */
export type BoardShape = {
  id: string;
  boardId: string;
  title: string;
  shape: string;
  level: number;
  x: number;
  y: number;
  width: number;
  height: number;
  /** 纳管自由图形时保存的视觉属性（geo/color/fill/dash），切回树形图时还原 */
  visual?: Record<string, string> | null;
  /** 是否折叠：折叠后其后代节点不参与布局与画布渲染 */
  collapsed?: boolean;
  /** 创建时间：撤销恢复被删除节点时尽量保持原始顺序 */
  createdAt?: string;
  /** 逻辑图 fork 节点是否被用户手动调整过尺寸 */
  manualSize?: boolean;
};


/** 画布自由元素（tldraw shape record） */
export type BoardCanvasElement = {
  elementId: string;
  elementType: string;
  recordJson: string;
  x?: number | null;
  y?: number | null;
  width?: number | null;
  height?: number | null;
  assetId?: string | null;
  /** 服务端逐元素版本号：读取响应返回，保存时对已存在元素必须回传；新元素不传 */
  version?: number;
};

/** 画布自由元素绑定（tldraw binding record） */
export type BoardCanvasBinding = {
  bindingId: string;
  bindingType: string;
  recordJson: string;
};

/** 画布规范化读取结果 */
export type BoardCanvasResponse = {
  revision: number;
  shapes: BoardShape[];
  edges: BoardEdge[];
  elements: BoardCanvasElement[];
  bindings: BoardCanvasBinding[];
};

/** 保存自由元素时的请求体：必须携带当前画布 revision 与已有元素版本号 */
export type BoardCanvasSaveRequest = {
  expectedRevision: number;
  elements: BoardCanvasElement[];
  bindings: BoardCanvasBinding[];
};

/** 画布自由元素保存响应：最新 revision + 服务端元素版本号（含新插入元素） */
export type CanvasRevisionResponse = {
  revision: number;
  elementVersions: { elementId: string; version: number }[];
};

/** 手动编辑画布结构的统一增量响应 */
export type BoardMutationResponse = {
  revision: number;
  changedShapes: BoardShape[];
  changedEdges: BoardEdge[];
  removedShapeIds: string[];
  removedEdgeIds: string[];
};

/** 手动修改的统一增量内容：合并变更元素并删除指定 id */
export type BoardMutationDelta = {
  changedShapes: BoardShape[];
  changedEdges: BoardEdge[];
  /** 本次修改后的画布 revision */
  revision?: number;
  removedShapeIds?: string[];
  removedEdgeIds?: string[];
};

/** 新建节点的增量结果：created 是新建节点，其余字段与统一增量一致 */
export type ShapeMutationDelta = BoardMutationDelta & {
  created: BoardShape;
};

/** 切换布局风格的响应：最新画布 + revision + 重排后的变更节点 */
export type BoardLayoutUpdateResponse = {
  board: Board;
  revision: number;
  changedShapes: BoardShape[];
};

/** 分享画布的只读数据（标题 + 图形节点 + 连线 + 快照 + 布局风格；不下发 boardId） */
export type SharedBoard = {
  title: string;
  shapes: BoardShape[];
  edges: BoardEdge[];
  /** 决定只读页用逻辑图 fork 样式还是普通 geo 样式渲染 */
  layoutStyle: BoardLayoutStyle;
  elements: BoardCanvasElement[];
  bindings: BoardCanvasBinding[];
  assets: SharedAsset[];
};

export type SharedAsset = {
  id: string;
  mimeType: string;
  width: number | null;
  height: number | null;
};

/** AI 生成图片资产（存 assets 表） */
export type BoardAsset = {
  id: string;
  boardId: string;
  mimeType: string;
  width: number | null;
  height: number | null;
  createdAt: string;
};

/** AI 任务类型（决定生成方式与 prompt 约束；AGENT_PLAN 是由多条步骤组成的计划任务） */
export type AiTaskType =
  | "AGENT_PLAN"
  | "DOCUMENT_SUMMARY"
  | "CANVAS_STRUCTURE"
  | "STUDY_PLAN"
  | "PRODUCT_REQUIREMENT"
  | "GENERATE_MINDMAP"
  | "GENERATE_FLOWCHART"
  | "GENERATE_IMAGE"
  | "EDIT_ELEMENT"
  | "CLEAR_CANVAS";

/** AI 任务状态机：创建→排队→执行→成功/失败/中断 */
export type AiTaskStatus = "CREATED" | "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED" | "ABORTING" | "ABORTED";

/** 步骤状态：SKIPPED 表示因前序步骤失败而未执行 */
export type AiTaskStepStatus = "PENDING" | "RUNNING" | "DONE" | "FAILED" | "ABORTED" | "SKIPPED";

/** 任务步骤（计划中的一步：类型、顺序、用户可读说明、执行结果） */
export type AiTaskStep = {
  id: string;
  /** 步骤序号，从 1 开始 */
  seq: number;
  /** 步骤类型，复用 AiTaskType */
  stepType?: AiTaskType;
  title: string;
  /** 给用户看的本步说明 */
  description?: string;
  status: AiTaskStepStatus;
  progress: number;
  message?: string;
  /** 步骤执行过程中的完整工作日志（按时间顺序追加，完成后保留） */
  workLogs?: string[];
  /** 完成后的实际效果说明 */
  resultMessage?: string;
  /** 失败原因 */
  errorMessage?: string;
  startedAt?: string;
  finishedAt?: string;
  createdAt: string;
};

/** AI 任务完整信息（含步骤列表，前端 TaskCard 渲染用） */
export type AiTask = {
  id: string;
  boardId: string;
  type: AiTaskType;
  prompt: string;
  status: AiTaskStatus;
  progress: number;
  currentStep?: string;
  abortRequested: boolean;
  resultJson?: string;
  errorMessage?: string;
  startedAt?: string;
  finishedAt?: string;
  createdAt: string;
  steps: AiTaskStep[];
  /** 顶层运行的模型调用次数（分支/审查用量已计入父运行） */
  modelCalls: number;
  toolCalls: number;
  totalTokens: number;
  /** 分支 Worker 数量 */
  branchCount: number;
};

/** AI 助手统一响应：kind=reply 返回纯文本，kind=task 返回后台执行的任务；sessionId 用于多轮会话 */
export type AssistResult =
  | { kind: "reply"; reply: string; sessionId?: string | null }
  | { kind: "task"; task: AiTask; sessionId?: string | null };

/** 上传资料文件（TXT/MD 等自动解析为可检索文本） */
export type SourceFile = {
  id: string;
  boardId: string;
  storageKey: string;
  filename: string;
  mimeType: string;
  size: number;
  textExcerpt?: string;
  parseStatus: "PENDING" | "PARSING" | "READY" | "FAILED";
  /** 向量化状态：决定资料是否可被 AI 检索 */
  vectorStatus?: "PENDING" | "VECTORIZING" | "READY" | "FAILED";
  /** 最近一次向量化失败原因 */
  vectorError?: string | null;
  createdAt: string;
};

/**
 * AI 产出/WebSocket 推送的画布动作。
 * create_shape 建图形节点，connect 连线，update_shape 修改节点，delete_shape 删节点。
 */
export type BoardAction =
  | {
      type: "create_shape";
      id?: string;
      title: string;
      shape?: string;
      level?: number;
      x: number;
      y: number;
      width?: number;
      height?: number;
    }
  | {
      type: "connect";
      fromShapeId: string;
      toShapeId: string;
      label?: string;
      style?: string;
      color?: string;
      weight?: number;
    }
  | {
      type: "update_shape";
      shapeId: string;
      title?: string;
      shape?: string;
      level?: number;
    }
  | {
      type: "delete_shape";
      shapeId: string;
    };

/** WebSocket 推送的任务事件（前端 use-task-stream 消费） */
export type TaskEvent = {
  type: "task.created" | "task.step" | "task.progress" | "task.actions" | "task.aborted" | "task.failed" | "task.done";
  taskId: string;
  boardId: string;
  stepId?: string;
  title?: string;
  status?: string;
  progress: number;
  message?: string;
  actions?: BoardAction[];
  /** 任务类型（AiTaskType），清空画布等前端需据此响应（如 CLEAR_CANVAS） */
  taskType?: string;
  /** 步骤类型（任务级事件为空） */
  stepType?: AiTaskType;
  /** 步骤序号（任务级事件为空） */
  seq?: number;
  error?: string;
  emittedAt: string;
};

/** 画布相机（tldraw camera） */
export type ProjectCamera = {
  x: number;
  y: number;
  z: number;
};

/** 项目文件导入响应 */
export type ProjectImportResponse = {
  boardId: string;
  revision: number;
  title: string;
  camera: ProjectCamera | null;
  layoutStyle: BoardLayoutStyle;
};
