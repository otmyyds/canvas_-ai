"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import Link from "next/link";
import { useParams } from "next/navigation";
import { Tldraw, createTLStore } from "tldraw";
import type { Editor as TldrawEditor } from "@tldraw/editor";
import { ArrowLeft, Loader2, Lock } from "lucide-react";
import { api } from "@/lib/api";
import type { SharedBoard } from "@/lib/types";
import { syncGraphVisuals, type GraphViewport } from "@/lib/whiteboard/shape-render";
import {
  applyInitialCamera,
  renderViewportForEditor,
  waitForViewportSize
} from "@/lib/whiteboard/viewport";
import { whiteboardBindingUtils, whiteboardShapeUtils } from "@/lib/whiteboard/mindmap-shapes";
import { GhostButton } from "@/components/ui";

/**
 * 分享画布只读页：凭 /share/{token} 无需登录查看画布快照 + 图形节点。
 * tldraw 以只读模式渲染（隐藏 UI + isReadonly），不可编辑。
 */
export default function SharePage() {
  const params = useParams<{ token: string }>();
  const token = Array.isArray(params.token) ? params.token[0] : params.token;
  const [board, setBoard] = useState<SharedBoard>();
  const [error, setError] = useState<string>();

  useEffect(() => {
    if (!token) {
      return;
    }
    api
      .getSharedBoard(token)
      .then(setBoard)
      .catch((err: Error) => setError(err.message));
  }, [token]);

  return (
    <main className="flex h-screen min-h-0 flex-col bg-mist">
      <header className="flex h-14 shrink-0 items-center justify-between border-b border-ink/10 bg-white px-4">
        <div className="flex items-center gap-3">
          <Link href="/app">
            <GhostButton>
              <ArrowLeft className="h-4 w-4" />
              返回
            </GhostButton>
          </Link>
          <div>
            <h1 className="text-sm font-semibold text-ink">{board?.title ?? "分享画布"}</h1>
            <p className="text-xs text-ink/50">只读分享 · 无法编辑</p>
          </div>
        </div>
        <Lock className="h-4 w-4 text-ink/40" />
      </header>

      {error ? (
        <div className="flex flex-1 items-center justify-center text-sm text-ink/60">{error}</div>
      ) : !board ? (
        <div className="flex flex-1 items-center justify-center text-sm text-ink/60">
          <Loader2 className="mr-2 h-4 w-4 animate-spin" />
          正在加载分享画布
        </div>
      ) : (
        <ReadonlyCanvas board={board} token={token ?? ""} />
      )}
    </main>
  );
}

