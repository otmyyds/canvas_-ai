"use client";

import { useParams, useRouter } from "next/navigation";
import { useCallback, useEffect, useRef, useState } from "react";
import { ArrowLeft, Loader2, Share2 } from "lucide-react";
import { api, authUser } from "@/lib/api";
import type { BoardLayoutStyle, BoardLayoutUpdateResponse, MetaFeatures, TaskEvent } from "@/lib/types";
import { useBoardStore } from "@/lib/use-board-store";
import { useTaskStream } from "@/lib/use-task-stream";
import { WhiteboardEditor } from "@/components/whiteboard/whiteboard-editor";
import { ThemePicker } from "@/components/theme-picker";
import { GhostButton } from "@/components/ui";

/** 能力信息加载失败时按最保守的本地画布处理，避免误调已关闭的 AI/上传接口 */
const DEFAULT_FEATURES: MetaFeatures = {
  version: "1.0.0",
  aiEnabled: false,
  sourceUploadEnabled: false,
  imageUploadEnabled: true,
  shareEnabled: false,
  registrationEnabled: false,
  setupEnabled: false,
  projectMaxImages: 10
};

/**
 * 每个用户在每个画布下保存一个持续会话 id，刷新后继续同一段对话。
 * key 带登录邮箱，避免同一浏览器切换账号后复用上一个用户的会话 id。
 */
const AGENT_SESSION_PREFIX = "dc_agent_session_";

function agentSessionKey(boardId: string): string {
  const account = authUser.get()?.email ?? "anonymous";
  return `${AGENT_SESSION_PREFIX}${account}_${boardId}`;
}

function loadAgentSessionId(boardId: string): string | undefined {
  if (typeof window === "undefined") {
    return undefined;
  }
  return window.localStorage.getItem(agentSessionKey(boardId)) ?? undefined;
}

function saveAgentSessionId(boardId: string, sessionId: string) {
  if (typeof window !== "undefined") {
    window.localStorage.setItem(agentSessionKey(boardId), sessionId);
  }
}

export default function BoardPage() {
  const params = useParams<{ boardId: string }>();
  const boardId = Array.isArray(params.boardId) ? params.boardId[0] : params.boardId;

  if (!boardId) {
    return (
      <main className="flex min-h-screen items-center justify-center bg-mist text-ink/60">
        <Loader2 className="mr-2 h-4 w-4 animate-spin" />
        正在加载画布
      </main>
    );
  }

  return <BoardEditor boardId={boardId} />;
}

