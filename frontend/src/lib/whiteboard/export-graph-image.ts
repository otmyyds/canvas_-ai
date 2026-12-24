import { TEXT_PROPS } from "tldraw";
import type { BoardEdge, BoardLayoutStyle, BoardShape } from "@/lib/types";
import { computeLogicEdgeGeometry } from "./logic-edge-geometry";
import { collectForkNodeIds, hiddenShapeIds } from "./shape-render";

/** fork 节点的字体参数，与 mindmap-shapes.tsx / 后端 NodeSizeEstimator 保持一致 */
const FORK_FONT_SIZE = 22;
const FORK_LINE_HEIGHT = FORK_FONT_SIZE * TEXT_PROPS.lineHeight;
const FORK_PADDING = 8;
const FORK_EDGE_COLOR = "#808080";

/** 导出 PNG 总像素上限（默认 8000 万像素，RGBA 位图约 320MB）：既保证 22px 字号在高清位图上足够清晰，又不会爆内存 */
export const MAX_BITMAP_PIXELS = 80_000_000;
/** 导出 PNG 单条最长边像素上限（防止超细长条画布单边像素过高） */
export const MAX_BITMAP_EDGE_PX = 16_000;
/** 导出内容外侧留白（画布坐标单位） */
const EXPORT_PADDING = 48;

const FONT_FAMILY_CSS = '"Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC", sans-serif';
/** SVG font-family 属性里不能再出现未转义的英文双引号，否则 XML 非法导致光栅化失败 */
const FONT_FAMILY_ATTR = "Microsoft YaHei, PingFang SC, Noto Sans CJK SC, sans-serif";

type Palette = { stroke: string; solid: string; semi: string };

const COLOR_PALETTE: Record<string, Palette> = {
  black: { stroke: "#1d1d1d", solid: "#1d1d1d", semi: "#ececec" },
  blue: { stroke: "#2f80ed", solid: "#2f80ed", semi: "#e3f0ff" },
  "light-blue": { stroke: "#56a8f5", solid: "#7cc4fa", semi: "#ebf6ff" },
  green: { stroke: "#1f9d68", solid: "#1f9d68", semi: "#e3f8ee" },
  "light-green": { stroke: "#6fcf97", solid: "#6fcf97", semi: "#effcf4" },
  red: { stroke: "#e5484d", solid: "#e5484d", semi: "#fdecec" },
  "light-red": { stroke: "#ff8789", solid: "#ff8789", semi: "#fff0f0" },
  orange: { stroke: "#f76b15", solid: "#f76b15", semi: "#fff1e7" },
  violet: { stroke: "#8e4ec6", solid: "#8e4ec6", semi: "#f3ebfc" },
  "light-violet": { stroke: "#c58ef7", solid: "#c58ef7", semi: "#f8f1ff" },
  yellow: { stroke: "#d9b400", solid: "#f5d90a", semi: "#fffbe6" },
  grey: { stroke: "#8d8d8d", solid: "#8d8d8d", semi: "#f2f2f2" },
  white: { stroke: "#b5b5b5", solid: "#ffffff", semi: "#fafafa" }
};

const DARK_SOLID_COLORS = new Set(["black", "blue", "green", "violet", "red", "orange"]);

export type BuildGraphSvgOptions = {
  shapes: BoardShape[];
  edges: BoardEdge[];
  layoutStyle: BoardLayoutStyle;
  scope: "all" | "selection";
  /** scope 为 selection 时选中的结构化节点 id（后端 raw id）集合 */
  selectedNodeIds?: Set<string>;
  /** true 输出白底，false 输出透明底 */
  background: boolean;
  /** 覆盖最长边像素上限（默认 16000） */
  maxBitmapEdge?: number;
  /** 覆盖总像素上限（默认 8000 万） */
  maxBitmapPixels?: number;
};

export type GraphSvgBuildResult = {
  svg: string;
  /** SVG viewBox 逻辑尺寸 */
  width: number;
  height: number;
  /** PNG 光栅化像素尺寸 */
  bitmapWidth: number;
  bitmapHeight: number;
  pixelRatio: number;
  nodeCount: number;
  edgeCount: number;
};

