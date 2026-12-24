import { useEffect, useRef } from "react";
import { T } from "@tldraw/validate";
import { Vec, resizeBox } from "@tldraw/editor";
import type { TLResizeInfo } from "@tldraw/editor";
import {
  BaseBoxShapeUtil,
  BindingUtil,
  Box,
  FONT_FAMILIES,
  HTMLContainer,
  PathBuilder,
  Rectangle2d,
  RichTextLabel,
  RichTextSVG,
  ShapeUtil,
  SVGContainer,
  TEXT_PROPS,
  TldrawSelectionForeground,
  createBindingId,
  defaultBindingUtils,
  defaultShapeUtils,
  getCursor,
  renderHtmlFromRichTextForMeasurement,
  renderPlaintextFromRichText,
  toDomPrecision,
  useDefaultColorTheme,
  useEditor,
  useSelectionEvents,
  useTransform,
  useValue
} from "tldraw";
import type {
  Editor as TldrawEditor,
  Geometry2d,
  TLBaseBinding,
  TLBaseShape,
  TLRichText,
  TLSelectionForegroundProps,
  TLShapeId,
  TLShapePartial
} from "tldraw";
import {
  commitReorder,
  computeReorder,
  hideReorderIndicator,
  showReorderIndicator
} from "@/lib/whiteboard/logic-reorder";
import type { ReorderPlan } from "@/lib/whiteboard/logic-reorder";
import {
  computeLogicEdgeGeometry,
  isCollapsedLogicEdge
} from "@/lib/whiteboard/logic-edge-geometry";

/**
 * 逻辑图（Freeplane fork 风格）专用的自定义图形：
 * - mindmap-node：无边框纯文字节点，尺寸随标题收缩；
 * - mindmap-edge：三次贝塞尔连线，灰色 1px、无箭头，两端绑定到节点侧边中点。
 * 只在 LOGIC 布局的思维导图分量里使用，树形图与流程图仍用 geo/arrow。
 */

/** fork 节点的字体参数，必须与后端 NodeSizeEstimator.estimateFork 完全一致 */
const FORK_FONT_SIZE = 22;
const FORK_LINE_HEIGHT = TEXT_PROPS.lineHeight;
const FORK_PADDING = 8;
/** 手动调整时每边最大留白 16px（宽高共用），边框始终贴近文字 */
const FORK_MAX_PADDING = 16;
/** 手动收缩时允许拖到的最小宽度，文字按新宽度自动折行 */
const FORK_MIN_WIDTH = 40;
/** 输入文字时的默认编辑宽度：文字在固定宽度内折行不抖动；退出编辑后短文本再收回贴近文字宽（不限制手动拖宽） */
const FORK_AUTO_MAX_WIDTH = 300;
const FORK_MIN_HEIGHT = 30;
/** 连线固定颜色（Freeplane 默认边色） */
const EDGE_COLOR = "#808080";
/**
 * 改宽预览单帧允许移动的节点上限：
 * 超过后只移动直接子节点，避免整棵大树逐帧更新拖慢拖拽；
 * 松手后由后端一次性重排并同步最终位置。
 */
const RESIZE_PREVIEW_MAX_NODES = 200;

const richTextValidator = T.object({ type: T.string, content: T.arrayOf(T.unknown) });

/** 节点属性：宽高 + 富文本，与 geo 的 richText 结构一致 */
export type MindmapNodeShape = TLBaseShape<
  "mindmap-node",
  { w: number; h: number; richText: TLRichText }
>;

/** 连线属性：路径点相对图形左上角，便于整体平移 */
export type MindmapEdgeShape = TLBaseShape<
  "mindmap-edge",
  {
    startX: number;
    startY: number;
    cp1X: number;
    cp1Y: number;
    cp2X: number;
    cp2Y: number;
    endX: number;
    endY: number;
  }
>;

/** 连线绑定：terminal 区分起止两端 */
export type MindmapEdgeBinding = TLBaseBinding<"mindmap-edge", { terminal: "start" | "end" }>;

/** 用户在本次会话中手动左右拖过宽度的节点：打字时保持用户拖好的宽度，不自动改宽 */
const manualWidthShapeIds = new WeakMap<TldrawEditor, Set<string>>();

function markManualWidthShape(editor: TldrawEditor, shapeId: string) {
  let set = manualWidthShapeIds.get(editor);
  if (!set) {
    set = new Set();
    manualWidthShapeIds.set(editor, set);
  }
  set.add(String(shapeId));
}

function hasManualWidthShape(editor: TldrawEditor, shapeId: string): boolean {
  return manualWidthShapeIds.get(editor)?.has(String(shapeId)) ?? false;
}

function forkHeightForWidth(editor: TldrawEditor, shape: MindmapNodeShape, width: number): number {
  const measured = measureForkText(editor, shape, width);
  return Math.max(FORK_MIN_HEIGHT, Math.ceil(measured.h) + FORK_PADDING * 2);
}

/**
 * 节点的生长方向：父在左则向右生长（1），父在右（左分支）则向左生长（-1）。
 * 根节点默认向右生长（左边缘锚定）。
 */
function growthDirection(editor: TldrawEditor, shapeId: TLShapeId): 1 | -1 {
  const nodeBounds = editor.getShapePageBounds(shapeId);
  if (!nodeBounds) {
    return 1;
  }
  const endBinding = editor
    .getBindingsToShape<MindmapEdgeBinding>(shapeId, "mindmap-edge")
    .find((binding) => binding.props.terminal === "end");
  if (!endBinding) {
    return 1;
  }
  const edgeBindingsList = editor.getBindingsFromShape<MindmapEdgeBinding>(endBinding.fromId, "mindmap-edge");
  const startBinding = edgeBindingsList.find((binding) => binding.props.terminal === "start");
  if (!startBinding) {
    return 1;
  }
  const parentBounds = editor.getShapePageBounds(startBinding.toId);
  if (!parentBounds) {
    return 1;
  }
  return nodeBounds.center.x >= parentBounds.center.x ? 1 : -1;
}