function BoardEditor({ boardId }: { boardId: string }) {
  const router = useRouter();
  const { board, edges, shapes, canvasElements, canvasBindings, tasks, files, assets, setBoard, setBoardRevision, setEdges,
    setShapes, setCanvasElements, setCanvasBindings, setTasks, setFiles, setAssets, upsertTask, applyBoardMutation } = useBoardStore();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  // 加载失败后的重试计数：递增触发重新拉取画布
  const [loadAttempt, setLoadAttempt] = useState(0);
  const [features, setFeatures] = useState<MetaFeatures>(DEFAULT_FEATURES);
  const [leaving, setLeaving] = useState(false);
  const flushBeforeLeaveRef = useRef<(() => Promise<boolean>) | null>(null);
  const handleFlushReady = useCallback((flush: (() => Promise<boolean>) | null) => {
    flushBeforeLeaveRef.current = flush;
  }, []);
  const [canvasRevision, setCanvasRevision] = useState(0);
  // 清空画布信号：CLEAR_CANVAS 步骤完成并回查确认后递增，驱动白板清空 tldraw 内容
  const [canvasClear, setCanvasClear] = useState(0);
  // 画布重载信号：任务失败/中断回退或 409 冲突时递增，白板重新载入服务端数据
  const [canvasReload, setCanvasReload] = useState(0);
  // 重载原因：rollback=AI 回退（重载后继续保存）；conflict=版本冲突（只载入最新内容）
  const [reloadKind, setReloadKind] = useState<"rollback" | "conflict">("rollback");
  // 封面刷新信号：AI 任务收尾/回滚后递增，编辑器据此刷新封面
  const [coverSignal, setCoverSignal] = useState(0);
  // 全量刷新请求序号：旧响应晚到时直接丢弃，避免覆盖新画布状态
  const loadSeqRef = useRef(0);
  // 当前组件实例是否仍挂载、仍展示这个画布：卸载或切换画布后，在途请求和任务事件都不能再写全局 store
  const aliveRef = useRef(true);
  const activeBoardIdRef = useRef(boardId);
  activeBoardIdRef.current = boardId;
  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
      loadSeqRef.current += 1;
    };
  }, []);
  const [editingTitle, setEditingTitle] = useState(false);
  const [titleDraft, setTitleDraft] = useState("");
  // 当前选中的图形节点真实 id（用于「编辑选中元素」任务）
  const [selection, setSelection] = useState<{ shapeIds: string[] }>({ shapeIds: [] });
  // 当前画布的后端会话 id，用于多轮对话；首次请求由后端创建
  const sessionIdRef = useRef<string | undefined>(loadAgentSessionId(boardId));

  useEffect(() => {
    sessionIdRef.current = loadAgentSessionId(boardId);
  }, [boardId]);
  // 分享链接复制状态与过期时间
  const [shareCopied, setShareCopied] = useState(false);
  const [shareExpiresAt, setShareExpiresAt] = useState<string>();

  async function share() {
    if (!features.shareEnabled) {
      return;
    }
    try {
      const { token, expiresAt } = await api.createShareLink(boardId);
      setShareExpiresAt(expiresAt);
      const url = `${window.location.origin}/share/${token}`;
      await navigator.clipboard.writeText(url);
      setShareCopied(true);
      setTimeout(() => setShareCopied(false), 2000);
    } catch (err) {
      setError(err instanceof Error ? err.message : "生成分享链接失败");
    }
  }

  /** 返回工作台前先保存并刷新封面；保存失败时必须用户确认才允许离开 */
  async function leaveBoard() {
    if (leaving) {
      return;
    }
    setLeaving(true);
    try {
      const saved = await flushBeforeLeaveRef.current?.();
      if (saved === false) {
        const confirmed = window.confirm("画布保存失败，离开后未保存的修改将丢失。仍要离开吗？");
        if (!confirmed) {
          setLeaving(false);
          return;
        }
      }
      router.push("/app");
    } catch {
      const confirmed = window.confirm("画布保存失败，离开后未保存的修改将丢失。仍要离开吗？");
      if (!confirmed) {
        setLeaving(false);
        return;
      }
      router.push("/app");
    }
  }

  async function renameBoard(title: string) {
    const safe = title.trim();
    if (!safe || safe === board?.title) {
      return;
    }
    const updated = await api.renameBoard(boardId, safe);
    setBoard(updated);
  }

  const loadAll = useCallback(async () => {
    // 已卸载或已切到别的画布：旧闭包不能再发起加载，否则会递增共享序号并把旧画布数据写回全局 store
    if (!aliveRef.current || activeBoardIdRef.current !== boardId) {
      return false;
    }
    const seq = ++loadSeqRef.current;
    const isStale = () => seq !== loadSeqRef.current || !aliveRef.current || activeBoardIdRef.current !== boardId;
    setError(undefined);
    // 先拿运行时能力：lite 下不请求已关闭的任务/资料接口
    const meta = await api.getMeta().catch(() => DEFAULT_FEATURES);
    if (isStale()) {
      return false;
    }
    setFeatures(meta);
    const [boardResult, canvasResult, taskResult, fileResult, assetResult] = await Promise.all([
      api.getBoard(boardId),
      api.getBoardCanvas(boardId),
      meta.aiEnabled ? api.listTasks(boardId) : Promise.resolve([]),
      meta.sourceUploadEnabled ? api.listFiles(boardId) : Promise.resolve([]),
      meta.imageUploadEnabled ? api.listAssets(boardId) : Promise.resolve([])
    ]);
    // 晚到的旧响应不能覆盖新状态，否则会把刚创建的节点当成残留清理掉
    if (isStale()) {
      return false;
    }
    setBoard({ ...boardResult, revision: canvasResult.revision });
    setEdges(canvasResult.edges);
    setShapes(canvasResult.shapes);
    setCanvasElements(canvasResult.elements);
    setCanvasBindings(canvasResult.bindings);
    setTasks(taskResult);
    setFiles(fileResult);
    setAssets(assetResult);
    return true;
  }, [boardId, setBoard, setEdges, setShapes, setCanvasElements, setCanvasBindings, setFiles, setTasks, setAssets]);

  useEffect(() => {
    let active = true;
    setLoading(true);
    loadAll()
      .catch((err: Error) => {
        if (active) {
          setError(err.message);
        }
        return false;
      })
      .finally(() => {
        // 只有本次加载仍然有效时才结束 loading：被取代的旧 loadAll 会在 seq 校验处提前返回，
        // 若它照样把 loading 关掉，编辑器会在 store 还留着上一个画布数据时挂载（StrictMode 双执行必现）
        if (active) {
          setLoading(false);
        }
      });
    return () => {
      active = false;
      // 让被取代的旧 loadAll 在后续 await 后也能立即失效
      loadSeqRef.current += 1;
    };
  }, [loadAll, loadAttempt]);

  /**
   * 手动刷新：重新拉取后端数据后递增 canvasRevision。
   * 手动新建/删除/折叠/排序/布局均走增量合并，不触发这里的全量刷新。
   */
  const refreshBoard = useCallback(async () => {
    const applied = await loadAll();
    if (applied) {
      setCanvasRevision((value) => value + 1);
    }
  }, [loadAll]);

  const onTaskEvent = useCallback(
    async (event: TaskEvent) => {
      const isActiveBoard = () => aliveRef.current && activeBoardIdRef.current === boardId;
      if (event.boardId !== boardId || !isActiveBoard()) {
        return;
      }
      const taskResult = await api.listTasks(boardId);
      if (!isActiveBoard()) {
        return;
      }
      setTasks(taskResult);
      // 拉取规范化画布和资产的最新数据，供步骤完成/任务收尾时同步到白板
      const refreshCanvas = async () => {
        const [canvasResult, assetResult] = await Promise.all([
          api.getBoardCanvas(boardId),
          api.listAssets(boardId)
        ]);
        if (!isActiveBoard()) {
          return null;
        }
        setEdges(canvasResult.edges);
        setShapes(canvasResult.shapes);
        setCanvasElements(canvasResult.elements);
        setCanvasBindings(canvasResult.bindings);
        setAssets(assetResult);
        // AI 修改同样会递增 revision，必须同步回 store，避免下一次手动编辑带旧版本
        setBoardRevision(canvasResult.revision);
        return canvasResult;
      };
      if (event.type === "task.step") {
        // 每一步结束时立即刷新画布，让用户看到该步的真实效果
        if (event.status === "DONE" || event.status === "FAILED") {
          const canvasResult = await refreshCanvas();
          if (!canvasResult) {
            return;
          }
          setCanvasRevision((value) => value + 1);
          if (event.status === "DONE" && event.stepType === "CLEAR_CANVAS") {
            // 前端回查：只有任务列表确实存在已完成的 CLEAR_CANVAS 步骤，且服务端画布已为空时才清空本地
            const task = taskResult.find((item) => item.id === event.taskId);
            const stepConfirmed = task?.steps.some(
              (step) => step.stepType === "CLEAR_CANVAS" && step.status === "DONE"
            ) ?? false;
            const canvasEmpty = canvasResult.shapes.length === 0 && canvasResult.edges.length === 0
              && canvasResult.elements.length === 0;
            if (task && (task.type === "CLEAR_CANVAS" || stepConfirmed) && canvasEmpty) {
              setCanvasClear((value) => value + 1);
            }
          }
        }
        return;
      }
      if (event.type === "task.actions" || event.type === "task.done") {
        const canvasResult = await refreshCanvas();
        if (!canvasResult) {
          return;
        }
        setCanvasRevision((value) => value + 1);
        if (event.type === "task.done") {
          setCoverSignal((value) => value + 1);
        }
        return;
      }
      if (event.type === "task.failed" || event.type === "task.aborted") {
        // 失败/中断时后端已回退到计划开始前（并递增 revision），拉取恢复后的数据并强制白板重载
        const canvasResult = await refreshCanvas();
        if (!canvasResult) {
          return;
        }
        setReloadKind("rollback");
        setCanvasReload((value) => value + 1);
        setCoverSignal((value) => value + 1);
      }
    },
    [boardId, setBoardRevision, setEdges, setShapes, setCanvasElements, setCanvasBindings, setTasks, setAssets]
  );

  const connection = useTaskStream(boardId, onTaskEvent, features.aiEnabled);

  async function assist(prompt: string) {
    // 每次提交携带幂等键：网络重试/重复点击不会创建重复任务
    const idempotencyKey = crypto.randomUUID();
    const result = await api.assist(boardId, prompt, selection, sessionIdRef.current, idempotencyKey);
    // 后端每次都会返回会话 id；首次请求后保存，后续多轮复用同一段记忆
    if (result.sessionId) {
      sessionIdRef.current = result.sessionId;
      saveAgentSessionId(boardId, result.sessionId);
    }
    if (result.kind === "task") {
      // 立即把新计划插入任务列表，任务卡不用等下一次事件刷新才出现
      upsertTask(result.task);
    }
    return result;
  }

  /**
   * 切换思维导图排布：后端校验 expectedRevision 后立即重排，返回增量节点供编辑器合并。
   */
  async function changeLayoutStyle(style: BoardLayoutStyle, expectedRevision: number): Promise<BoardLayoutUpdateResponse> {
    const result = await api.updateBoardLayout(boardId, style, expectedRevision);
    setBoard({ ...result.board, revision: result.revision });
    return result;
  }

  const handleProjectImported = useCallback(async () => {
    await loadAll();
    if (!aliveRef.current || activeBoardIdRef.current !== boardId) {
      return;
    }
    // 无论这次拉取是否被更新的请求取代，都强制编辑器重载以退出导入锁定状态
    setCanvasReload((value) => value + 1);
  }, [boardId, loadAll]);

  /** 409 冲突：重新拉取服务端最新数据并让编辑器以“冲突模式”重载（不再回写本地旧状态） */
  const handleConflictReload = useCallback(async () => {
    if (!aliveRef.current || activeBoardIdRef.current !== boardId) {
      return;
    }
    setReloadKind("conflict");
    const applied = await loadAll();
    if (!applied || !aliveRef.current || activeBoardIdRef.current !== boardId) {
      return;
    }
    setCanvasReload((value) => value + 1);
  }, [boardId, loadAll]);

  async function abortTask(taskId: string) {
    await api.abortTask(taskId);
    setTasks(await api.listTasks(boardId));
  }

  async function uploadFile(file: File) {
    await api.uploadFile(boardId, file);
    setFiles(await api.listFiles(boardId));
  }

  async function deleteFile(fileId: string) {
    await api.deleteFile(boardId, fileId);
    setFiles(await api.listFiles(boardId));
  }

  async function reindexFile(fileId: string) {
    await api.reindexFile(boardId, fileId);
    setFiles(await api.listFiles(boardId));
  }

  return (
    <main className="flex h-screen min-h-0 flex-col bg-mist">
      <header className="flex h-14 shrink-0 items-center justify-between border-b border-ink/10 bg-white px-4">
        <div className="flex items-center gap-3">
          <GhostButton onClick={() => void leaveBoard()} disabled={leaving}>
            <ArrowLeft className="h-4 w-4" />
            {leaving ? "保存中" : "返回"}
          </GhostButton>
          <div>
            {editingTitle ? (
              <input
                autoFocus
                value={titleDraft}
                onChange={(event) => setTitleDraft(event.target.value)}
                onBlur={() => {
                  setEditingTitle(false);
                  void renameBoard(titleDraft);
                }}
                onKeyDown={(event) => {
                  if (event.key === "Enter") {
                    (event.target as HTMLInputElement).blur();
                  }
                  if (event.key === "Escape") {
                    setEditingTitle(false);
                  }
                }}
                className="w-64 rounded border border-accent/40 px-1 py-0.5 text-sm font-semibold text-ink outline-none"
              />
            ) : (
              <h1
                className="cursor-pointer text-sm font-semibold text-ink hover:text-accent"
                title="点击重命名"
                onClick={() => {
                  setTitleDraft(board?.title ?? "");
                  setEditingTitle(true);
                }}
              >
                {board?.title ?? "文档画布"}
              </h1>
            )}
            <p className="text-xs text-ink/50">单人私有画布 · AI 任务实时进度</p>
          </div>
        </div>
        <div className="flex items-center gap-3">
          <ThemePicker />
          {features.shareEnabled ? (
            <GhostButton
              onClick={() => void share()}
              title={shareExpiresAt
                ? `生成只读分享链接（当前链接有效期至 ${new Date(shareExpiresAt).toLocaleString("zh-CN")}）`
                : "生成只读分享链接"}
            >
              <Share2 className="h-4 w-4" />
              {shareCopied ? "已复制" : "分享"}
            </GhostButton>
          ) : null}
          <div className="text-xs text-ink/50">{shapes.length} 个节点 · {edges.length} 条连线</div>
        </div>
      </header>

      {error ? (
        <div className="border-b border-coral/20 bg-coral/10 px-4 py-2 text-sm text-coral">{error}</div>
      ) : null}

      {loading || board?.id !== boardId ? (
        board?.id !== boardId && !loading && error ? (
          <div className="flex flex-1 flex-col items-center justify-center gap-3 text-sm text-ink/55">
            <span>画布加载失败</span>
            <GhostButton
              onClick={() => {
                setError(undefined);
                setLoading(true);
                setLoadAttempt((value) => value + 1);
              }}
            >
              重试
            </GhostButton>
          </div>
        ) : (
          <div className="flex flex-1 items-center justify-center text-sm text-ink/55">
            <Loader2 className="mr-2 h-4 w-4 animate-spin" />
            正在加载工作区
          </div>
        )
      ) : (
        <WhiteboardEditor
          // 每个画布一个独立编辑器实例：切画布时彻底重置 revision、水合标记等内部 ref
          key={boardId}
          boardId={boardId}
          boardTitle={board?.title}
          edges={edges}
          shapes={shapes}
          canvasElements={canvasElements}
          canvasBindings={canvasBindings}
          assets={assets}
          files={files}
          tasks={tasks}
          connection={connection}
          boardRevision={board?.revision}
          hasCover={Boolean(board?.hasCover)}
          reloadKind={reloadKind}
          coverSignal={coverSignal}
          projectMaxImages={features.projectMaxImages}
          onProjectImported={handleProjectImported}
          canvasRevision={canvasRevision}
          clearSignal={canvasClear}
          reloadSignal={canvasReload}
          onRefresh={refreshBoard}
          onBoardMutation={applyBoardMutation}
          onRevisionChange={setBoardRevision}
          onConflict={handleConflictReload}
          onAssist={assist}
          onAbortTask={abortTask}
          onUploadFile={uploadFile}
          onDeleteFile={deleteFile}
          onReindexFile={reindexFile}
          onSelectionChange={setSelection}
          selectionCount={selection.shapeIds.length}
          layoutStyle={board?.layoutStyle}
          radialMaxNodes={board?.radialMaxNodes}
          onLayoutStyleChange={changeLayoutStyle}
          aiEnabled={features.aiEnabled}
          sourceUploadEnabled={features.sourceUploadEnabled}
          imageUploadEnabled={features.imageUploadEnabled}
          onFlushReady={handleFlushReady}
        />
      )}
    </main>
  );
}
