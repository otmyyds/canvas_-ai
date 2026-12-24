"use client";

import { FormEvent, useEffect, useMemo, useRef, useState } from "react";
import { Ban, Bot, Loader2, PanelRightClose, Send, User } from "lucide-react";
import type { AiTask, AiTaskType, AssistResult } from "@/lib/types";
import { Button, GhostButton, IconButton, Textarea } from "@/components/ui";

type TaskPanelProps = {
  boardId: string;
  tasks: AiTask[];
  connection: string;
  onAssist: (prompt: string) => Promise<AssistResult>;
  onAbortTask: (taskId: string) => Promise<void>;
  /** 当前选中的元素数量（>0 时提示「操作将针对选中元素」） */
  selectionCount?: number;
};

/** 对话消息（user=用户气泡，assistant=AI 回复或任务卡） */
type ChatMessage = {
  role: "user" | "assistant";
  content: string;
  task?: AiTask;
};

/**
 * 快捷任务入口类型。点击按钮只填充提示词前缀，真正的意图判断交给后端分类器。
 */
const QUICK_TASK_TYPES: AiTaskType[] = [
  "GENERATE_MINDMAP",
  "GENERATE_FLOWCHART",
  "GENERATE_IMAGE",
  "STUDY_PLAN",
  "PRODUCT_REQUIREMENT",
  "DOCUMENT_SUMMARY",
  "CANVAS_STRUCTURE"
];

const taskStatusText: Record<string, string> = {
  CREATED: "已创建",
  QUEUED: "排队中",
  RUNNING: "执行中",
  SUCCEEDED: "已完成",
  FAILED: "失败",
  ABORTING: "正在中断",
  ABORTED: "已中断"
};

const stepStatusText: Record<string, string> = {
  PENDING: "待执行",
  RUNNING: "执行中",
  DONE: "完成",
  FAILED: "失败",
  ABORTED: "已中断",
  SKIPPED: "未执行"
};

const connectionText: Record<string, string> = {
  idle: "未连接",
  connecting: "连接中",
  connected: "已连接",
  closed: "已断开",
  error: "连接异常"
};

const activeStatuses = new Set(["CREATED", "QUEUED", "RUNNING", "ABORTING"]);

/** 任务类型 → 中文标签 */
const taskLabel: Record<AiTaskType, string> = {
  AGENT_PLAN: "执行计划",
  DOCUMENT_SUMMARY: "总结资料",
  CANVAS_STRUCTURE: "整理画布",
  CLEAR_CANVAS: "清空画布",
  STUDY_PLAN: "学习计划",
  PRODUCT_REQUIREMENT: "产品需求",
  GENERATE_MINDMAP: "思维导图",
  GENERATE_FLOWCHART: "流程图",
  GENERATE_IMAGE: "生成图片",
  EDIT_ELEMENT: "编辑元素"
};

/** 会话持久化 key（按画布隔离） */
const sessionKey = (boardId: string) => `dc_chat_${boardId}`;

/** 面板展开状态持久化 key：用户隐藏后刷新页面仍然保持隐藏 */
const PANEL_OPEN_KEY = "dc_chat_open";

function loadPanelOpen(): boolean {
  try {
    return window.localStorage.getItem(PANEL_OPEN_KEY) !== "0";
  } catch {
    return true;
  }
}

type PersistedMessage = {
  role: "user" | "assistant";
  content: string;
  /** 轻量任务卡快照，让刷新后历史对话中的任务卡和工作日志依然完整保留 */
  task?: AiTask;
};

function loadSession(boardId: string): ChatMessage[] {
  try {
    const raw = window.localStorage.getItem(sessionKey(boardId));
    if (!raw) {
      return [];
    }
    const list = JSON.parse(raw) as PersistedMessage[];
    return list
      .filter((m) => m && (m.role === "user" || m.role === "assistant") && typeof m.content === "string")
      .map((m) => ({ role: m.role, content: m.content, ...(m.task ? { task: m.task } : {}) }));
  } catch {
    return [];
  }
}