/**
 * 打字改宽时把对应方向的后代子树按宽度变化量同步平移，保持父子间距恒定，避免节点延伸压住父/子导致连线交叉。
 * 复用 resizePreviews 标记，让 collectUserEdits 跳过这些后代预览坐标、不落库；退出编辑时统一清理并刷新基线。
 */
function syncTypingWidthDescendants(editor: TldrawEditor, nodeId: TLShapeId, dx: number) {
  if (Math.abs(dx) < 0.01) {
    return;
  }
  const handle = dx > 0 ? "right" : "left";
  // 只用于让 collectUserEdits 识别“这是预览移动，不要回写后代”
  resizePreviews.set(editor, {
    shapeId: nodeId,
    handle,
    descendants: new Map(),
    appliedDx: 0
  });
  const dir: 1 | -1 = dx > 0 ? 1 : -1;
  let descendants = collectDirectionalDescendantPositions(editor, nodeId, dir);
  if (descendants.size > RESIZE_PREVIEW_MAX_NODES) {
    descendants = collectDirectionalChildPositions(editor, nodeId, dir);
  }
  if (descendants.size === 0) {
    return;
  }
  editor.run(() => {
    editor.updateShapes(
      [...descendants].map(([id, position]) => ({
        id,
        type: "mindmap-node" as const,
        x: position.x + dx,
        y: position.y
      }))
    );
  }, { history: "ignore" });
}

/**
 * fork 节点文字渲染：用独立函数组件承载 hooks。
 * ShapeUtil.component 是普通方法，直接写 hooks 会被 eslint 规则误判，也不利于 hook 顺序稳定。
 */
function MindmapNodeLabel({ editor, shape }: { editor: TldrawEditor; shape: MindmapNodeShape }) {
  const theme = useDefaultColorTheme();
  const isSelected = useValue(
    "mindmap-node-selected",
    () => editor.getOnlySelectedShapeId() === shape.id,
    [editor, shape.id]
  );
  const isEditing = useValue(
    "mindmap-node-editing",
    () => editor.getEditingShapeId() === shape.id,
    [editor, shape.id]
  );

  // 退出编辑时结束打字改宽预览：触发基线重建，后续由后端重排 delta 对齐标准列位置
  useEffect(() => {
    if (!isEditing && isResizePreviewActive(editor)) {
      finishResizePreview(editor);
    }
  }, [editor, isEditing]);

  return (
    // 折行后各行左对齐：短行居中会和上一行错开，左对齐才能贴着上一行继续排
    // 编辑态显式传 textWidth/textHeight：tldraw 编辑时会隐藏静态预览层，不传的话 fit-content 容器会塌缩成很窄的输入框
    <RichTextLabel
      shapeId={shape.id}
      type={shape.type}
      font="draw"
      fontSize={FORK_FONT_SIZE}
      lineHeight={FORK_LINE_HEIGHT}
      padding={FORK_PADDING}
      align="start"
      verticalAlign="middle"
      richText={shape.props.richText}
      isSelected={isSelected}
      labelColor={theme.black.solid}
      wrap
      textWidth={isEditing ? Math.max(1, shape.props.w - FORK_PADDING * 2) : undefined}
      textHeight={isEditing ? Math.max(1, shape.props.h - FORK_PADDING * 2) : undefined}
    />
  );
}

/**
 * 逻辑图 fork 节点只允许左右边框横向缩放：
 * tldraw 的缩放手柄没有按手柄粒度的开关，这里对单选 mindmap-node 渲染一套精简的选择前景：
 * 只保留选中描边和左右两条缩放热区（竖直方向避开四角），去掉上下边框、四角和旋转手柄。
 * 其余图形（geo/arrow 等）及多选仍走 tldraw 默认前景。
 */
const FORK_EDGE_CLEARANCE_RATIO = 1.5;
/** 左右缩放热区至少保留的屏幕高度（px），避免节点很矮时热区完全消失 */
const FORK_EDGE_MIN_SCREEN_HEIGHT = 4;

/**
 * 逻辑图节点只在远离父节点的一侧提供缩放热区：
 * 后端布局按固定列对齐节点，非根节点拖靠近父节点的一侧松手后位置会被重排回列上，
 * 只保留朝子树方向伸出的手柄，拖动结果与重排结果一致（根节点两侧都保留）。
 */
function resolveForkHandleSides(editor: TldrawEditor, shapeId: TLShapeId): { left: boolean; right: boolean } {
  const bindings = editor.getBindingsToShape<MindmapEdgeBinding>(shapeId, "mindmap-edge");
  const endBinding = bindings.find((binding) => binding.props.terminal === "end");
  if (!endBinding) {
    return { left: true, right: true };
  }
  const edgeBindings = editor.getBindingsFromShape<MindmapEdgeBinding>(endBinding.fromId, "mindmap-edge");
  const startBinding = edgeBindings.find((binding) => binding.props.terminal === "start");
  if (!startBinding) {
    return { left: true, right: true };
  }
  const nodeBounds = editor.getShapePageBounds(shapeId);
  const parentBounds = editor.getShapePageBounds(startBinding.toId);
  if (!nodeBounds || !parentBounds) {
    return { left: true, right: true };
  }
  return nodeBounds.center.x >= parentBounds.center.x
    ? { left: false, right: true }
    : { left: true, right: false };
}

