"use client";

import { useEffect, useRef, useState } from "react";
import { Loader2, Upload } from "lucide-react";
import { Button, GhostButton, Input, Label } from "@/components/ui";
import { Dialog } from "@/components/dialog";
import { parseProjectFilePreview, readProjectFileText, type ProjectFilePreview } from "@/lib/project-file";

type ImportProjectDialogProps = {
  open: boolean;
  mode: "new" | "overwrite";
  /** 覆盖模式下当前画布 revision，用于提示旧版本文件 */
  currentRevision?: number;
  /** 覆盖模式下当前画布 id，用于判断是否同一画布导出的旧文件 */
  currentBoardId?: string;
  /** 禁止确认（例如 AI 任务运行中） */
  confirmDisabled?: boolean;
  disabledHint?: string;
  onClose: () => void;
  onConfirm: (payload: { text: string; preview: ProjectFilePreview; title?: string }) => Promise<void>;
};

/**
 * 项目文件导入确认弹窗：
 * - new：工作台创建画布入口，明确提示将创建新画布
 * - overwrite：画布工具栏入口，明确提示覆盖当前画布且不可撤销
 */
export function ImportProjectDialog({
  open,
  mode,
  currentRevision,
  currentBoardId,
  confirmDisabled = false,
  disabledHint,
  onClose,
  onConfirm
}: ImportProjectDialogProps) {
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [fileName, setFileName] = useState("");
  const [text, setText] = useState("");
  const [preview, setPreview] = useState<ProjectFilePreview>();
  const [title, setTitle] = useState("");
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!open) {
      return;
    }
    setFileName("");
    setText("");
    setPreview(undefined);
    setTitle("");
    setError(undefined);
    setBusy(false);
  }, [open]);

  async function chooseFile(file: File | undefined) {
    if (!file) {
      return;
    }
    setError(undefined);
    try {
      const content = await readProjectFileText(file);
      const parsed = parseProjectFilePreview(content);
      setFileName(file.name);
      setText(content);
      setPreview(parsed);
      setTitle(parsed.title);
    } catch (err) {
      setFileName("");
      setText("");
      setPreview(undefined);
      setError(err instanceof Error ? err.message : "读取项目文件失败");
    }
  }

  const isOverwrite = mode === "overwrite";
  const oldFile = isOverwrite
    && preview?.sourceRevision != null
    && currentRevision != null
    && preview.sourceRevision < currentRevision
    && (!preview.sourceBoardId || preview.sourceBoardId === currentBoardId);

  async function submit() {
    if (!preview || !text || busy || confirmDisabled) {
      return;
    }
    setBusy(true);
    setError(undefined);
    try {
      await onConfirm({
        text,
        preview,
        title: isOverwrite ? undefined : title.trim() || preview.title
      });
    } catch (err) {
      setError(err instanceof Error ? err.message : "导入项目失败");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Dialog
      open={open}
      title={isOverwrite ? "导入项目并覆盖当前画布" : "导入项目为新画布"}
      description={isOverwrite
        ? "选择一个 .doccanvas.json 项目文件，确认后将替换当前画布内容。"
        : "选择一个 .doccanvas.json 项目文件，导入后会创建一张新画布。"}
      closeDisabled={busy}
      onClose={onClose}
      icon={
        <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-accent/10 text-accent">
          <Upload className="h-5 w-5" />
        </span>
      }
      footer={
        <>
          <GhostButton onClick={onClose} disabled={busy}>
            取消
          </GhostButton>
          <Button
            onClick={() => void submit()}
            disabled={!preview || busy || confirmDisabled}
            className={isOverwrite ? "!bg-coral hover:!bg-coral/90" : undefined}
          >
            {busy ? <Loader2 className="h-4 w-4 animate-spin" /> : <Upload className="h-4 w-4" />}
            {isOverwrite ? "覆盖导入" : "导入并创建新画布"}
          </Button>
        </>
      }
    >
      <div className="mt-4 space-y-4">
        <div className="rounded-lg border border-accent/20 bg-accent/5 p-3 text-xs leading-5 text-ink/70">
          {isOverwrite ? (
            <div className="space-y-1">
              <p className="font-medium text-coral">将覆盖当前画布全部节点、连线、自由元素、图片和布局。</p>
              <p>当前内容将被替换，且无法撤销；建议先导出当前画布作为备份。</p>
              <p>覆盖后保留当前画布 ID 和标题，封面会清除并按新内容重新生成。</p>
            </div>
          ) : (
            <p>导入后将创建新画布，不会覆盖任何现有画布。</p>
          )}
        </div>

        <div>
          <input
            ref={fileInputRef}
            type="file"
            accept=".json,.doccanvas.json,application/json"
            className="hidden"
            onChange={(event) => {
              const file = event.target.files?.[0];
              void chooseFile(file);
              event.target.value = "";
            }}
          />
          <div className="flex items-center gap-2">
            <GhostButton onClick={() => fileInputRef.current?.click()} disabled={busy}>
              {fileName ? "重新选择文件" : "选择项目文件"}
            </GhostButton>
            <span className="min-w-0 truncate text-xs text-ink/55">{fileName || "尚未选择 .doccanvas.json"}</span>
          </div>
        </div>

        {preview ? (
          <div className="space-y-3 rounded-lg border border-ink/10 p-3">
            <div className="grid grid-cols-2 gap-x-4 gap-y-1 text-xs text-ink/65">
              <span>标题：{preview.title}</span>
              <span>布局：{preview.layoutStyle === "LOGIC" ? "逻辑图" : "树形图"}</span>
              <span>节点：{preview.shapeCount}</span>
              <span>连线：{preview.edgeCount}</span>
              <span>图片：{preview.imageCount}</span>
              {preview.sourceRevision != null ? <span>源版本：r{preview.sourceRevision}</span> : null}
              {preview.exportedAt ? (
                <span className="col-span-2">导出时间：{new Date(preview.exportedAt).toLocaleString("zh-CN")}</span>
              ) : null}
            </div>
            {!isOverwrite ? (
              <div>
                <Label htmlFor="import-board-title">新画布标题</Label>
                <Input
                  id="import-board-title"
                  value={title}
                  maxLength={80}
                  disabled={busy}
                  onChange={(event) => setTitle(event.target.value)}
                  placeholder="画布标题"
                />
              </div>
            ) : null}
            {oldFile ? (
              <p className="rounded-md bg-coral/10 px-2.5 py-2 text-xs font-medium text-coral">
                文件导出自旧版本，当前画布有更多修改；继续导入将整体替换当前内容。
              </p>
            ) : null}
          </div>
        ) : null}

        {confirmDisabled && disabledHint ? (
          <p className="text-xs text-coral">{disabledHint}</p>
        ) : null}
        {error ? <p className="text-xs text-coral">{error}</p> : null}
      </div>
    </Dialog>
  );
}