type Rect = { minX: number; minY: number; maxX: number; maxY: number; center: { x: number; y: number } };

function round2(value: number): number {
  return Math.round(value * 100) / 100;
}

function escapeXml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
}

function toRect(node: BoardShape): Rect {
  return {
    minX: node.x,
    minY: node.y,
    maxX: node.x + node.width,
    maxY: node.y + node.height,
    center: { x: node.x + node.width / 2, y: node.y + node.height / 2 }
  };
}

let measureCtx: CanvasRenderingContext2D | null | undefined;

function getMeasureCtx(): CanvasRenderingContext2D | null {
  if (measureCtx !== undefined) return measureCtx;
  if (typeof document === "undefined") {
    measureCtx = null;
    return null;
  }
  const canvas = document.createElement("canvas");
  measureCtx = canvas.getContext("2d");
  if (measureCtx) {
    measureCtx.font = `${FORK_FONT_SIZE}px ${FONT_FAMILY_CSS}`;
  }
  return measureCtx;
}

/** 按字符宽度贪心折行（尊重 \n 强制换行），与节点固定宽度内折行行为一致 */
export function wrapExportText(
  title: string,
  maxWidth: number,
  charWidth: (ch: string) => number
): string[] {
  const paragraphs = (title || "").split(/\r?\n/);
  const result: string[] = [];
  for (const paragraph of paragraphs) {
    if (!paragraph) {
      result.push("");
      continue;
    }
    let line = "";
    let width = 0;
    for (const ch of Array.from(paragraph)) {
      const cw = charWidth(ch);
      if (line.length > 0 && width + cw > maxWidth) {
        result.push(line);
        line = ch;
        width = cw;
      } else {
        line += ch;
        width += cw;
      }
    }
    if (line.length > 0) result.push(line);
  }
  return result.length > 0 ? result : [""];
}

function resolvePalette(colorName: string): Palette {
  return COLOR_PALETTE[colorName] ?? COLOR_PALETTE.blue;
}

/** 计算线段与矩形边界的交点，避免箭头画进节点内部 */
function boundaryPoint(from: Rect, toward: Rect): { x: number; y: number } {
  const dx = toward.center.x - from.center.x;
  const dy = toward.center.y - from.center.y;
  if (Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6) {
    return { x: from.center.x, y: from.center.y };
  }
  const halfW = Math.max(1, from.maxX - from.minX) / 2;
  const halfH = Math.max(1, from.maxY - from.minY) / 2;
  const scaleX = Math.abs(dx) > 1e-6 ? halfW / Math.abs(dx) : Number.POSITIVE_INFINITY;
  const scaleY = Math.abs(dy) > 1e-6 ? halfH / Math.abs(dy) : Number.POSITIVE_INFINITY;
  const t = Math.min(scaleX, scaleY);
  return { x: from.center.x + dx * t, y: from.center.y + dy * t };
}

function arrowColorHex(color?: string): string {
  if (!color || !color.trim()) return "#1f9d68";
  const trimmed = color.trim().toLowerCase();
  if (trimmed.startsWith("#")) return trimmed;
  return resolvePalette(trimmed).stroke;
}