function LogicForkSelectionForeground({ bounds }: TLSelectionForegroundProps) {
  const editor = useEditor();
  const rSvg = useRef<SVGGElement>(null);
  const leftEvents = useSelectionEvents("left");
  const rightEvents = useSelectionEvents("right");
  const view = useValue(
    "logic-fork-selection",
    () => {
      const instance = editor.getInstanceState();
      const only = editor.getOnlySelectedShape();
      return {
        zoom: editor.getZoomLevel(),
        rotation: editor.getSelectionRotation(),
        isDefaultCursor: instance.cursor.type === "default",
        isCoarsePointer: instance.isCoarsePointer,
        isChangingStyle: instance.isChangingStyle,
        isReadonly: editor.getIsReadonly(),
        isBoxState: editor.isInAny(
          "select.idle",
          "select.brushing",
          "select.scribble_brushing",
          "select.pointing_canvas",
          "select.pointing_selection",
          "select.pointing_shape",
          "select.pointing_resize_handle"
        ),
        isControlsState: editor.isInAny("select.idle", "select.pointing_selection", "select.pointing_shape"),
        handleSides: only && only.type === "mindmap-node"
          ? resolveForkHandleSides(editor, only.id)
          : { left: true, right: true }
      };
    },
    [editor]
  );

  const width = bounds.width;
  const height = bounds.height;
  const size = 8 / view.zoom;
  const isTinyX = width < size * 2;
  const isTinyY = height < size * 2;
  const isSmallX = width < size * 4;
  const mobileHandleMultiplier = view.isCoarsePointer ? 1.75 : 1;
  const targetSize = (6 / view.zoom) * mobileHandleMultiplier;
  const targetSizeX = (isSmallX ? targetSize / 2 : targetSize) * (mobileHandleMultiplier * 0.75);

  // 与 TldrawSelectionForeground 相同的容器变换（fork 节点描边不外扩）
  useTransform(rSvg as unknown as Parameters<typeof useTransform>[0], bounds.x, bounds.y, 1, view.rotation, {
    x: 0,
    y: 0
  });

  const showOutline = !view.isChangingStyle && view.isBoxState;
  // 触屏也保留左右热区：fork 节点没有四角手柄，粗指针下靠 mobileHandleMultiplier 放大命中宽度
  const showEdgeHandles =
    !view.isChangingStyle && !view.isReadonly && view.isControlsState && !isTinyX && !isTinyY;
  // 左右热区上下各让出四角一段距离，角落不再出现 <--> 光标，也不会触发缩放
  const edgeMinHeight = FORK_EDGE_MIN_SCREEN_HEIGHT / view.zoom;
  const cornerClearance = targetSize * FORK_EDGE_CLEARANCE_RATIO;
  const edgeInset = Math.max(0, Math.min(cornerClearance, (height - edgeMinHeight) / 2));
  const edgeHeight = Math.max(0, height - edgeInset * 2);
  const edgeWidth = Math.max(1, targetSizeX * 2);
  const handleClass = (visible: boolean) =>
    visible ? "tl-resize-handle tl-transparent" : "tl-resize-handle tl-transparent tl-hidden";
  const handleCursor = view.isDefaultCursor ? getCursor("ew-resize", view.rotation) : undefined;
  // 内联样式优先于全局缩放光标规则，保留随旋转方向变化的缩放光标
  const handleCursorStyle = handleCursor ? { cursor: handleCursor } : undefined;

  return (
    <svg className="tl-overlays__item tl-selection__fg" data-testid="selection-foreground" aria-hidden="true">
      <g ref={rSvg}>
        {showOutline ? (
          <rect
            className="tl-selection__fg__outline"
            width={toDomPrecision(width)}
            height={toDomPrecision(height)}
          />
        ) : null}
        <rect
          {...leftEvents}
          className={handleClass(showEdgeHandles && view.handleSides.left)}
          data-testid="selection.resize.left"
          role="button"
          aria-label="调整宽度（左侧）"
          pointerEvents="all"
          x={toDomPrecision(0 - (isSmallX ? targetSizeX * 2 : targetSizeX))}
          y={toDomPrecision(edgeInset)}
          width={toDomPrecision(edgeWidth)}
          height={toDomPrecision(edgeHeight)}
          cursor={handleCursor}
          style={handleCursorStyle}
        />
        <rect
          {...rightEvents}
          className={handleClass(showEdgeHandles && view.handleSides.right)}
          data-testid="selection.resize.right"
          role="button"
          aria-label="调整宽度（右侧）"
          pointerEvents="all"
          x={toDomPrecision(width - (isSmallX ? 0 : targetSizeX))}
          y={toDomPrecision(edgeInset)}
          width={toDomPrecision(edgeWidth)}
          height={toDomPrecision(edgeHeight)}
          cursor={handleCursor}
          style={handleCursorStyle}
        />
      </g>
    </svg>
  );
}

export function LogicSelectionForeground(props: TLSelectionForegroundProps) {
  const editor = useEditor();
  const isOnlyFork = useValue(
    "only-selected-mindmap-node",
    () => editor.getOnlySelectedShape()?.type === "mindmap-node",
    [editor]
  );
  return isOnlyFork ? <LogicForkSelectionForeground {...props} /> : <TldrawSelectionForeground {...props} />;
}

/** 拖拽中的子树：记录后代节点在拖拽开始时的位置，以及实时计算的排序结果 */
type SubtreeDrag = {
  positions: Map<TLShapeId, { x: number; y: number }>;
  plan: ReorderPlan | null;
};
const subtreeDrags = new WeakMap<TldrawEditor, SubtreeDrag>();
/** 拖拽结束回调：编辑器用它把预览位置写回基线，避免预览坐标被当成用户编辑回写后端 */
const subtreeDragEnds = new WeakMap<TldrawEditor, () => void>();

/** 是否正在整棵子树预览拖拽；预览期间的位置变化不应落库 */
export function isSubtreeDragActive(editor: TldrawEditor): boolean {
  return subtreeDrags.has(editor);
}

/** 注册拖拽结束回调；同一编辑器只保留最新一个 */
export function setSubtreeDragEnd(editor: TldrawEditor, callback: () => void): void {
  subtreeDragEnds.set(editor, callback);
}

export function clearSubtreeDragEnd(editor: TldrawEditor): void {
  subtreeDragEnds.delete(editor);
}

/** 结束拖拽：先移除拖拽状态，再通知编辑器刷新回写基线 */
function finishSubtreeDrag(editor: TldrawEditor): void {
  subtreeDrags.delete(editor);
  subtreeDragEnds.get(editor)?.();
}