/** 精简任务卡快照字段，避免 localStorage 膨胀，同时保留完整 workLogs 供刷新后回看 */
function toTaskSnapshot(task: AiTask): AiTask {
  return {
    ...task,
    steps: task.steps.map((s) => ({
      ...s,
      workLogs: s.workLogs ? s.workLogs.slice(-80) : undefined,
    })),
  };
}

function taskIdsOf(messages: ChatMessage[]): Set<string> {
  return new Set(messages.map((m) => m.task?.id).filter((id): id is string => Boolean(id)));
}

/**
 * 右侧 AI 助手面板（对话式交互）。
 *
 * 交互模型：
 * - 用户输入 → onAssist 统一提交后端，由预检 Agent 路由：
 *   a) 需要执行 → 返回 kind=task，父组件刷新 tasks，TaskCard 自动追加
 *   b) 直接回答 → 返回 kind=reply，追加 assistant 文本气泡
 * - 对话流中嵌入 TaskCard（任务进度/步骤/中断），与聊天消息混合展示
 *
 * 数据流：
 * 1. 用户输入 → submit() 调 onAssist(prompt)
 * 2. onAssist 调后端 /assist：预检 + 分流（回复/任务）
 * 3. kind=reply → 追加文本气泡；kind=task → 父组件刷新 tasks
 * 4. 新任务出现（tasks[0] 变化）→ 追加一条含 TaskCard 的 assistant 消息
 *
 * 持久化：对话文本按画布隔离存 localStorage（dc_chat_{boardId}），刷新不丢；
 * 任务卡不持久化（任务本身在后端有记录）。
 *
 * @param boardId 画布 id（会话持久化 key 用）
 * @param tasks 任务列表（驱动 TaskCard 进度）
 * @param connection WebSocket 连接状态
 * @param onAssist 统一提交回调（父组件封装，调后端 /assist）
 * @param onAbortTask 中断任务回调
 */
