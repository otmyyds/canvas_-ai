"use client";

import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { useEditor, useValue } from "@tldraw/editor";
import type { Editor as TldrawEditor } from "@tldraw/editor";
import { Box } from "tldraw";
import { LocateFixed, Map as MapIcon, Maximize, Minus, Plus, X } from "lucide-react";
import type { BoardEdge, BoardShape } from "@/lib/types";
import { hiddenShapeIds } from "@/lib/whiteboard/shape-render";

const MAP_WIDTH = 200;
const MAP_HEIGHT = 132;
/** 缩放滑杆对数刻度范围：5% ~ 200%（与 tldraw 默认 zoomSteps 最小值对齐） */
const MIN_ZOOM = 0.05;
const MAX_ZOOM = 2;

type MapRect = { x: number; y: number; w: number; h: number };

type MinimapMapping = {
  scale: number;
  originX: number;
  originY: number;
};

const CanvasNavDataContext = createContext<{ shapes: BoardShape[]; edges: BoardEdge[] }>({
  shapes: [],
  edges: []
});

export function CanvasNavigationDataProvider({
  value,
  children
}: {
  value: { shapes: BoardShape[]; edges: BoardEdge[] };
  children: ReactNode;
}) {
  return <CanvasNavDataContext.Provider value={value}>{children}</CanvasNavDataContext.Provider>;
}

/** 计算节点所属逻辑树的根节点 id（沿父边向上爬） */
function climbToRoot(parentOf: Map<string, string>, startId: string): string {
  let current = startId;
  const visited = new Set<string>([current]);
  for (;;) {
    const parentId = parentOf.get(current);
    if (!parentId || visited.has(parentId)) {
      return current;
    }
    visited.add(parentId);
    current = parentId;
  }
}

/**
 * 把视角平滑定位到中心节点（逻辑图主根）：
 * 基于全量 shapes/edges 计算（即使根节点当前不在已加载的 tldraw 视口内，也能准确居中并触发视口补载）。
 * 1. 当前选中了某棵树里的节点时，优先定位这棵树的根；
 * 2. 否则定位可见后代节点最多的一棵树的根。
 * 缩放比例在合理范围内保持不变，过远/过近时拉回 100%。
 */
export function focusRootNode(
  editor: TldrawEditor,
  shapes: BoardShape[],
  edges: BoardEdge[]
): void {
  const hidden = hiddenShapeIds(shapes, edges);
  const visibleShapes = shapes.filter((shape) => !hidden.has(shape.id));
  if (visibleShapes.length === 0) {
    if (editor.getSelectedShapeIds().length > 0) {
      editor.zoomToSelection({ animation: { duration: 220 } });
    } else {
      editor.zoomToFit({ animation: { duration: 220 } });
    }
    return;
  }

  const shapeById = new Map(visibleShapes.map((shape) => [shape.id, shape]));
  const parentOf = new Map<string, string>();
  const childrenOf = new Map<string, string[]>();
  for (const edge of edges) {
    if (!shapeById.has(edge.fromShapeId) || !shapeById.has(edge.toShapeId)) {
      continue;
    }
    parentOf.set(edge.toShapeId, edge.fromShapeId);
    const list = childrenOf.get(edge.fromShapeId) ?? [];
    list.push(edge.toShapeId);
    childrenOf.set(edge.fromShapeId, list);
  }

  let targetRootId: string | null = null;
  for (const selectedId of editor.getSelectedShapeIds()) {
    const rawId = String(selectedId).replace(/^shape:/, "");
    if (shapeById.has(rawId)) {
      targetRootId = climbToRoot(parentOf, rawId);
      break;
    }
  }

  if (!targetRootId) {
    // 选可见后代最多的根作为主根
    let bestSize = -1;
    for (const node of visibleShapes) {
      if (parentOf.has(node.id)) {
        continue;
      }
      let size = 0;
      const stack = [node.id];
      const visited = new Set<string>(stack);
      while (stack.length > 0) {
        const id = stack.pop()!;
        size += 1;
        for (const childId of childrenOf.get(id) ?? []) {
          if (!visited.has(childId)) {
            visited.add(childId);
            stack.push(childId);
          }
        }
      }
      if (size > bestSize) {
        bestSize = size;
        targetRootId = node.id;
      }
    }
  }

  const rootShape = (targetRootId ? shapeById.get(targetRootId) : undefined) ?? visibleShapes[0];
  if (!rootShape) {
    return;
  }
  const currentZ = editor.getCamera().z;
  const targetZ = currentZ < 0.4 || currentZ > 2.5 ? 1 : currentZ;
  editor.zoomToBounds(new Box(rootShape.x, rootShape.y, rootShape.width, rootShape.height), {
    targetZoom: targetZ,
    animation: { duration: 240 }
  });
}