/** 拖拽改宽时的子树预览：记录后代起始位置，按宽度变化实时平移，避免节点压住后代导致连线收起 */
type ResizePreview = {
  shapeId: TLShapeId;
  handle: "left" | "right";
  /** 受影响后代在拖拽开始时的位置 */
  descendants: Map<TLShapeId, { x: number; y: number }>;
  /** 当前已应用的水平位移，用于计算每帧增量 */
  appliedDx: number;
};
const resizePreviews = new WeakMap<TldrawEditor, ResizePreview>();
const resizePreviewEnds = new WeakMap<TldrawEditor, () => void>();

/** 当前是否有改宽子树预览：预览期间后代位置变化不应落库 */
export function isResizePreviewActive(editor: TldrawEditor): boolean {
  return resizePreviews.has(editor);
}

/** 预览期间只允许被拖拽节点自身进入待保存队列，避免把预览位移当成后代编辑 */
export function getResizePreviewShapeId(editor: TldrawEditor): string | null {
  const preview = resizePreviews.get(editor);
  return preview ? String(preview.shapeId).replace(/^shape:/, "") : null;
}

/** 注册改宽预览结束回调：结束后重建回写基线，避免预览坐标被当成用户编辑 */
export function setResizePreviewEnd(editor: TldrawEditor, callback: () => void): void {
  resizePreviewEnds.set(editor, callback);
}

export function clearResizePreviewEnd(editor: TldrawEditor): void {
  resizePreviewEnds.delete(editor);
}

function finishResizePreview(editor: TldrawEditor): void {
  const preview = resizePreviews.get(editor);
  if (!preview) {
    return;
  }
  resizePreviews.delete(editor);
  // 没有实际移动任何后代时不需要重建回写基线
  if (preview.descendants.size > 0) {
    resizePreviewEnds.get(editor)?.();
  }
}

/** 逻辑图父子关系表：父节点 id -> 子节点 id 列表（由连线 start/end 绑定得出） */
function mindmapChildrenMap(editor: TldrawEditor): Map<string, string[]> {
  const childrenOf = new Map<string, string[]>();
  for (const shape of editor.getCurrentPageShapes()) {
    if (shape.type !== "mindmap-edge") {
      continue;
    }
    const bindings = editor.getBindingsFromShape<MindmapEdgeBinding>(shape.id, "mindmap-edge");
    const start = bindings.find((binding) => binding.props.terminal === "start");
    const end = bindings.find((binding) => binding.props.terminal === "end");
    if (!start || !end) {
      continue;
    }
    const key = String(start.toId);
    const children = childrenOf.get(key) ?? [];
    children.push(String(end.toId));
    childrenOf.set(key, children);
  }
  return childrenOf;
}

/**
 * 收集节点在逻辑图里的所有后代：沿着 mindmap-edge 的 start（父）→ end（子）向下遍历。
 * 只走连线关系，不依赖 level，用户手动新建的节点同样适用。
 */
function collectDescendantIds(editor: TldrawEditor, rootId: TLShapeId): TLShapeId[] {
  const childrenOf = mindmapChildrenMap(editor);
  const result: TLShapeId[] = [];
  const visited = new Set<string>([String(rootId)]);
  const queue = [String(rootId)];
  while (queue.length > 0) {
    const current = queue.shift() as string;
    for (const child of childrenOf.get(current) ?? []) {
      if (!visited.has(child)) {
        visited.add(child);
        result.push(child as TLShapeId);
        queue.push(child);
      }
    }
  }
  return result;
}

/**
 * 收集拖拽侧的后代子树：
 * 逻辑图左右展开，向右拉宽只需推动右侧子树，向左拉宽推动左侧子树；
 * 根节点两侧都有子树，非根节点只有远离父节点的一侧有子树。
 */
function collectDirectionalDescendantPositions(
  editor: TldrawEditor,
  rootId: TLShapeId,
  dir: 1 | -1
): Map<TLShapeId, { x: number; y: number }> {
  const positions = new Map<TLShapeId, { x: number; y: number }>();
  const rootBounds = editor.getShapePageBounds(rootId);
  if (!rootBounds) {
    return positions;
  }
  const childrenOf = mindmapChildrenMap(editor);
  const visited = new Set<string>([String(rootId)]);
  const stack: string[] = [];
  for (const child of childrenOf.get(String(rootId)) ?? []) {
    const childBounds = editor.getShapePageBounds(child as TLShapeId);
    if (!childBounds) {
      continue;
    }
    const onSide = dir > 0 ? childBounds.center.x >= rootBounds.center.x : childBounds.center.x <= rootBounds.center.x;
    if (onSide && !visited.has(child)) {
      visited.add(child);
      stack.push(child);
    }
  }
  while (stack.length > 0) {
    const id = stack.pop() as string;
    const shape = editor.getShape(id as TLShapeId);
    if (shape && shape.type === "mindmap-node") {
      positions.set(shape.id, { x: shape.x, y: shape.y });
    }
    for (const child of childrenOf.get(id) ?? []) {
      if (!visited.has(child)) {
        visited.add(child);
        stack.push(child);
      }
    }
  }
  return positions;
}

/** 只收集拖拽方向上的直接子节点位置，用于超大树拖动时降低预览成本 */
function collectDirectionalChildPositions(
  editor: TldrawEditor,
  rootId: TLShapeId,
  dir: 1 | -1
): Map<TLShapeId, { x: number; y: number }> {
  const positions = new Map<TLShapeId, { x: number; y: number }>();
  const rootBounds = editor.getShapePageBounds(rootId);
  if (!rootBounds) {
    return positions;
  }
  const childrenOf = mindmapChildrenMap(editor);
  for (const child of childrenOf.get(String(rootId)) ?? []) {
    const childId = child as TLShapeId;
    const childBounds = editor.getShapePageBounds(childId);
    if (!childBounds) {
      continue;
    }
    const onSide = dir > 0 ? childBounds.center.x >= rootBounds.center.x : childBounds.center.x <= rootBounds.center.x;
    if (!onSide) {
      continue;
    }
    const shape = editor.getShape(childId);
    if (shape && shape.type === "mindmap-node") {
      positions.set(shape.id, { x: shape.x, y: shape.y });
    }
  }
  return positions;
}

