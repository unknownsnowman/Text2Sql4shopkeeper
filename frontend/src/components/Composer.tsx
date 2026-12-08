/**
 * 聊天输入区组件
 * 处理问题输入、发送和停止当前流式请求
 */
import { ArrowUp, Square } from "lucide-react";
import { FormEvent, KeyboardEvent, useLayoutEffect, useRef } from "react";
import { cn } from "../lib/format";

type ComposerProps = {
    value: string;
    disabled: boolean;
    isStreaming: boolean;
    onChange: (value: string) => void;
    onSubmit: () => void;
    onStop: () => void;
};

export function Composer({
    value,
    disabled,
    isStreaming,
    onChange,
    onSubmit,
    onStop,
}: ComposerProps) {
    const textareaRef = useRef<HTMLTextAreaElement | null>(null);

    useLayoutEffect(() => {
        const textarea = textareaRef.current;
        if (!textarea) return;
        textarea.style.height = "auto";
        textarea.style.height = `${textarea.scrollHeight}px`;
    }, [value]);

    const submit = (event: FormEvent) => {
        event.preventDefault();
        if (!disabled) onSubmit();
    };

    const onKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
        if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
            event.preventDefault();
            if (!disabled) onSubmit();
        }
    };

    return (
        <form onSubmit={submit} className="workspace-column composer shrink-0 pt-2">
            <div className="rounded-[20px] border border-slate-200 bg-white p-2.5 shadow-[0_3px_20px_rgba(15,23,42,0.06)] transition focus-within:border-accent/50 focus-within:ring-2 focus-within:ring-accent/10">
                <textarea
                    ref={textareaRef}
                    id="query-input"
                    aria-label="电商数据问题"
                    value={value}
                    onChange={(event) => onChange(event.target.value)}
                    onKeyDown={onKeyDown}
                    rows={1}
                    placeholder="输入你的电商数据问题…"
                    className="block max-h-32 min-h-10 w-full resize-none bg-transparent px-2 py-2 text-[15px] leading-6 outline-none placeholder:text-slate-500"
                />
                <div className="flex min-h-9 items-center justify-between gap-2 pl-2">
                    <span role="status" className="text-xs text-slate-500">
                        {isStreaming ? "正在查询" : <span className="hidden sm:inline">Enter 发送 · Shift + Enter 换行</span>}
                    </span>
                    <button
                        type={isStreaming ? "button" : "submit"}
                        onClick={isStreaming ? onStop : undefined}
                        disabled={!isStreaming && disabled}
                        className={cn(
                            "grid size-9 shrink-0 place-items-center rounded-xl transition",
                            isStreaming
                                ? "bg-slate-800 text-white hover:bg-slate-700"
                                : "bg-accent text-white hover:bg-accent/90 disabled:cursor-not-allowed disabled:bg-slate-100 disabled:text-slate-400",
                        )}
                        title={isStreaming ? "停止" : "发送"}
                        aria-label={isStreaming ? "停止" : "发送"}
                    >
                        {isStreaming ? (
                            <Square
                                className="h-4 w-4 fill-current"
                                aria-hidden="true"
                            />
                        ) : (
                            <ArrowUp className="h-5 w-5" aria-hidden="true" />
                        )}
                    </button>
                </div>
            </div>
        </form>
    );
}