function ReadonlyCanvas({ board, token }: { board: SharedBoard; token: string }) {
  const store = useMemo(
    () =>
      createTLStore({
        shapeUtils: whiteboardShapeUtils,
        bindingUtils: whiteboardBindingUtils,
        defaultName: board.title
      }),
    [board]
  );
  const [editor, setEditor] = useState<TldrawEditor | null>(null);
  const [ready, setReady] = useState(false);
  const lastSyncedViewportRef = useRef<GraphViewport | null>(null);

  const onMount = useCallback(
    (mountedEditor: TldrawEditor) => {
      // 与编辑页保持一致，分享页也固定浅色画布
      mountedEditor.user.updateUserPreferences({ colorScheme: "light" });
      void (async () => {
        // 先按后端资产重建图片资产记录，再写入自由元素与绑定，最后按布局风格生成结构化图
        const assetsById = new Map(board.assets.map((asset) => [asset.id, asset]));
        for (const asset of board.assets) {
          const assetRecordId = `asset:${asset.id}`;
          if (mountedEditor.getAsset(assetRecordId as never)) {
            continue;
          }
          mountedEditor.createAssets([{
            id: assetRecordId,
            typeName: "asset",
            type: "image",
            props: {
              name: asset.id,
              src: api.sharedAssetContentUrl(token, asset.id),
              w: asset.width ?? 512,
              h: asset.height ?? 512,
              mimeType: asset.mimeType,
              isAnimated: false
            },
            meta: { fileId: asset.id }
          } as never]);
        }
        const records: unknown[] = [];
        for (const element of board.elements) {
          let record: Record<string, unknown>;
          try {
            record = JSON.parse(element.recordJson) as Record<string, unknown>;
          } catch {
            continue;
          }
          if (!record?.id) {
            continue;
          }
          if (!record.typeName) {
            record.typeName = "shape";
          }
          if (record.typeName !== "shape") {
            continue;
          }
          if (record.type === "image" || element.elementType === "image") {
            const rawId = String(record.id).replace(/^shape:/, "");
            const assetId = element.assetId ?? (assetsById.has(rawId) ? rawId : null);
            if (assetId && assetsById.has(assetId)) {
              const props = (record.props && typeof record.props === "object")
                ? record.props as Record<string, unknown>
                : {};
              record.props = {
                ...props,
                assetId: `asset:${assetId}`,
                url: api.sharedAssetContentUrl(token, assetId)
              };
            }
          }
          records.push(record);
        }
        for (const binding of board.bindings) {
          try {
            const record = JSON.parse(binding.recordJson) as Record<string, unknown>;
            if (record?.id) {
              if (!record.typeName) {
                record.typeName = "binding";
              }
              if (record.typeName === "binding") {
                records.push(record);
              }
            }
          } catch {
            // 单条绑定损坏不影响其余画布内容展示
          }
        }
        if (records.length > 0) {
          mountedEditor.run(() => {
            mountedEditor.store.put(records as never);
          }, { history: "ignore" });
        }
        await waitForViewportSize(mountedEditor);
        applyInitialCamera(mountedEditor, board.shapes, board.edges);
        const viewport = renderViewportForEditor(mountedEditor);
        await syncGraphVisuals(mountedEditor, board.shapes, board.edges, board.layoutStyle, { viewport });
        lastSyncedViewportRef.current = viewport;
        mountedEditor.clearHistory();
        mountedEditor.updateInstanceState({ isReadonly: true });
        setEditor(mountedEditor);
        setReady(true);
      })();
    },
    [board, token]
  );

  // 只读分享页平移/缩放后同样按视口补载；同步前临时恢复可写，避免 tldraw 跳过创建
  useEffect(() => {
    if (!editor || !ready) {
      return;
    }
    let timer: number | null = null;
    const syncViewport = async () => {
      const last = lastSyncedViewportRef.current;
      const bounds = editor.getViewportPageBounds();
      if (last && bounds.minX >= last.minX && bounds.minY >= last.minY
        && bounds.maxX <= last.maxX && bounds.maxY <= last.maxY) {
        return;
      }
      editor.updateInstanceState({ isReadonly: false });
      try {
        const viewport = renderViewportForEditor(editor);
        await syncGraphVisuals(editor, board.shapes, board.edges, board.layoutStyle, { viewport });
        lastSyncedViewportRef.current = viewport;
      } finally {
        editor.updateInstanceState({ isReadonly: true });
      }
    };
    const schedule = () => {
      if (timer != null) {
        window.clearTimeout(timer);
      }
      timer = window.setTimeout(() => {
        timer = null;
        void syncViewport();
      }, 120);
    };
    const unlisten = editor.store.listen(schedule, { scope: "session" });
    window.addEventListener("resize", schedule);
    return () => {
      unlisten();
      window.removeEventListener("resize", schedule);
      if (timer != null) {
        window.clearTimeout(timer);
      }
    };
  }, [board, editor, ready]);

  return (
    <div className="relative min-h-0 flex-1 overflow-hidden bg-canvas">
      <Tldraw
        store={store}
        onMount={onMount}
        hideUi
        autoFocus={false}
        className="h-full w-full"
        shapeUtils={whiteboardShapeUtils}
        bindingUtils={whiteboardBindingUtils}
      />
    </div>
  );
}