/**
 * 拖拽开始时记录子树位置；多选时为 null（不整棵跟随，也不参与排序）。
 * 叶子节点也要记录：逻辑图里它的拖动等价于排序，松手时可能需要还原。
 */
function beginSubtreeDrag(editor: TldrawEditor, shape: MindmapNodeShape): SubtreeDrag | null {
  if (editor.getSelectedShapeIds().length !== 1) {
    return null;
  }
  const selected = new Set(editor.getSelectedShapeIds().map(String));
  const positions = new Map<TLShapeId, { x: number; y: number }>();
  for (const id of collectDescendantIds(editor, shape.id)) {
    if (selected.has(String(id))) {
      continue;
    }
    const descendant = editor.getShape(id);
    if (descendant) {
      positions.set(id, { x: descendant.x, y: descendant.y });
    }
  }
  return { positions, plan: null };
}

/** 按拖拽总位移移动后代节点，连线由绑定的重算负责跟随 */
function moveSubtree(editor: TldrawEditor, initial: MindmapNodeShape, current: MindmapNodeShape) {
  const drag = subtreeDrags.get(editor);
  if (!drag) {
    return;
  }
  const dx = current.x - initial.x;
  const dy = current.y - initial.y;
  // 预览位置不进历史栈：一次拖拽会产生几十帧，逐帧记录会让撤销栈充满中间状态
  editor.run(() => {
    editor.updateShapes(
      [...drag.positions].map(([id, position]) => ({
        id,
        type: "mindmap-node" as const,
        x: position.x + dx,
        y: position.y + dy
      }))
    );
  }, { history: "ignore" });
}

/** 取消拖拽时把后代放回原位 */
function resetSubtree(editor: TldrawEditor) {
  const drag = subtreeDrags.get(editor);
  if (!drag) {
    return;
  }
  editor.run(() => {
    editor.updateShapes(
      [...drag.positions].map(([id, position]) => ({
        id,
        type: "mindmap-node" as const,
        x: position.x,
        y: position.y
      }))
    );
  }, { history: "ignore" });
}

/** 测量 fork 节点文字在指定宽度下的排版尺寸 */
function measureForkText(
  editor: TldrawEditor,
  shape: MindmapNodeShape,
  width: number,
  maxWidth = Math.max(1, width - FORK_PADDING * 2)
) {
  const html = renderHtmlFromRichTextForMeasurement(editor, shape.props.richText);
  return editor.textMeasure.measureHtml(html, {
    ...TEXT_PROPS,
    fontFamily: FONT_FAMILIES.draw,
    fontSize: FORK_FONT_SIZE,
    maxWidth,
    padding: "0px"
  });
}

/**
 * 计算合法宽高：
 * - 宽度下限固定为 FORK_MIN_WIDTH，用户拖窄后文字按新宽度自动折行；
 * - 宽度上限为单行文字宽 + 每边 16px 留白（不设固定 360 上限，文字越长上限越大），拖宽也贴近文字；
 * - 高度按当前宽度下的折行高度夹紧，行数变多自动变高，行数变少自动收回。
 */
function forkNodeConstraints(editor: TldrawEditor, shape: MindmapNodeShape, width: number) {
  const unwrapped = measureForkText(editor, shape, width, 100_000);
  const minWidth = FORK_MIN_WIDTH;
  const maxWidth = Math.max(minWidth, unwrapped.w + FORK_MAX_PADDING * 2);
  const targetWidth = Math.min(maxWidth, Math.max(minWidth, width));
  const measured = measureForkText(editor, shape, targetWidth);
  const minHeight = Math.max(FORK_MIN_HEIGHT, Math.ceil(measured.h) + FORK_PADDING * 2);
  const maxHeight = minHeight + (FORK_MAX_PADDING - FORK_PADDING) * 2;
  return { minWidth, maxWidth, minHeight, maxHeight };
}

/** fork 节点：只渲染文字，双击原地编辑 */
export class MindmapNodeShapeUtil extends BaseBoxShapeUtil<MindmapNodeShape> {
  static type = "mindmap-node" as const;

  static props = {
    w: T.number,
    h: T.number,
    richText: richTextValidator
  };

  getDefaultProps(): MindmapNodeShape["props"] {
    return { w: 100, h: 46, richText: { type: "doc", content: [] } };
  }

  getGeometry(shape: MindmapNodeShape): Geometry2d {
    return new Rectangle2d({ width: shape.props.w, height: shape.props.h, isFilled: true });
  }

  /** 双击进入文字编辑（RichTextLabel 内部走 useEditableRichText） */
  canEdit(): boolean {
    return true;
  }

  /** 允许调整节点盒子，但由文字排版约束最小尺寸和最大留白 */
  canResize(): boolean {
    return true;
  }