export function TaskPanel({ boardId, tasks, connection, onAssist, onAbortTask, selectionCount = 0 }: TaskPanelProps) {
  const [initialSession] = useState<ChatMessage[]>(() => loadSession(boardId));
  const [messages, setMessages] = useState<ChatMessage[]>(initialSession);
  const [prompt, setPrompt] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string>();
  // 面板可隐藏：收起后保留一条窄边栏，需要时点一下再展开
  const [open, setOpen] = useState(() => (typeof window === "undefined" ? true : loadPanelOpen()));
  const listRef = useRef<HTMLDivElement>(null);
  const activeTask = useMemo(() => tasks.find((task) => activeStatuses.has(task.status)), [tasks]);
  // 已展示的任务 id（含从历史会话恢复的任务卡），避免刷新或切换画布后任务卡重复追加
  const shownTaskIdsRef = useRef<Set<string>>(taskIdsOf(initialSession));

  // 切换画布时重置会话（连同该画布已持久化的任务卡 id 一起恢复，防止重复追加）
  useEffect(() => {
    const loaded = loadSession(boardId);
    setMessages(loaded);
    shownTaskIdsRef.current = taskIdsOf(loaded);
  }, [boardId]);

  // 持久化最近 60 条消息（含任务卡与工作日志快照），刷新后对话与 AI 工作过程依然完整
  useEffect(() => {
    const persisted: PersistedMessage[] = messages.slice(-60).map((m) => ({
      role: m.role,
      content: m.content,
      ...(m.task ? { task: toTaskSnapshot(m.task) } : {}),
    }));
    try {
      window.localStorage.setItem(sessionKey(boardId), JSON.stringify(persisted));
    } catch {
      // 存储失败忽略
    }
  }, [boardId, messages]);

  // 新任务出现时追加一条 AI 消息（去重）
  useEffect(() => {
    const latest = tasks[0];
    if (!latest || shownTaskIdsRef.current.has(latest.id)) {
      return;
    }
    shownTaskIdsRef.current.add(latest.id);
    setMessages((prev) => [...prev, { role: "assistant", content: latest.prompt, task: latest }]);
  }, [tasks]);

  // 滚动到底部
  useEffect(() => {
    listRef.current?.scrollTo({ top: listRef.current.scrollHeight });
  }, [messages]);

  async function submit(event: FormEvent) {
    event.preventDefault();
    const text = prompt.trim();
    if (!text) {
      return;
    }
    setMessages((prev) => [...prev, { role: "user", content: text }]);
    setPrompt("");
    setSubmitting(true);
    setError(undefined);
    try {
      // 统一交给后端预检：reply 纯文本 / task 后台任务
      const result = await onAssist(text);
      if (result.kind === "reply") {
        setMessages((prev) => [...prev, { role: "assistant", content: result.reply }]);
      } else {
        // 立即追加计划卡，并登记 id，避免 tasks 刷新后的 useEffect 重复追加
        shownTaskIdsRef.current.add(result.task.id);
        setMessages((prev) =>
          prev.some((message) => message.task?.id === result.task.id)
            ? prev
            : [...prev, { role: "assistant", content: result.task.prompt, task: result.task }]
        );
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "操作失败，请稍后重试");
    } finally {
      setSubmitting(false);
    }
  }

  function toggleOpen(next: boolean) {
    setOpen(next);
    try {
      window.localStorage.setItem(PANEL_OPEN_KEY, next ? "1" : "0");
    } catch {
      // 存储失败只影响刷新后的默认状态，当前会话仍然生效
    }
  }

  // 收起后只留一条窄边栏：不遮挡画布，随时可以点开
  if (!open) {
    return (
      <aside className="flex w-12 shrink-0 flex-col items-center border-l border-ink/10 bg-white py-3">
        <IconButton title="展开 AI 助手" aria-label="展开 AI 助手" onClick={() => toggleOpen(true)}>
          <Bot className="h-4 w-4" />
        </IconButton>
        <span className="mt-3 select-none text-[11px] font-medium tracking-[0.2em] text-ink/45 [writing-mode:vertical-rl]">
          AI 助手
        </span>
        <span
          className={`mb-1 mt-auto h-2 w-2 rounded-full ${connectionDotClass(connection)}`}
          title={`连接：${connectionText[connection] ?? connection}`}
        />
      </aside>
    );
  }

  return (
    <aside className="flex w-96 shrink-0 flex-col border-l border-ink/10 bg-white">
      <div className="border-b border-ink/10 px-4 py-3">
        <div className="flex items-center justify-between">
          <div className="flex items-center gap-2">
            <Bot className="h-4 w-4 text-accent" />
            <h2 className="text-sm font-semibold text-ink">AI 助手</h2>
          </div>
          <div className="flex items-center gap-2">
            <span className="text-xs text-ink/50">连接：{connectionText[connection] ?? connection}</span>
            <IconButton
              className="h-7 w-7"
              title="隐藏 AI 助手"
              aria-label="隐藏 AI 助手"
              onClick={() => toggleOpen(false)}
            >
              <PanelRightClose className="h-4 w-4" />
            </IconButton>
          </div>
        </div>
      </div>

      <div ref={listRef} className="min-h-0 flex-1 space-y-3 overflow-auto p-3">
        {messages.length === 0 ? (
          <div className="rounded-md border border-dashed border-ink/15 p-4 text-xs leading-5 text-ink/50">
            你好，我是画布 AI 助手。直接输入你的需求，例如：
            <br />· 总结当前资料的核心内容
            <br />· 生成「人工智能学习路线」思维导图
            <br />· 画一个用户注册流程图
            <br />· 整理当前画布结构
          </div>
        ) : null}

        {messages.map((message, index) => {
          // 从最新 tasks 里找对应任务，保证状态实时同步（而非 push 时的快照）
          const latestTask = message.task ? tasks.find((t) => t.id === message.task!.id) ?? message.task : undefined;
          return (
            <div key={index} className="space-y-2">
              {message.role === "user" ? (
                <div className="flex justify-end">
                  <div className="max-w-[85%] rounded-xl rounded-br-sm bg-accent px-3 py-2 text-sm text-white">
                    {message.content}
                  </div>
                </div>
              ) : (
                <div className="flex gap-2">
                  <div className="mt-0.5 shrink-0">
                    <User className="h-3.5 w-3.5 text-accent" />
                  </div>
                  <div className="min-w-0 flex-1">
                    <p className="text-xs text-ink/60">{message.content}</p>
                    {latestTask ? <TaskCard task={latestTask} onAbort={onAbortTask} /> : null}
                  </div>
                </div>
              )}
            </div>
          );
        })}
      </div>

      <div className="border-t border-ink/10 p-3">
        {/* 任务快捷入口 */}
        <div className="mb-2 flex flex-wrap gap-1">
          {QUICK_TASK_TYPES.map((type) => (
            <button
              key={type}
              type="button"
              disabled={submitting || Boolean(activeTask)}
              onClick={() => {
                setPrompt(`${taskLabel[type] ?? type}：`);
              }}
              className="rounded border border-ink/10 bg-mist px-2 py-1 text-[11px] text-ink/70 transition hover:border-accent/40 hover:text-accent disabled:opacity-50"
            >
              {taskLabel[type] ?? type}
            </button>
          ))}
        </div>
        {activeTask ? (
          <div className="mb-2 rounded-md border border-accent/20 bg-accent/5 px-3 py-2 text-xs text-accent">
            有任务执行中（{activeTask.currentStep ?? "准备中"} {activeTask.progress}%）...
          </div>
        ) : null}
        {selectionCount > 0 ? (
          <div className="mb-2 rounded-md border border-accent/20 bg-accent/5 px-3 py-2 text-xs text-accent">
            已选中 {selectionCount} 个元素，修改/丰富/添加分支/删除将针对它们
          </div>
        ) : null}
        <form onSubmit={submit} className="flex items-end gap-2">
          <Textarea
            rows={2}
            value={prompt}
            onChange={(event) => setPrompt(event.target.value)}
            placeholder="输入你的需求，回车发送（Shift+Enter 换行）"
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey) {
                event.preventDefault();
                submit(event);
              }
            }}
          />
          <div className="flex shrink-0 flex-col gap-1">
            <Button
              className="h-9 w-9 px-0"
              disabled={submitting || Boolean(activeTask)}
              title="发送"
              type="submit"
            >
              {submitting ? <Loader2 className="h-4 w-4 animate-spin" /> : <Send className="h-4 w-4" />}
            </Button>
            {activeTask ? (
              <GhostButton className="h-9 w-9 px-0" type="button" onClick={() => onAbortTask(activeTask.id)} title="中断">
                <Ban className="h-4 w-4" />
              </GhostButton>
            ) : null}
          </div>
        </form>
        {error ? <p className="mt-2 text-xs text-coral">{error}</p> : null}
      </div>
    </aside>
  );
}