/** 以当前视口中心为锚点缩放到指定比例 */
function setZoomAroundCenter(editor: TldrawEditor, nextZ: number) {
  const targetZ = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, nextZ));
  const cam = editor.getCamera();
  if (Math.abs(cam.z - targetZ) < 0.0001) {
    return;
  }
  const vp = editor.getViewportPageBounds();
  // 与 getViewportPageBounds 保持一致的换算：pageMinX = -camera.x
  const newVpW = vp.w * (cam.z / targetZ);
  const newVpH = vp.h * (cam.z / targetZ);
  editor.setCamera({
    x: -(vp.center.x - newVpW / 2),
    y: -(vp.center.y - newVpH / 2),
    z: targetZ
  });
}

function zoomToSlider(z: number): number {
  const clamped = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, z));
  return Math.round((Math.log(clamped / MIN_ZOOM) / Math.log(MAX_ZOOM / MIN_ZOOM)) * 1000);
}

function sliderToZoom(pos: number): number {
  return MIN_ZOOM * Math.pow(MAX_ZOOM / MIN_ZOOM, pos / 1000);
}

/** 百分比数字单独订阅相机缩放：只有这一小块文字随缩放 re-render，不牵动小地图和滑杆容器 */
function ZoomPercent({ editor }: { editor: TldrawEditor }) {
  const zoom = useValue("canvas-nav-zoom-percent", () => editor.getCamera().z, [editor]);
  return (
    <button
      type="button"
      className="min-w-[3.1rem] rounded px-1 text-center text-xs tabular-nums text-ink/70 hover:bg-ink/5 hover:text-ink"
      title="恢复 100% 缩放（保持当前视野中心）"
      onClick={() => setZoomAroundCenter(editor, 1)}
    >
      {Math.round(zoom * 100)}%
    </button>
  );
}

/**
 * 左下角画布导航控件：全量鸟瞰小地图 + 缩放滑杆 + 全图/回中心快捷按钮。
 * 小地图直接读取后端全量 shapes（不读 tldraw 当前已加载节点），且映射比例固定：
 * 平移相机不会引起缩略图重算比例/原点，视野框也不会跳动。
 */