  /**
   * 左右改宽时同步平移后代子树，让父子间距在拖动过程中保持稳定：
   * 宽度的变化量就是后代的水平位移量，松手后后端重排结果与预览基本一致。
   * 后代规模超过阈值时退化为只移动直接子节点，避免大树逐帧更新整棵子树。
   */
  private syncResizePreview(shape: MindmapNodeShape, info: TLResizeInfo<MindmapNodeShape>, width: number): void {
    if (info.handle !== "left" && info.handle !== "right") {
      return;
    }
    if (this.editor.getSelectedShapeIds().length !== 1) {
      return;
    }
    let preview = resizePreviews.get(this.editor);
    if (preview && preview.shapeId !== shape.id) {
      finishResizePreview(this.editor);
      preview = undefined;
    }
    if (!preview) {
      const handle = info.handle;
      const dir = handle === "right" ? 1 : -1;
      let descendants = collectDirectionalDescendantPositions(this.editor, shape.id, dir);
      if (descendants.size > RESIZE_PREVIEW_MAX_NODES) {
        // 后代规模过大时不再逐帧移动整棵子树，只跟随直接子节点，松手后由后端重排收敛
        descendants = collectDirectionalChildPositions(this.editor, shape.id, dir);
      }
      if (descendants.size > RESIZE_PREVIEW_MAX_NODES) {
        // 直接子节点也过多时放弃子树预览，仅缩放当前节点边框
        descendants = new Map();
      }
      // 即使没有可预览的后代也要记录状态，避免后续每帧重复遍历查找子树
      preview = { shapeId: shape.id, handle, descendants, appliedDx: 0 };
      resizePreviews.set(this.editor, preview);
    }
    if (preview.descendants.size === 0) {
      return;
    }
    const targetDx = (width - shape.props.w) * (preview.handle === "right" ? 1 : -1);
    if (Math.abs(targetDx - preview.appliedDx) < 0.01) {
      return;
    }
    preview.appliedDx = targetDx;
    // 预览位置不进历史栈，松手后由 onResizeEnd 重建回写基线
    this.editor.run(() => {
      this.editor.updateShapes(
        [...preview.descendants].map(([id, position]) => ({
          id,
          type: "mindmap-node" as const,
          x: position.x + targetDx,
          y: position.y
        }))
      );
    }, { history: "ignore" });
  }

  onResizeStart(): void {
    // 正常流程不会有残留预览；若有说明上一次拖拽被异常打断，直接清理
    if (isResizePreviewActive(this.editor)) {
      finishResizePreview(this.editor);
    }
  }

  onResize(shape: MindmapNodeShape, info: TLResizeInfo<MindmapNodeShape>): TLShapePartial<MindmapNodeShape> {
    if (info.handle === "left" || info.handle === "right") {
      markManualWidthShape(this.editor, shape.id);
    }
    const desiredW = shape.props.w * info.scaleX;
    const desiredH = shape.props.h * info.scaleY;
    const baseConstraints = forkNodeConstraints(this.editor, shape, shape.props.w);
    const targetWidth = Math.min(baseConstraints.maxWidth, Math.max(baseConstraints.minWidth, desiredW));
    // 约束按目标宽度计算：拉宽到单行时高度上限立刻按单行高度生效
    const constraints = forkNodeConstraints(this.editor, shape, targetWidth);
    const resized = resizeBox(shape, info, constraints);
    // resizeBox 只在小于最小尺寸时回推起点，超过最大尺寸时只截断宽高：
    // 从左边/上边继续拖过上限，节点会跟着指针平移、另一侧边框被拖走，连线被拉长。
    // 这里按被拖的边把对侧边框锚回原位，偏移方向与 resizeBox 一致按节点旋转换算。
    const draggingLeft = info.handle === "left" || info.handle === "top_left" || info.handle === "bottom_left";
    const draggingTop = info.handle === "top" || info.handle === "top_left" || info.handle === "top_right";
    const draggingSide = info.handle === "left" || info.handle === "right";
    const overflowX = draggingLeft && desiredW > constraints.maxWidth ? desiredW - constraints.maxWidth : 0;
    const overflowY = draggingTop && desiredH > constraints.maxHeight ? desiredH - constraints.maxHeight : 0;
    // 拉宽后文字回到单行、高度从多行高度截断到单行上限时，resizeBox 不会回推 y；
    // 左右缩放保持垂直中心，否则节点中心上移会让父子连线变斜、长度跟着乱变
    const heightClampAdjust = draggingSide && desiredH > resized.props.h
      ? (desiredH - resized.props.h) / 2
      : 0;
    const props = { ...shape.props, w: resized.props.w, h: resized.props.h };
    // 先同步子树预览：拖宽/拖窄时后代跟着移动，父子间距始终为固定值，连线不会被压成零长度
    this.syncResizePreview(shape, info, props.w);
    if (overflowX === 0 && overflowY === 0 && heightClampAdjust === 0) {
      return { ...resized, props };
    }
    const offset = new Vec(overflowX, overflowY + heightClampAdjust).rot(shape.rotation);
    return {
      ...resized,
      x: resized.x + offset.x,
      y: resized.y + offset.y,
      props
    };
  }

  onResizeEnd(initial: MindmapNodeShape): void {
    const preview = resizePreviews.get(this.editor);
    if (preview && preview.shapeId === initial.id) {
      // 预览位移不落库：清理预览并通知编辑器把当前位置写回基线
      finishResizePreview(this.editor);
    }
  }

  onResizeCancel(initial: MindmapNodeShape): void {
    const preview = resizePreviews.get(this.editor);
    if (!preview || preview.shapeId !== initial.id) {
      return;
    }
    if (Math.abs(preview.appliedDx) > 0.01) {
      this.editor.run(() => {
        this.editor.updateShapes(
          [...preview.descendants].map(([id, position]) => ({
            id,
            type: "mindmap-node" as const,
            x: position.x,
            y: position.y
          }))
        );
      }, { history: "ignore" });
    }
    finishResizePreview(this.editor);
  }

  /**
   * 逻辑图固定格式：节点不能自由移动。
   * 拖动时整棵子树跟随预览，同时按指针位置计算同级排序并显示插入线；
   * 松手提交排序，位置没有变化则还原到原位。
   */
  onTranslateStart(shape: MindmapNodeShape): void {
    const drag = beginSubtreeDrag(this.editor, shape);
    if (drag) {
      subtreeDrags.set(this.editor, drag);
    } else {
      subtreeDrags.delete(this.editor);
    }
  }

  onTranslate(initial: MindmapNodeShape, current: MindmapNodeShape): void {
    moveSubtree(this.editor, initial, current);
    const drag = subtreeDrags.get(this.editor);
    if (!drag) {
      return;
    }
    drag.plan = computeReorder(this.editor, current);
    showReorderIndicator(this.editor, drag.plan);
  }