function TaskCard({ task, onAbort }: { task: AiTask; onAbort: (taskId: string) => Promise<void> }) {
  const totalSteps = task.steps.length;
  const runningIndex = task.steps.findIndex((step) => step.status === "RUNNING");
  const currentIndex = runningIndex >= 0
    ? runningIndex + 1
    : Math.min(task.steps.filter((step) => step.status === "DONE").length + 1, Math.max(totalSteps, 1));
  const usage = usageParts(task);

  return (
    <div className="mt-2 rounded-md border border-ink/10 bg-mist p-3">
      <div className="flex items-center justify-between">
        <span className="text-xs font-semibold text-ink">{taskStatusText[task.status] ?? task.status}</span>
        {activeStatuses.has(task.status) && totalSteps > 0 ? (
          <span className="text-[11px] text-accent">第 {currentIndex} / {totalSteps} 步</span>
        ) : null}
        {activeStatuses.has(task.status) ? (
          <button type="button" onClick={() => void onAbort(task.id)} className="text-[11px] text-coral hover:underline">
            中断
          </button>
        ) : null}
      </div>

      <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-white">
        <div className="h-full rounded-full bg-accent transition-all" style={{ width: `${task.progress}%` }} />
      </div>

      {/* 纵向计划列表：序号、标题、状态、说明与每步实际效果 */}
      {totalSteps > 0 ? (
        <ol className="mt-3 space-y-2.5">
          {task.steps.map((step, index) => (
            <li key={step.id} className="flex gap-2">
              <span
                className={`flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[10px] ${stepDotClass(step.status)}`}
              >
                {step.status === "DONE" ? "✓" : step.status === "FAILED" ? "!" : index + 1}
              </span>
              <div className="min-w-0 flex-1">
                <div className="flex items-baseline gap-2">
                  <span
                    className={`text-xs ${
                      step.status === "SKIPPED" || step.status === "ABORTED" ? "text-ink/40" : "text-ink"
                    }`}
                  >
                    {step.title}
                  </span>
                  <span className={stepStatusClass(step.status)}>{stepStatusText[step.status] ?? step.status}</span>
                </div>
                {step.description ? (
                  <p className="mt-0.5 text-[11px] leading-4 text-ink/50">{step.description}</p>
                ) : null}
                {step.workLogs && step.workLogs.length > 0 ? (
                  <ul className="mt-1 space-y-0.5 border-l border-ink/15 pl-2">
                    {step.workLogs.map((logLine, idx) => {
                      const isLatestRunning =
                        step.status === "RUNNING" && idx === step.workLogs!.length - 1;
                      return (
                        <li
                          key={`${step.id}-worklog-${idx}`}
                          className={`break-words text-[11px] leading-4 ${
                            isLatestRunning ? "animate-pulse text-accent" : "text-ink/60"
                          }`}
                        >
                          {logLine}
                        </li>
                      );
                    })}
                  </ul>
                ) : step.status === "RUNNING" && step.message ? (
                  <p className="mt-0.5 animate-pulse text-[11px] leading-4 text-accent">{step.message}</p>
                ) : null}
                {step.status === "DONE" && step.resultMessage ? (
                  <p className="mt-0.5 text-[11px] leading-4 text-accent">{step.resultMessage}</p>
                ) : null}
                {step.status === "FAILED" && step.errorMessage ? (
                  <p className="mt-0.5 text-[11px] leading-4 text-coral">{step.errorMessage}</p>
                ) : null}
                {step.status === "ABORTED" && step.message ? (
                  <p className="mt-0.5 text-[11px] leading-4 text-ink/45">{step.message}</p>
                ) : null}
              </div>
            </li>
          ))}
        </ol>
      ) : null}

      {task.errorMessage ? <p className="mt-2 text-xs text-coral">{task.errorMessage}</p> : null}

      {/* 成本信息：模型调用、token 与分支数，便于用户理解大图任务的消耗 */}
      {usage.length > 0 ? (
        <p className="mt-2 text-[11px] text-ink/45">{usage.join(" · ")}</p>
      ) : null}
    </div>
  );
}

