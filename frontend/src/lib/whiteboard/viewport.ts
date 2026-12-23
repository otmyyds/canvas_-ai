import { Box } from "tldraw";
import type { Editor as TldrawEditor } from "@tldraw/editor";
import type { BoardEdge, BoardShape } from "@/lib/types";
import { hiddenShapeIds, type GraphViewport } from "@/lib/whiteboard/shape-render";

/** 可见结构化节点超过该值时，初始视角定位根节点并保持可读缩放 */
export const LARGE_BOARD_THRESHOLD = 500;
/** 结构化节点视口同步的缓冲区比例 */
export const VIEWPORT_BUFFER_RATIO = 0.25;

/** 等待 tldraw 容器拿到实际视口尺寸，避免初始相机和水合使用 0x0 视口 */
export async function waitForViewportSize(editor: TldrawEditor): Promise<void> {
  for (let attempt = 0; attempt < 40; attempt++) {
    const bounds = editor.getViewportScreenBounds();
    if (bounds.w >= 10 && bounds.h >= 10) {
      return;
    }
    await new Promise((resolve) => window.setTimeout(resolve, 25));
  }
}

/**
 * 首次进入画布设置相机：
 * - 小画布按全部可见节点包围盒 fit；
 * - 大画布居中根节点并保持缩放 1，由用户平移逐步加载其余节点。
 */
export function applyInitialCamera(editor: TldrawEditor, shapes: BoardShape[], edges: BoardEdge[]): void {
  const hidden = hiddenShapeIds(shapes, edges);
  const visible = shapes.filter((shape) => !hidden.has(shape.id));
  if (visible.length === 0) {
    return;
  }
  if (visible.length > LARGE_BOARD_THRESHOLD) {
    const incoming = new Set(edges.map((edge) => edge.toShapeId));
    const root = visible.find((shape) => shape.level === 0 && !incoming.has(shape.id)) ?? visible[0];
    const screen = editor.getViewportScreenBounds();
    const centerX = root.x + root.width / 2;
    const centerY = root.y + root.height / 2;
    const zoom = 1;
    editor.setCamera({
      x: -(centerX - screen.w / (2 * zoom)),
      y: -(centerY - screen.h / (2 * zoom)),
      z: zoom
    }, { animation: { duration: 0 }, immediate: true });
    return;
  }
  let minX = Number.POSITIVE_INFINITY;
  let minY = Number.POSITIVE_INFINITY;
  let maxX = Number.NEGATIVE_INFINITY;
  let maxY = Number.NEGATIVE_INFINITY;
  for (const shape of visible) {
    minX = Math.min(minX, shape.x);
    minY = Math.min(minY, shape.y);
    maxX = Math.max(maxX, shape.x + shape.width);
    maxY = Math.max(maxY, shape.y + shape.height);
  }
  const padding = 48;
  editor.zoomToBounds(new Box(minX - padding, minY - padding,
    maxX - minX + padding * 2, maxY - minY + padding * 2),
    { animation: { duration: 0 }, immediate: true });
}

/** 当前视口对应的渲染范围：四边扩 25% 作为视口裁剪缓冲区 */
export function renderViewportForEditor(editor: TldrawEditor): GraphViewport {
  const bounds = editor.getViewportPageBounds();
  const width = bounds.maxX - bounds.minX;
  const height = bounds.maxY - bounds.minY;
  const padX = width * VIEWPORT_BUFFER_RATIO;
  const padY = height * VIEWPORT_BUFFER_RATIO;
  return {
    minX: bounds.minX - padX,
    minY: bounds.minY - padY,
    maxX: bounds.maxX + padX,
    maxY: bounds.maxY + padY
  };
}
