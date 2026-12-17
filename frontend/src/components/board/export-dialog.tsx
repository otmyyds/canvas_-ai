"use client";

import { useEffect, useState } from "react";
import { Download, Loader2 } from "lucide-react";
import { Button, GhostButton } from "@/components/ui";
import { Dialog } from "@/components/dialog";

export type ExportFormat = "png" | "svg" | "markdown";
export type ExportScope = "all" | "selection";

type ExportDialogProps = {
  open: boolean;
  hasSelection: boolean;
  exporting: boolean;
  onClose: () => void;
  onExport: (options: { format: ExportFormat; scope: ExportScope; transparent: boolean }) => void | Promise<void>;
};

/**
 * 统一视觉导出弹窗：PNG/SVG/Markdown 共用一套范围选项。
 * 项目 JSON 导入导出会在后续阶段单独加入，不复用这里的视觉导出逻辑。
 */
export function ExportDialog({ open, hasSelection, exporting, onClose, onExport }: ExportDialogProps) {
  const [format, setFormat] = useState<ExportFormat>("png");
  const [scope, setScope] = useState<ExportScope>("all");
  const [transparent, setTransparent] = useState(false);

  useEffect(() => {
    if (!open) {
      return;
    }
    setFormat("png");
    setScope("all");
    setTransparent(false);
  }, [open]);

  const isMarkdown = format === "markdown";

  return (
    <Dialog
      open={open}
      title="导出画布"
      description="PNG / SVG 导出当前视觉画面，Markdown 导出结构化节点的标题大纲。"
      closeDisabled={exporting}
      onClose={onClose}
      icon={
        <span className="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-accent/10 text-accent">
          <Download className="h-5 w-5" />
        </span>
      }
      footer={
        <>
          <GhostButton onClick={onClose} disabled={exporting}>
            取消
          </GhostButton>
          <Button
            onClick={() => onExport({ format, scope, transparent: isMarkdown ? false : transparent })}
            disabled={exporting}
          >
            {exporting ? <Loader2 className="h-4 w-4 animate-spin" /> : <Download className="h-4 w-4" />}
            导出
          </Button>
        </>
      }
    >
      <div className="mt-4 space-y-4">
        <div>
          <p className="mb-1.5 text-xs font-medium text-ink/60">格式</p>
          <div className="grid grid-cols-3 gap-1.5">
            {(["png", "svg", "markdown"] as const).map((item) => (
              <button
                key={item}
                type="button"
                onClick={() => setFormat(item)}
                className={`rounded-lg border px-2 py-1.5 text-xs transition ${
                  format === item
                    ? "border-accent/40 bg-accent/10 font-medium text-accent"
                    : "border-ink/10 text-ink/70 hover:border-accent/30 hover:bg-accent/5"
                }`}
              >
                {item === "markdown" ? "Markdown" : item.toUpperCase()}
              </button>
            ))}
          </div>
        </div>

        <div>
          <p className="mb-1.5 text-xs font-medium text-ink/60">范围</p>
          <div className="grid grid-cols-2 gap-1.5">
            <button
              type="button"
              onClick={() => setScope("all")}
              className={`rounded-lg border px-2 py-1.5 text-xs transition ${
                scope === "all"
                  ? "border-accent/40 bg-accent/10 font-medium text-accent"
                  : "border-ink/10 text-ink/70 hover:border-accent/30 hover:bg-accent/5"
              }`}
            >
              整张画布
            </button>
            <button
              type="button"
              disabled={!hasSelection}
              onClick={() => setScope("selection")}
              className={`rounded-lg border px-2 py-1.5 text-xs transition disabled:cursor-not-allowed disabled:opacity-40 ${
                scope === "selection"
                  ? "border-accent/40 bg-accent/10 font-medium text-accent"
                  : "border-ink/10 text-ink/70 hover:border-accent/30 hover:bg-accent/5"
              }`}
            >
              选中元素
            </button>
          </div>
          {!hasSelection ? <p className="mt-1 text-[11px] text-ink/40">当前没有选中元素，只能导出整张画布。</p> : null}
        </div>

        {!isMarkdown ? (
          <label className="flex cursor-pointer items-center gap-2 text-xs text-ink/70">
            <input
              type="checkbox"
              checked={transparent}
              onChange={(event) => setTransparent(event.target.checked)}
              className="h-4 w-4 accent-accent"
            />
            透明背景
          </label>
        ) : (
          <p className="text-[11px] leading-5 text-ink/45">
            Markdown 只导出结构化节点；自由图形、连线样式和图片不会转成 Markdown。
          </p>
        )}
      </div>
    </Dialog>
  );
}