export function CanvasNavigation() {
  const editor = useEditor();
  const { shapes, edges } = useContext(CanvasNavDataContext);
  const [minimapOpen, setMinimapOpen] = useState(false);

  // 只在后端全量 shapes/edges 变化时计算一次矩形列表，过滤掉折叠隐藏的后代
  const visibleRects = useMemo<MapRect[]>(() => {
    const hidden = hiddenShapeIds(shapes, edges);
    return shapes
      .filter((shape) => !hidden.has(shape.id))
      .map((shape) => ({ x: shape.x, y: shape.y, w: shape.width, h: shape.height }));
  }, [shapes, edges]);

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const mappingRef = useRef<MinimapMapping | null>(null);
  const rectsRef = useRef<MapRect[]>(visibleRects);
  const forceFitRef = useRef(true);
  const rafRef = useRef<number | null>(null);
  const dragRef = useRef<{
    mode: "pan" | "move";
    startMouseX: number;
    startMouseY: number;
    startCamX: number;
    startCamY: number;
    startCamZ: number;
  } | null>(null);

  const drawMinimap = useCallback(() => {
    const canvas = canvasRef.current;
    if (!canvas) {
      return;
    }
    const dpr = window.devicePixelRatio || 1;
    const pixelW = Math.round(MAP_WIDTH * dpr);
    const pixelH = Math.round(MAP_HEIGHT * dpr);
    if (canvas.width !== pixelW || canvas.height !== pixelH) {
      canvas.width = pixelW;
      canvas.height = pixelH;
    }
    const ctx = canvas.getContext("2d");
    if (!ctx) {
      return;
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, MAP_WIDTH, MAP_HEIGHT);

    const rects = rectsRef.current;
    const pad = 8;
    const maxMapW = MAP_WIDTH - pad * 2;
    const maxMapH = MAP_HEIGHT - pad * 2;
    let bounds: { minX: number; minY: number; maxX: number; maxY: number } | null = null;
    for (const r of rects) {
      if (!bounds) {
        bounds = { minX: r.x, minY: r.y, maxX: r.x + r.w, maxY: r.y + r.h };
      } else {
        bounds.minX = Math.min(bounds.minX, r.x);
        bounds.minY = Math.min(bounds.minY, r.y);
        bounds.maxX = Math.max(bounds.maxX, r.x + r.w);
        bounds.maxY = Math.max(bounds.maxY, r.y + r.h);
      }
    }

    const prev = mappingRef.current;
    let needFit = forceFitRef.current || !prev;
    if (prev && bounds) {
      // 只有节点内容超出当前小地图边界时才整体外扩一次，平时比例尺/原点锁死不动
      const left = bounds.minX * prev.scale + prev.originX;
      const right = bounds.maxX * prev.scale + prev.originX;
      const top = bounds.minY * prev.scale + prev.originY;
      const bottom = bounds.maxY * prev.scale + prev.originY;
      if (left < 0 || top < 0 || right > MAP_WIDTH || bottom > MAP_HEIGHT) {
        needFit = true;
      }
    }

    if (bounds && (bounds.maxX > bounds.minX || bounds.maxY > bounds.minY)) {
      if (needFit) {
        const bw = Math.max(1, bounds.maxX - bounds.minX);
        const bh = Math.max(1, bounds.maxY - bounds.minY);
        // 额外预留 12% 余量，避免刚打完字稍微变宽就要频繁重设比例
        const scale = Math.min(maxMapW / bw, maxMapH / bh) * 0.88;
        const originX = (MAP_WIDTH - bw * scale) / 2 - bounds.minX * scale;
        const originY = (MAP_HEIGHT - bh * scale) / 2 - bounds.minY * scale;
        mappingRef.current = { scale, originX, originY };
      }
    } else if (!mappingRef.current) {
      mappingRef.current = { scale: 0.1, originX: MAP_WIDTH / 2, originY: MAP_HEIGHT / 2 };
    }
    forceFitRef.current = false;

    const m = mappingRef.current;
    if (m) {
      for (const r of rects) {
        ctx.fillStyle = "#94a3b8";
        ctx.fillRect(
          r.x * m.scale + m.originX,
          r.y * m.scale + m.originY,
          Math.max(1.5, r.w * m.scale),
          Math.max(1.5, r.h * m.scale)
        );
      }
    }

    const vp = editor.getViewportPageBounds();
    const vpMapX = vp.x * (m?.scale ?? 0.1) + (m?.originX ?? 0);
    const vpMapY = vp.y * (m?.scale ?? 0.1) + (m?.originY ?? 0);
    const vpMapW = vp.w * (m?.scale ?? 0.1);
    const vpMapH = vp.h * (m?.scale ?? 0.1);
    ctx.fillStyle = "rgba(59, 130, 246, 0.12)";
    ctx.fillRect(vpMapX, vpMapY, vpMapW, vpMapH);
    ctx.strokeStyle = "#3b82f6";
    ctx.lineWidth = 1.5;
    ctx.strokeRect(vpMapX, vpMapY, vpMapW, vpMapH);
  }, [editor]);

  const scheduleDraw = useCallback(() => {
    if (rafRef.current !== null) {
      return;
    }
    rafRef.current = window.requestAnimationFrame(() => {
      rafRef.current = null;
      drawMinimap();
    });
  }, [drawMinimap]);

  // 数据变化只更新 ref 并重绘 canvas，不触发 React render
  useEffect(() => {
    rectsRef.current = visibleRects;
    scheduleDraw();
  }, [visibleRects, scheduleDraw]);

  // 仅订阅相机 record 变化重绘视野框（React 组件本身不 re-render）
  useEffect(() => {
    if (!minimapOpen) {
      return;
    }
    drawMinimap();
    const unlisten = editor.store.listen(
      (entry) => {
        const changedIds = [
          ...Object.keys(entry.changes.added),
          ...Object.keys(entry.changes.updated),
          ...Object.keys(entry.changes.removed)
        ];
        if (changedIds.some((id) => id.startsWith("camera:"))) {
          scheduleDraw();
        }
      },
      { scope: "session" }
    );
    return () => {
      unlisten();
      if (rafRef.current !== null) {
        window.cancelAnimationFrame(rafRef.current);
        rafRef.current = null;
      }
    };
  }, [editor, minimapOpen, drawMinimap, scheduleDraw]);

  const centerViewportAtMapPoint = (mapX: number, mapY: number) => {
    const m = mappingRef.current;
    if (!m || m.scale <= 0) return;
    const pageX = (mapX - m.originX) / m.scale;
    const pageY = (mapY - m.originY) / m.scale;
    const vp = editor.getViewportPageBounds();
    editor.setCamera({
      x: -(pageX - vp.w / 2),
      y: -(pageY - vp.h / 2),
      z: editor.getCamera().z
    });
  };

  const handleMinimapPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    e.stopPropagation();
    e.preventDefault();
    e.currentTarget.setPointerCapture(e.pointerId);
    const rect = e.currentTarget.getBoundingClientRect();
    const mx = e.clientX - rect.left;
    const my = e.clientY - rect.top;
    const cam = editor.getCamera();
    const vp = editor.getViewportPageBounds();
    const m = mappingRef.current;
    const insideViewport = m
      ? mx >= vp.x * m.scale + m.originX &&
        mx <= (vp.x + vp.w) * m.scale + m.originX &&
        my >= vp.y * m.scale + m.originY &&
        my <= (vp.y + vp.h) * m.scale + m.originY
      : false;

    if (insideViewport) {
      dragRef.current = {
        mode: "pan",
        startMouseX: mx,
        startMouseY: my,
        startCamX: cam.x,
        startCamY: cam.y,
        startCamZ: cam.z
      };
    } else {
      centerViewportAtMapPoint(mx, my);
      const after = editor.getCamera();
      dragRef.current = {
        mode: "move",
        startMouseX: mx,
        startMouseY: my,
        startCamX: after.x,
        startCamY: after.y,
        startCamZ: after.z
      };
    }
  };

  const handleMinimapPointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    const drag = dragRef.current;
    if (!drag) return;
    e.stopPropagation();
    const rect = e.currentTarget.getBoundingClientRect();
    const mx = e.clientX - rect.left;
    const my = e.clientY - rect.top;
    const m = mappingRef.current;
    if (!m || m.scale <= 0) return;

    if (drag.mode === "pan") {
      // 基于固定比例尺计算线性位移，鼠标移出小地图边界也能继续拖动（已捕获指针），不会中途跳变
      const dPageX = (mx - drag.startMouseX) / m.scale;
      const dPageY = (my - drag.startMouseY) / m.scale;
      editor.setCamera({
        x: drag.startCamX - dPageX,
        y: drag.startCamY - dPageY,
        z: drag.startCamZ
      });
    } else {
      centerViewportAtMapPoint(mx, my);
    }
  };

  const handleMinimapPointerEnd = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!dragRef.current) return;
    e.stopPropagation();
    dragRef.current = null;
    if (e.currentTarget.hasPointerCapture(e.pointerId)) {
      e.currentTarget.releasePointerCapture(e.pointerId);
    }
  };

  return (
    <div className="pointer-events-none absolute inset-0 z-20">
      {/* 放在左下角：完全避开右下角 tldraw logo，也避开底部居中的属性栏 */}
      <div className="pointer-events-auto absolute bottom-4 left-4 flex flex-col items-start gap-2">
        {minimapOpen ? (
          <div className="rounded-lg border border-ink/10 bg-white/95 p-1.5 shadow-sm backdrop-blur">
            <div className="mb-1 flex items-center justify-between px-1 text-[11px] text-ink/50">
              <span className="flex items-center gap-1">
                <MapIcon className="h-3 w-3" />
                鸟瞰导航（全图）
              </span>
              <div className="flex items-center gap-0.5">
                <button
                  type="button"
                  className="rounded px-1 leading-none text-ink/40 hover:bg-ink/5 hover:text-ink"
                  title="重新适配小地图全图比例"
                  aria-label="重新适配小地图全图比例"
                  onClick={() => {
                    forceFitRef.current = true;
                    scheduleDraw();
                  }}
                >
                  <Maximize className="h-3 w-3" />
                </button>
                <button
                  type="button"
                  className="rounded px-1 leading-none text-ink/40 hover:bg-ink/5 hover:text-ink"
                  title="收起鸟瞰导航"
                  aria-label="收起鸟瞰导航"
                  onClick={() => setMinimapOpen(false)}
                >
                  <X className="h-3 w-3" />
                </button>
              </div>
            </div>
            <canvas
              ref={canvasRef}
              style={{ width: MAP_WIDTH, height: MAP_HEIGHT }}
              className="block cursor-crosshair touch-none rounded bg-slate-50/90"
              onPointerDown={handleMinimapPointerDown}
              onPointerMove={handleMinimapPointerMove}
              onPointerUp={handleMinimapPointerEnd}
              onPointerCancel={handleMinimapPointerEnd}
            />
          </div>
        ) : (
          <button
            type="button"
            className="flex h-8 w-8 items-center justify-center rounded-lg border border-ink/10 bg-white/95 text-ink/60 shadow-sm backdrop-blur hover:text-ink"
            title="展开鸟瞰导航"
            aria-label="展开鸟瞰导航"
            onClick={() => setMinimapOpen(true)}
          >
            <MapIcon className="h-4 w-4" />
          </button>
        )}

        <div className="flex items-center gap-1 rounded-full border border-ink/10 bg-white/95 px-2 py-1.5 shadow-sm backdrop-blur">
          <button
            type="button"
            className="flex h-6 w-6 items-center justify-center rounded-full text-ink/65 hover:bg-ink/5 hover:text-ink"
            title="缩小"
            aria-label="缩小"
            onClick={() => setZoomAroundCenter(editor, editor.getCamera().z / 1.25)}
          >
            <Minus className="h-3.5 w-3.5" />
          </button>
          <ZoomSliderInput editor={editor} />
          <button
            type="button"
            className="flex h-6 w-6 items-center justify-center rounded-full text-ink/65 hover:bg-ink/5 hover:text-ink"
            title="放大"
            aria-label="放大"
            onClick={() => setZoomAroundCenter(editor, editor.getCamera().z * 1.25)}
          >
            <Plus className="h-3.5 w-3.5" />
          </button>
          <ZoomPercent editor={editor} />
          <button
            type="button"
            className="flex h-6 w-6 items-center justify-center rounded-full text-ink/65 hover:bg-ink/5 hover:text-ink"
            title="缩放至适应全图"
            aria-label="缩放至适应全图"
            onClick={() => {
              forceFitRef.current = true;
              scheduleDraw();
              editor.zoomToFit({ animation: { duration: 220 } });
            }}
          >
            <Maximize className="h-3.5 w-3.5" />
          </button>
          <span className="mx-0.5 h-4 w-px bg-ink/10" />
          <button
            type="button"
            className="flex h-6 w-6 items-center justify-center rounded-full text-ink/65 hover:bg-ink/5 hover:text-ink"
            title="回到中心节点"
            aria-label="回到中心节点"
            onClick={() => focusRootNode(editor, shapes, edges)}
          >
            <LocateFixed className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>
    </div>
  );
}

/** 滑块输入单独订阅缩放：拖动时平滑更新，不影响小地图 canvas */
function ZoomSliderInput({ editor }: { editor: TldrawEditor }) {
  const zoom = useValue("canvas-nav-zoom-slider", () => editor.getCamera().z, [editor]);
  return (
    <input
      type="range"
      min={0}
      max={1000}
      step={1}
      value={zoomToSlider(zoom)}
      aria-label="缩放比例"
      title="拖动缩放视角"
      className="h-1.5 w-24 cursor-pointer accent-slate-700 sm:w-28"
      onChange={(e) => setZoomAroundCenter(editor, sliderToZoom(Number(e.target.value)))}
    />
  );
}
