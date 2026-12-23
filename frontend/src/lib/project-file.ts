import type { BoardLayoutStyle, ProjectCamera } from "@/lib/types";

/** 前端本地解析出的项目文件预览信息（导入前确认用） */
export type ProjectFilePreview = {
  title: string;
  layoutStyle: BoardLayoutStyle;
  shapeCount: number;
  edgeCount: number;
  imageCount: number;
  sourceBoardId?: string;
  sourceRevision?: number;
  exportedAt?: string;
  camera?: ProjectCamera | null;
};

type RawProjectFile = {
  format?: unknown;
  version?: unknown;
  sourceBoardId?: unknown;
  sourceRevision?: unknown;
  exportedAt?: unknown;
  board?: { title?: unknown; layoutStyle?: unknown; camera?: unknown };
  graph?: { shapes?: unknown; edges?: unknown };
  canvas?: { records?: unknown };
  assets?: unknown;
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** 解析项目文件文本，只做预览所需的格式/版本校验；完整校验由后端导入服务执行 */
export function parseProjectFilePreview(text: string): ProjectFilePreview {
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new Error("项目文件不是有效的 JSON");
  }
  if (!isRecord(parsed)) {
    throw new Error("项目文件根节点必须是 JSON 对象");
  }
  const raw = parsed as RawProjectFile;
  if (raw.format !== "doc-canvas-project") {
    throw new Error("项目文件格式不正确，需要 doc-canvas-project");
  }
  if (raw.version !== 1) {
    throw new Error("不支持的项目文件版本，仅支持 version 1");
  }
  const shapes = Array.isArray(raw.graph?.shapes) ? raw.graph.shapes : null;
  const edges = Array.isArray(raw.graph?.edges) ? raw.graph.edges : null;
  const records = Array.isArray(raw.canvas?.records) ? raw.canvas.records : null;
  if (!shapes || !edges || !records) {
    throw new Error("项目文件缺少 graph 或 canvas 数据");
  }
  let imageCount = 0;
  for (const record of records) {
    if (!isRecord(record)) {
      continue;
    }
    const typeName = typeof record.typeName === "string" ? record.typeName : "shape";
    if (typeName === "shape" && record.type === "image") {
      imageCount += 1;
    }
  }
  const layoutValue = raw.board?.layoutStyle;
  const layoutStyle: BoardLayoutStyle = layoutValue === "LOGIC" ? "LOGIC" : "RADIAL";
  const title = typeof raw.board?.title === "string" && raw.board.title.trim()
    ? raw.board.title.trim()
    : "导入画布";
  let camera: ProjectCamera | null = null;
  const cameraRaw = raw.board?.camera;
  if (isRecord(cameraRaw)
    && typeof cameraRaw.x === "number" && Number.isFinite(cameraRaw.x)
    && typeof cameraRaw.y === "number" && Number.isFinite(cameraRaw.y)
    && typeof cameraRaw.z === "number" && Number.isFinite(cameraRaw.z) && cameraRaw.z > 0) {
    camera = { x: cameraRaw.x, y: cameraRaw.y, z: cameraRaw.z };
  }
  return {
    title,
    layoutStyle,
    shapeCount: shapes.length,
    edgeCount: edges.length,
    imageCount,
    sourceBoardId: typeof raw.sourceBoardId === "string" ? raw.sourceBoardId : undefined,
    sourceRevision: typeof raw.sourceRevision === "number" ? raw.sourceRevision : undefined,
    exportedAt: typeof raw.exportedAt === "string" ? raw.exportedAt : undefined,
    camera
  };
}

const IMPORT_CAMERA_PREFIX = "dc_import_camera_";

/** 导入新画布后跳转前暂存相机，目标页初始化时取一次并清除 */
export function stashImportedCamera(boardId: string, camera: ProjectCamera | null | undefined) {
  if (!camera || typeof window === "undefined") {
    return;
  }
  window.sessionStorage.setItem(`${IMPORT_CAMERA_PREFIX}${boardId}`, JSON.stringify(camera));
}

/** 读取并清除某个画布待恢复的导入相机 */
export function takeImportedCamera(boardId: string): ProjectCamera | null {
  if (typeof window === "undefined") {
    return null;
  }
  const key = `${IMPORT_CAMERA_PREFIX}${boardId}`;
  const raw = window.sessionStorage.getItem(key);
  if (!raw) {
    return null;
  }
  window.sessionStorage.removeItem(key);
  try {
    const parsed = JSON.parse(raw) as Partial<ProjectCamera>;
    if (typeof parsed.x === "number" && typeof parsed.y === "number"
      && typeof parsed.z === "number" && parsed.z > 0) {
      return { x: parsed.x, y: parsed.y, z: parsed.z };
    }
  } catch {
    return null;
  }
  return null;
}

/** 读取用户选择的项目文件文本；前端只做大小硬上限保护，最终上限由后端校验 */
export async function readProjectFileText(file: File): Promise<string> {
  if (file.size > 80 * 1024 * 1024) {
    throw new Error("项目文件不能超过 80MB");
  }
  return file.text();
}