/** 任务成本摘要；没有用量的旧任务不显示 */
function usageParts(task: AiTask): string[] {
  const parts: string[] = [];
  if (task.modelCalls > 0) {
    parts.push(`模型 ${task.modelCalls} 次`);
  }
  if (task.totalTokens > 0) {
    parts.push(`token ${task.totalTokens.toLocaleString("zh-CN")}`);
  }
  if (task.branchCount > 0) {
    parts.push(`分支 ${task.branchCount}`);
  }
  return parts;
}

/** 步骤序号圆点的配色 */
function stepDotClass(status: string): string {
  switch (status) {
    case "DONE":
      return "bg-accent text-white";
    case "RUNNING":
      return "animate-pulse bg-accent/15 text-accent";
    case "FAILED":
      return "bg-coral/15 text-coral";
    case "ABORTED":
      return "bg-ink/10 text-ink/45";
    case "SKIPPED":
      return "bg-ink/5 text-ink/35";
    default:
      return "bg-ink/10 text-ink/40";
  }
}

/** 收起状态下的连接指示灯：已连接为实心主题色，连接中闪烁，其余为灰色 */
function connectionDotClass(connection: string): string {
  switch (connection) {
    case "connected":
      return "bg-accent";
    case "connecting":
      return "animate-pulse bg-amber";
    case "error":
      return "bg-coral";
    default:
      return "bg-ink/25";
  }
}

/** 步骤状态文字的配色 */
function stepStatusClass(status: string): string {
  switch (status) {
    case "DONE":
      return "text-[10px] text-accent";
    case "RUNNING":
      return "text-[10px] font-medium text-accent";
    case "FAILED":
      return "text-[10px] text-coral";
    default:
      return "text-[10px] text-ink/40";
  }
}
