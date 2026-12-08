/**
 * 聊天消息气泡组件
 * 组合展示用户问题、智能体回复、执行流程和结果表格
 */
import { BarChart3, Check, Copy } from "lucide-react";
import { useState } from "react";
import { ResultTable } from "./ResultTable";
import { SummarySection } from "./SummarySection";
import { StepRail } from "./StepRail";
import { cn, formatTime, toClipboardText } from "../lib/format";
import type { ChatMessage } from "../types/agent";

export function MessageBubble({ message, onClarify }: {
  message: ChatMessage;
  onClarify?: (option: string) => void;
}) {
  const isUser = message.role === "user";
  const [copyStatus, setCopyStatus] = useState<"idle" | "copied" | "error">("idle");

  const copy = async () => {
    const text = message.result === undefined ? message.content : toClipboardText(message.result);
    try {
      await navigator.clipboard.writeText(text);
      setCopyStatus("copied");
    } catch {
      setCopyStatus("error");
    }
  };

  if (isUser) {
    return (
      <article aria-label="你的问题" className="self-end min-w-0 max-w-[90%] sm:max-w-[78%]">
        <p className="whitespace-pre-wrap break-words rounded-2xl rounded-br-md bg-[#eef1ff] px-4 py-3 text-[15px] leading-7 text-[#263663]">
          {message.content}
        </p>
        <p className="mt-1.5 text-right text-xs text-slate-500">{formatTime(message.createdAt)}</p>
      </article>
    );
  }

  return (
    <article aria-label="问数结果" className="min-w-0">
      <div className="mb-2.5 flex items-center gap-2 text-sm font-semibold">
        <span className="grid size-7 place-items-center rounded-lg bg-accent/10 text-accent">
          <BarChart3 className="size-4" aria-hidden="true" />
        </span>
        问数助手
      </div>
      <p className="whitespace-pre-wrap break-words text-[15px] leading-7">{message.content}</p>

      {message.error && (
        <div className="mt-3 break-words rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-800">
          {message.error}
        </div>
      )}

      <StepRail steps={message.steps} />
      {message.result !== undefined && <ResultTable data={message.result} />}
      {message.resultScope && <p className="mt-2 text-xs text-slate-600">{message.resultScope}</p>}
      {message.usage?.available && (
        <p className="mt-2 text-xs leading-5 text-slate-600">
          输入 {message.usage.inputTokens ?? 0} Token · 输出 {message.usage.outputTokens ?? 0} Token
          {!!message.usage.unknownCalls && ` · ${message.usage.unknownCalls} 次用量未知`}
          {` · 提示缓存 ${formatHitRate(message.usage.promptCacheHitRate)}`}
          {`（${message.usage.cacheReportedCalls ?? 0}/${(message.usage.knownCalls ?? 0) + (message.usage.unknownCalls ?? 0)} 次提供）`}
          {` · 向量缓存 ${formatHitRate(message.usage.embeddingCacheHitRate)}`}
        </p>
      )}
      {onClarify && message.options?.length ? (
        <div className="mt-3 flex flex-wrap gap-2">
          {message.options.map((option) => (
            <button
              key={option}
              type="button"
              className="rounded-lg border border-slate-200 px-3 py-2 text-sm text-accent hover:border-accent/30 hover:bg-accent/5"
              onClick={() => onClarify(option)}
            >
              {option}
            </button>
          ))}
        </div>
      ) : null}
      {message.summary && <SummarySection summary={message.summary} />}
      <div className="mt-2 flex items-center gap-2 text-xs text-slate-500">
        {formatTime(message.createdAt)}
        {message.status !== "streaming" && (
          <button
            type="button"
            onClick={copy}
            className={cn("grid size-8 place-items-center rounded-md hover:bg-slate-100", copyStatus === "copied" && "text-emerald-700")}
            title={copyStatus === "copied" ? "已复制" : "复制结果"}
            aria-label="复制结果"
          >
            {copyStatus === "copied"
              ? <Check className="size-3.5" aria-hidden="true" />
              : <Copy className="size-3.5" aria-hidden="true" />}
          </button>
        )}
        <span role="status">
          {copyStatus === "copied" ? "已复制" : copyStatus === "error" ? "复制失败" : ""}
        </span>
      </div>
    </article>
  );
}

function formatHitRate(rate: number | null | undefined) {
  return rate == null ? "暂无数据" : new Intl.NumberFormat("zh-CN", {
    style: "percent", maximumFractionDigits: 1,
  }).format(rate);
}