  onTranslateEnd(initial: MindmapNodeShape): TLShapePartial<MindmapNodeShape> | void {
    hideReorderIndicator();
    const drag = subtreeDrags.get(this.editor);
    if (!drag) {
      return;
    }
    if (drag.plan?.changed) {
      // 提交排序后画布停在预览位置，等后端重排返回再整体归位；
      // 先把预览位置写回基线，防止这期间的其它编辑把预览坐标当成用户修改发给后端
      finishSubtreeDrag(this.editor);
      commitReorder(this.editor, drag.plan);
      return;
    }
    // 顺序没变：子树与自身都回到原位，节点位置始终由后端布局决定
    resetSubtree(this.editor);
    finishSubtreeDrag(this.editor);
    return { id: initial.id, type: "mindmap-node", x: initial.x, y: initial.y };
  }

  onTranslateCancel(): void {
    hideReorderIndicator();
    resetSubtree(this.editor);
    finishSubtreeDrag(this.editor);
  }

  getText(shape: MindmapNodeShape): string {
    return renderPlaintextFromRichText(this.editor, shape.props.richText);
  }

  /**
   * 文本或尺寸变化时，把节点宽高夹紧在合法范围内。
   * 前端先做即时约束，后端 updateFields 仍会最终校验。
   */
  onBeforeUpdate(prev: MindmapNodeShape, next: MindmapNodeShape): MindmapNodeShape | void {
    // 逻辑图只支持水平左右展开，节点旋转后连线端点与布局都会失配，且 rotation 不落库
    if (next.rotation !== 0) {
      return { ...next, rotation: 0 };
    }
    const textChanged = prev.props.richText !== next.props.richText;
    // 编辑态打字：宽度随文字贴合逐渐增长到 300 封顶（手动拖过宽度的保持用户宽度），高度按折行调整；
    // 生长时锚定靠近父节点的一侧边缘，远离父的一侧外扩，配合 onAfterUpdate 平移子树保证父子间距不变、连线不乱
    if (textChanged && this.editor.getEditingShapeId() === next.id) {
      let width: number;
      if (hasManualWidthShape(this.editor, next.id)) {
        width = Math.max(FORK_MIN_WIDTH, next.props.w);
      } else {
        const naturalWidth = measureForkText(this.editor, next, next.props.w, 100_000).w + FORK_MAX_PADDING * 2;
        width = Math.min(FORK_AUTO_MAX_WIDTH, Math.max(FORK_MIN_WIDTH, naturalWidth));
      }
      const height = forkHeightForWidth(this.editor, next, width);
      if (Math.abs(width - next.props.w) <= 0.01 && Math.abs(height - next.props.h) <= 0.01) {
        return;
      }
      const dir = growthDirection(this.editor, next.id);
      const dw = width - prev.props.w;
      const xShift = dir < 0 ? -dw : 0;
      const centerAdjust = new Vec(0, (next.props.h - height) / 2).rot(next.rotation);
      return {
        ...next,
        x: next.x + xShift + centerAdjust.x,
        y: next.y + centerAdjust.y,
        props: { ...next.props, w: width, h: height }
      };
    }

    // 非打字（拖边框或非编辑态同步）：沿用原有贴合文字约束夹紧
    const constraints = forkNodeConstraints(this.editor, next, next.props.w);
    const width = Math.min(constraints.maxWidth, Math.max(constraints.minWidth, next.props.w));
    const height = Math.min(constraints.maxHeight, Math.max(constraints.minHeight, next.props.h));
    if (Math.abs(width - next.props.w) > 0.01 || Math.abs(height - next.props.h) > 0.01) {
      // 高度被夹紧时保持垂直中心：否则顶部固定、中心上移，父子连线会变斜、长度跟着变化
      const centerAdjust = new Vec(0, (next.props.h - height) / 2).rot(next.rotation);
      return {
        ...next,
        x: next.x + centerAdjust.x,
        y: next.y + centerAdjust.y,
        props: { ...next.props, w: width, h: height }
      };
    }
  }

  onAfterUpdate(prev: MindmapNodeShape, next: MindmapNodeShape): void {
    if (Math.abs(next.props.w - prev.props.w) < 0.01) {
      return;
    }
    // 仅处理打字过程中宽度贴合变化带来的子树预览平移；手动拖边框已由 syncResizePreview 处理
    if (this.editor.getEditingShapeId() !== next.id) {
      return;
    }
    const dir = growthDirection(this.editor, next.id);
    const dx = dir * (next.props.w - prev.props.w);
    syncTypingWidthDescendants(this.editor, next.id, dx);
  }

  component(shape: MindmapNodeShape) {
    return (
      <HTMLContainer
        style={{ width: shape.props.w, height: shape.props.h, overflow: "hidden" }}
      >
        <MindmapNodeLabel editor={this.editor} shape={shape} />
      </HTMLContainer>
    );
  }

  indicator(shape: MindmapNodeShape) {
    return <rect width={shape.props.w} height={shape.props.h} />;
  }

  toSvg(shape: MindmapNodeShape) {
    return (
      <RichTextSVG
        bounds={new Box(0, 0, shape.props.w, shape.props.h)}
        richText={shape.props.richText}
        fontSize={FORK_FONT_SIZE}
        font="draw"
        align="start"
        verticalAlign="middle"
        wrap
        labelColor="#000000"
        padding={FORK_PADDING}
        showTextOutline={false}
      />
    );
  }
}

/** 生成连线的 SVG path 数据 */
function edgePathData(props: MindmapEdgeShape["props"]): string {
  return `M ${props.startX} ${props.startY} C ${props.cp1X} ${props.cp1Y} ${props.cp2X} ${props.cp2Y} ${props.endX} ${props.endY}`;
}