/** 纯数据直接生成结构化导图 SVG，不依赖 tldraw store 或 foreignObject */
export function buildGraphSvg(options: BuildGraphSvgOptions): GraphSvgBuildResult | null {
  const { shapes, edges, layoutStyle, scope, selectedNodeIds, background } = options;
  const maxBitmapEdge = options.maxBitmapEdge ?? MAX_BITMAP_EDGE_PX;
  const maxBitmapPixels = options.maxBitmapPixels ?? MAX_BITMAP_PIXELS;

  const hidden = hiddenShapeIds(shapes, edges);
  const selected = scope === "selection" ? (selectedNodeIds ?? new Set<string>()) : null;
  const forkIds = collectForkNodeIds(shapes, edges, layoutStyle);

  const exportNodes: BoardShape[] = [];
  const nodeById = new Map<string, BoardShape>();
  for (const node of shapes) {
    if (hidden.has(node.id)) continue;
    if (selected && !selected.has(node.id)) continue;
    exportNodes.push(node);
    nodeById.set(node.id, node);
  }
  if (exportNodes.length === 0) return null;

  const exportEdges: BoardEdge[] = [];
  for (const edge of edges) {
    if (nodeById.has(edge.fromShapeId) && nodeById.has(edge.toShapeId)) {
      exportEdges.push(edge);
    }
  }

  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const node of exportNodes) {
    minX = Math.min(minX, node.x);
    minY = Math.min(minY, node.y);
    maxX = Math.max(maxX, node.x + node.width);
    maxY = Math.max(maxY, node.y + node.height);
  }
  minX -= EXPORT_PADDING;
  minY -= EXPORT_PADDING;
  maxX += EXPORT_PADDING;
  maxY += EXPORT_PADDING;

  const width = Math.max(1, round2(maxX - minX));
  const height = Math.max(1, round2(maxY - minY));
  const longestEdge = Math.max(width, height);
  const ratioByEdge = maxBitmapEdge / longestEdge;
  const ratioByArea = Math.sqrt(maxBitmapPixels / (width * height));
  const pixelRatio = Math.max(0.005, Math.min(2, ratioByEdge, ratioByArea));
  const bitmapWidth = Math.max(1, Math.round(width * pixelRatio));
  const bitmapHeight = Math.max(1, Math.round(height * pixelRatio));

  // 线宽严格绑定画布比例、始终远小于字号（字高 22，线宽上限约 2.4，不到字号的 1/9）：
  // 只在位图倍率偏低时做轻微补偿，绝不按位图独立猛加粗导致线比字粗
  const logicStrokeWidth = Math.min(FORK_FONT_SIZE * 0.11, Math.max(1.1, 1.6 / pixelRatio));

  const parts: string[] = [];
  parts.push(
    `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="${round2(minX)} ${round2(minY)} ${width} ${height}" fill="none" font-family="${FONT_FAMILY_ATTR}">`
  );
  if (background) {
    parts.push(`<rect x="${round2(minX)}" y="${round2(minY)}" width="${width}" height="${height}" fill="#ffffff"/>`);
  }

  // 箭头 marker 按颜色去重（markerUnits=userSpaceOnUse，尺寸按固定画布比例，不随倍率暴涨）
  const markerScale = 1.1;
  const markerColors = new Set<string>();
  for (const edge of exportEdges) {
    if (forkIds.has(edge.fromShapeId) && forkIds.has(edge.toShapeId)) continue;
    markerColors.add(arrowColorHex(edge.color));
  }
  if (markerColors.size > 0) {
    parts.push("<defs>");
    for (const hex of markerColors) {
      const safeId = `dc-arrow-${hex.replace(/[^a-zA-Z0-9]/g, "")}`;
      parts.push(
        `<marker id="${safeId}" markerUnits="userSpaceOnUse" markerWidth="${round2(10 * markerScale)}" markerHeight="${round2(10 * markerScale)}" refX="${round2(9 * markerScale)}" refY="${round2(5 * markerScale)}" orient="auto"><path d="M0,0 L10,5 L0,10 z" fill="${hex}"/></marker>`
      );
    }
    parts.push("</defs>");
  }

  // 先画连线（置于节点下层），避免连线穿过节点文字
  let drawnEdgeCount = 0;
  for (const edge of exportEdges) {
    const parent = nodeById.get(edge.fromShapeId)!;
    const child = nodeById.get(edge.toShapeId)!;
    const parentRect = toRect(parent);
    const childRect = toRect(child);

    if (forkIds.has(edge.fromShapeId) && forkIds.has(edge.toShapeId)) {
      const geo = computeLogicEdgeGeometry(parentRect, childRect);
      if (geo.collapsed) continue;
      const p = geo.props;
      const d = `M ${round2(p.startX + geo.x)} ${round2(p.startY + geo.y)} C ${round2(p.cp1X + geo.x)} ${round2(p.cp1Y + geo.y)} ${round2(p.cp2X + geo.x)} ${round2(p.cp2Y + geo.y)} ${round2(p.endX + geo.x)} ${round2(p.endY + geo.y)}`;
      parts.push(`<path d="${d}" stroke="${FORK_EDGE_COLOR}" stroke-width="${round2(logicStrokeWidth)}" stroke-linecap="round" stroke-linejoin="round"/>`);
      drawnEdgeCount++;
    } else {
      const start = boundaryPoint(parentRect, childRect);
      const end = boundaryPoint(childRect, parentRect);
      const hex = arrowColorHex(edge.color);
      const safeId = `dc-arrow-${hex.replace(/[^a-zA-Z0-9]/g, "")}`;
      const weightPx = Math.min(2.4, Math.max(1.2, (edge.weight ?? 2) * 0.8));
      const d = edge.style === "curve"
        ? (() => {
          const cx = (start.x + end.x) / 2 + (start.y - end.y) * 0.2;
          const cy = (start.y + end.y) / 2 + (end.x - start.x) * 0.2;
          return `M ${round2(start.x)} ${round2(start.y)} Q ${round2(cx)} ${round2(cy)} ${round2(end.x)} ${round2(end.y)}`;
        })()
        : `M ${round2(start.x)} ${round2(start.y)} L ${round2(end.x)} ${round2(end.y)}`;
      parts.push(`<path d="${d}" stroke="${hex}" stroke-width="${round2(weightPx)}" stroke-linecap="round" marker-end="url(#${safeId})"/>`);
      drawnEdgeCount++;
    }
  }

  // 再画节点：fork 节点为无边框左对齐文字；geo 节点为带框居中文字
  const ctx = getMeasureCtx();
  if (ctx) ctx.font = `${FORK_FONT_SIZE}px ${FONT_FAMILY_CSS}`;
  const charWidthCache = new Map<string, number>();
  const charWidth = (ch: string): number => {
    const cached = charWidthCache.get(ch);
    if (cached !== undefined) return cached;
    let w: number;
    if (ctx) {
      w = ctx.measureText(ch).width;
    } else {
      w = ch.charCodeAt(0) > 255 ? FORK_FONT_SIZE : FORK_FONT_SIZE * 0.56;
    }
    charWidthCache.set(ch, w);
    return w;
  };

  for (const node of exportNodes) {
    if (forkIds.has(node.id)) {
      const maxTextWidth = Math.max(16, node.width - FORK_PADDING * 2);
      const lines = wrapExportText(node.title, maxTextWidth, charWidth);
      const textHeight = lines.length * FORK_LINE_HEIGHT;
      const firstBaseline = node.y + (node.height - textHeight) / 2 + FORK_LINE_HEIGHT * 0.78;
      const x = round2(node.x + FORK_PADDING);
      const tspans: string[] = [];
      for (let i = 0; i < lines.length; i++) {
        if (!lines[i]) continue;
        const y = round2(firstBaseline + i * FORK_LINE_HEIGHT);
        tspans.push(`<tspan x="${x}" y="${y}">${escapeXml(lines[i])}</tspan>`);
      }
      parts.push(`<text x="${x}" y="${round2(firstBaseline)}" font-size="${FORK_FONT_SIZE}" fill="#111111">${tspans.join("")}</text>`);
    } else {
      const colorName = node.visual?.color ?? "blue";
      const fillKind = node.visual?.fill ?? (node.level === 0 ? "solid" : "semi");
      const palette = resolvePalette(colorName);
      const fill = fillKind === "none" ? "none" : fillKind === "solid" ? palette.solid : palette.semi;
      const stroke = fillKind === "none" ? palette.stroke : fillKind === "solid" ? palette.solid : palette.stroke;
      const textColor = fillKind === "solid" && DARK_SOLID_COLORS.has(colorName) ? "#ffffff" : "#111111";
      const dash = node.visual?.dash === "dashed" ? ` stroke-dasharray="8 6"` : "";
      const geo = node.visual?.geo ?? node.shape;
      const cx = node.x + node.width / 2;
      const cy = node.y + node.height / 2;

      if (geo === "ellipse" || geo === "oval") {
        parts.push(`<ellipse cx="${round2(cx)}" cy="${round2(cy)}" rx="${round2(node.width / 2)}" ry="${round2(node.height / 2)}" fill="${fill}" stroke="${stroke}" stroke-width="2"${dash}/>`);
      } else if (geo === "diamond" || geo === "rhombus" || geo === "rhombus-2") {
        const pts = `${round2(cx)},${round2(node.y)} ${round2(node.x + node.width)},${round2(cy)} ${round2(cx)},${round2(node.y + node.height)} ${round2(node.x)},${round2(cy)}`;
        parts.push(`<polygon points="${pts}" fill="${fill}" stroke="${stroke}" stroke-width="2" stroke-linejoin="round"${dash}/>`);
      } else {
        parts.push(`<rect x="${round2(node.x)}" y="${round2(node.y)}" width="${round2(node.width)}" height="${round2(node.height)}" rx="6" fill="${fill}" stroke="${stroke}" stroke-width="2"${dash}/>`);
      }

      const innerWidth = Math.max(16, node.width - FORK_PADDING * 2);
      const lines = wrapExportText(node.title, innerWidth, charWidth);
      const textHeight = lines.length * FORK_LINE_HEIGHT;
      const firstBaseline = node.y + (node.height - textHeight) / 2 + FORK_LINE_HEIGHT * 0.78;
      const tspans: string[] = [];
      for (let i = 0; i < lines.length; i++) {
        if (!lines[i]) continue;
        const y = round2(firstBaseline + i * FORK_LINE_HEIGHT);
        tspans.push(`<tspan x="${round2(cx)}" y="${y}">${escapeXml(lines[i])}</tspan>`);
      }
      parts.push(`<text x="${round2(cx)}" y="${round2(firstBaseline)}" font-size="${FORK_FONT_SIZE}" text-anchor="middle" fill="${textColor}">${tspans.join("")}</text>`);
    }
  }

  parts.push("</svg>");
  return {
    svg: parts.join(""),
    width,
    height,
    bitmapWidth,
    bitmapHeight,
    pixelRatio,
    nodeCount: exportNodes.length,
    edgeCount: drawnEdgeCount
  };
}