/** 贝塞尔连线：无箭头、固定灰色 1px，曲线跟随绑定节点实时重算 */
export class MindmapEdgeShapeUtil extends ShapeUtil<MindmapEdgeShape> {
  static type = "mindmap-edge" as const;

  static props = {
    startX: T.number,
    startY: T.number,
    cp1X: T.number,
    cp1Y: T.number,
    cp2X: T.number,
    cp2Y: T.number,
    endX: T.number,
    endY: T.number
  };

  getDefaultProps(): MindmapEdgeShape["props"] {
    return { startX: 0, startY: 0, cp1X: 12, cp1Y: 0, cp2X: 148, cp2Y: 0, endX: 160, endY: 0 };
  }

  /** 连线几何必须用真实三次贝塞尔，不要用包围盒近似 */
  getGeometry(shape: MindmapEdgeShape): Geometry2d {
    const { startX, startY, cp1X, cp1Y, cp2X, cp2Y, endX, endY } = shape.props;
    return new PathBuilder()
      .moveTo(startX, startY)
      .cubicBezierTo(endX, endY, cp1X, cp1Y, cp2X, cp2Y)
      .toGeometry();
  }

  canBind(): boolean {
    return true;
  }

  canResize(): boolean {
    return false;
  }

  hideResizeHandles(): boolean {
    return true;
  }

  component(shape: MindmapEdgeShape) {
    return (
      <SVGContainer style={{ minWidth: 50, minHeight: 50 }}>
        {isCollapsedLogicEdge(shape.props) ? null : (
          <path
            d={edgePathData(shape.props)}
            fill="none"
            stroke={EDGE_COLOR}
            strokeWidth={1}
            strokeLinecap="round"
          />
        )}
      </SVGContainer>
    );
  }

  indicator(shape: MindmapEdgeShape) {
    if (isCollapsedLogicEdge(shape.props)) {
      return <g />;
    }
    return <path d={edgePathData(shape.props)} />;
  }

  toSvg(shape: MindmapEdgeShape) {
    if (isCollapsedLogicEdge(shape.props)) {
      return <g />;
    }
    return (
      <path
        d={edgePathData(shape.props)}
        fill="none"
        stroke={EDGE_COLOR}
        strokeWidth={1}
        strokeLinecap="round"
      />
    );
  }
}

/** 连线绑定：节点变化时重算曲线 */
export class MindmapEdgeBindingUtil extends BindingUtil<MindmapEdgeBinding> {
  static type = "mindmap-edge" as const;

  static props = {
    terminal: T.literalEnum("start", "end")
  };

  getDefaultProps(): MindmapEdgeBinding["props"] {
    return { terminal: "start" };
  }

  onAfterChangeToShape({ binding }: { binding: MindmapEdgeBinding }) {
    updateMindmapEdgeGeometry(this.editor, binding.fromId);
  }
}

/** 取连线两端的绑定；缺少任一端返回 null */
function edgeBindings(editor: TldrawEditor, edgeShapeId: TLShapeId) {
  const bindings = editor.getBindingsFromShape<MindmapEdgeBinding>(edgeShapeId, "mindmap-edge");
  const start = bindings.find((item) => item.props.terminal === "start");
  const end = bindings.find((item) => item.props.terminal === "end");
  if (!start || !end) {
    return null;
  }
  return { start, end };
}

/**
 * 按父子节点的包围盒重算贝塞尔曲线：
 * 起止点取朝向对方一侧的边中点，控制点沿水平方向偏移，与 Freeplane BezierEdgeView 一致。
 * 几何没有变化时不写回，避免 store 更新循环。
 */
export function updateMindmapEdgeGeometry(editor: TldrawEditor, edgeShapeId: TLShapeId): boolean {
  const edgeShape = editor.getShape<MindmapEdgeShape>(edgeShapeId);
  if (!edgeShape || edgeShape.type !== "mindmap-edge") {
    return false;
  }
  const bindings = edgeBindings(editor, edgeShapeId);
  if (!bindings) {
    return false;
  }
  const parentBounds = editor.getShapePageBounds(bindings.start.toId);
  const childBounds = editor.getShapePageBounds(bindings.end.toId);
  if (!parentBounds || !childBounds) {
    return false;
  }
  const { x: minX, y: minY, props } = computeLogicEdgeGeometry(parentBounds, childBounds);
  const current = edgeShape.props;
  const sameProps = (Object.keys(props) as (keyof typeof props)[]).every(
    (key) => Math.abs(current[key] - props[key]) < 0.01
  );
  if (sameProps && Math.abs(edgeShape.x - minX) < 0.01 && Math.abs(edgeShape.y - minY) < 0.01) {
    return false;
  }
  // 结构连线是锁定元素：updateShape 默认跳过锁定图形，几何写回必须显式忽略锁
  editor.run(() => {
    editor.updateShape<MindmapEdgeShape>({
      id: edgeShapeId,
      type: "mindmap-edge",
      x: minX,
      y: minY,
      props
    });
  }, { ignoreShapeLock: true });
  return true;
}

/** 为连线建立父子两端的绑定 */
export function createMindmapEdgeBindings(
  editor: TldrawEditor,
  edgeShapeId: TLShapeId,
  parentShapeId: TLShapeId,
  childShapeId: TLShapeId
) {
  editor.createBindings<MindmapEdgeBinding>([
    {
      id: createBindingId(),
      type: "mindmap-edge",
      fromId: edgeShapeId,
      toId: parentShapeId,
      props: { terminal: "start" }
    },
    {
      id: createBindingId(),
      type: "mindmap-edge",
      fromId: edgeShapeId,
      toId: childShapeId,
      props: { terminal: "end" }
    }
  ]);
}

/** 编辑器与分享页共用的 shape/binding 集合 */
export const whiteboardShapeUtils = [
  ...defaultShapeUtils,
  MindmapNodeShapeUtil,
  MindmapEdgeShapeUtil
];
export const whiteboardBindingUtils = [...defaultBindingUtils, MindmapEdgeBindingUtil];