/** 把不含 foreignObject 的原生 SVG 字符串光栅化为 PNG Blob */
export async function svgStringToPngBlob(svg: string, bitmapWidth: number, bitmapHeight: number): Promise<Blob> {
  const svgBlob = new Blob([svg], { type: "image/svg+xml;charset=utf-8" });
  const url = URL.createObjectURL(svgBlob);
  try {
    const img = new Image();
    await new Promise<void>((resolve, reject) => {
      img.onload = () => resolve();
      img.onerror = () => reject(new Error("SVG 图片加载失败"));
      img.src = url;
    });
    const canvas = document.createElement("canvas");
    canvas.width = bitmapWidth;
    canvas.height = bitmapHeight;
    const ctx = canvas.getContext("2d");
    if (!ctx) throw new Error("无法创建导出画布");
    ctx.drawImage(img, 0, 0, bitmapWidth, bitmapHeight);
    const blob = await new Promise<Blob | null>((resolve) => canvas.toBlob(resolve, "image/png"));
    if (!blob) throw new Error("PNG 编码失败");
    return blob;
  } finally {
    URL.revokeObjectURL(url);
  }
}

export async function exportGraphImage(
  options: BuildGraphSvgOptions & { format: "png" | "svg" }
): Promise<{ blob: Blob; nodeCount: number; edgeCount: number } | null> {
  const built = buildGraphSvg(options);
  if (!built) return null;
  if (options.format === "svg") {
    return {
      blob: new Blob([built.svg], { type: "image/svg+xml;charset=utf-8" }),
      nodeCount: built.nodeCount,
      edgeCount: built.edgeCount
    };
  }
  const png = await svgStringToPngBlob(built.svg, built.bitmapWidth, built.bitmapHeight);
  return { blob: png, nodeCount: built.nodeCount, edgeCount: built.edgeCount };
}
