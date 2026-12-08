/**
 * 前端应用主组件
 * 负责聊天会话状态、SSE 事件消费和整体页面布局
 */
import {
  BarChart3,
  ChevronRight,
  Clock3,
  LogOut,
  MessageSquare,
  Plus,
  X,
} from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { Composer } from "./components/Composer";
import { EmptyState } from "./components/EmptyState";
import { MessageBubble } from "./components/MessageBubble";
import { getHistory, getQuery, getSession, resumeQuery, signOut, streamQuery } from "./lib/agentApi";
import type { HistoryEntry, Session } from "./lib/agentApi";
import { cn, summarizeResult } from "./lib/format";
import type { AgentEvent, ChatMessage, StepState } from "./types/agent";

const examples = [
  "统计 2025 年第一季度各大区的 GMV，并按 GMV 从高到低排序",
  "统计 2025 年 3 月各商品品类的销量和销售额",
  "查询华东地区 2025 年第一季度销售额最高的前 5 个商品",
  "按会员等级统计 2025 年第一季度的订单数和销售额",
];

function makeId() {
  return crypto.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

function upsertStep(steps: StepState[] = [], event: Extract<AgentEvent, { type: "progress" }>) {
  const next = steps.filter((item) => item.step !== event.step);
  next.push({
    step: event.step,
    status: event.status,
    updatedAt: Date.now(),
  });
  return next;
}

function applyEvent(message: ChatMessage, event: AgentEvent): ChatMessage {
  if (event.type === "progress") return {
    ...message,
    content: event.status === "running" ? `正在执行：${event.step}` : message.content,
    steps: upsertStep(message.steps, event),
  };
  if (event.type === "result") return {
    ...message, status: "done", content: summarizeResult(event.data), result: event.data, usage: event.usage,
    resultScope: `授权地区：${event.regions.join("、")} · 指标版本：${event.semanticVersion}`,
  };
  if (event.type === "error") return {
    ...message, status: "error", content: "这次查询没有成功。", error: event.message, usage: event.usage,
  };
  return {
    ...message, status: "done", content: event.message, usage: event.usage,
    options: event.type === "needs_clarification" ? event.options : undefined,
  };
}

export default function App() {
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [draft, setDraft] = useState("");
  const [activeController, setActiveController] = useState<AbortController | null>(null);
  const [session, setSession] = useState<Session>();
  const [history, setHistory] = useState<HistoryEntry[] | null>(null);
  const [historyError, setHistoryError] = useState("");
  const [historyOpen, setHistoryOpen] = useState(false);
  const [notice, setNotice] = useState("");
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const historyToggleRef = useRef<HTMLButtonElement | null>(null);

  const isStreaming = Boolean(activeController);
  const loginRequired = session?.oidc && !session.name;
  const accessDenied = session?.authorized === false;
  const canSubmit = draft.trim().length > 0 && !isStreaming && !loginRequired && !accessDenied;

  const currentQueryId = messages[messages.length - 1]?.queryId;

  useEffect(() => {
    scrollRef.current?.scrollTo({
      top: scrollRef.current.scrollHeight,
      behavior: "smooth",
    });
  }, [messages]);

  useEffect(() => {
    void getSession().then(setSession).catch((error: Error) => setNotice(error.message));
  }, []);

  useEffect(() => {
    if (!session || loginRequired || accessDenied || isStreaming) return;
    let ignore = false;
    void getHistory()
      .then((entries) => {
        if (ignore) return;
        setHistory(entries);
        setHistoryError("");
      })
      .catch((error: Error) => {
        if (!ignore) setHistoryError(error.message);
      });
    return () => { ignore = true; };
  }, [session, loginRequired, accessDenied, isStreaming]);

  const openHistory = async (entry: HistoryEntry) => {
    if (isStreaming) return;
    const controller = new AbortController();
    setActiveController(controller);
    setNotice("");
    try {
      const snapshot = await getQuery(entry.queryId);
      const createdAt = Date.parse(entry.createdAt);
      const saved = snapshot.events.reduce(applyEvent, {
        id: entry.queryId, queryId: entry.queryId, role: "assistant", content: "查询已排队。",
        createdAt, status: "streaming",
      } as ChatMessage);
      setMessages([
        { id: makeId(), role: "user", content: entry.query, createdAt },
        { ...saved, usage: snapshot.usage ?? saved.usage },
      ]);
      if (historyOpen) historyToggleRef.current?.focus();
      setHistoryOpen(false);
      if (["queued", "running", "cancelling"].includes(snapshot.status)) {
        await resumeQuery(entry.queryId, snapshot.events.length, controller.signal, (event) =>
          setMessages((current) => current.map((message) =>
            message.id === entry.queryId ? applyEvent(message, event) : message,
          )));
      }
    } catch (error) {
      if (controller.signal.aborted) {
        setMessages((current) => current.map((message) => message.id === entry.queryId
          ? { ...message, status: "done", content: "已请求取消查询。" } : message));
      } else {
        setNotice(error instanceof Error ? error.message : String(error));
      }
    } finally {
      setActiveController(null);
    }
  };

  const startQuery = async (rawQuery = draft, clarification?: { queryId: string; option: string }) => {
    const query = rawQuery.trim();
    if (!query || isStreaming || loginRequired || accessDenied) return;

    const userMessage: ChatMessage = {
      id: makeId(),
      role: "user",
      content: query,
      createdAt: Date.now(),
    };

    const assistantId = makeId();
    const assistantMessage: ChatMessage = {
      id: assistantId,
      role: "assistant",
      content: "正在连接问数智能体...",
      createdAt: Date.now(),
      status: "streaming",
      steps: [],
    };

    const controller = new AbortController();
    setActiveController(controller);
    setDraft("");
    setMessages((current) => [...current, userMessage, assistantMessage]);

    const onEvent = (event: AgentEvent) => {
      setMessages((current) =>
        current.map((message) => message.id === assistantId ? applyEvent(message, event) : message),
      );
    };

    try {
      await streamQuery(query, {
        signal: controller.signal,
        clarification,
        onEvent,
        onQueryId: (queryId) => setMessages((current) => current.map((message) =>
          message.id === assistantId ? { ...message, queryId } : message,
        )),
      });
    } catch (error) {
      const isAbort = error instanceof DOMException && error.name === "AbortError";
      setMessages((current) =>
        current.map((message) =>
          message.id === assistantId
            ? {
                ...message,
                status: isAbort ? "done" : "error",
                content: isAbort ? "已请求取消查询。" : "问数请求未完成。",
                error: isAbort ? undefined : error instanceof Error ? error.message : String(error),
              }
            : message,
        ),
      );
    } finally {
      setActiveController(null);
    }
  };

  const stopQuery = () => {
    activeController?.abort();
  };

  const clearConversation = () => {
    if (isStreaming) return;
    setMessages([]);
    setDraft("");
    setNotice("");
    setHistoryOpen(false);
    document.getElementById("query-input")?.focus();
  };

  return (
    <div className="relative grid h-dvh overflow-hidden bg-white md:grid-cols-[250px_minmax(0,1fr)] xl:grid-cols-[278px_minmax(0,1fr)]">
      <aside
        id="query-history"
        aria-label="查询历史"
        onKeyDown={(event) => {
          if (event.key === "Escape" && historyOpen) {
            setHistoryOpen(false);
            historyToggleRef.current?.focus();
          }
        }}
        className={cn(
          "min-h-0 flex-col border-slate-200 bg-[#f6f7fa] md:static md:flex md:border-r",
          historyOpen
            ? "absolute inset-x-0 top-14 z-20 flex max-h-[65dvh] border-b shadow-lg md:max-h-none md:border-b-0 md:shadow-none"
            : "hidden",
        )}
      >
        <div className="hidden items-center gap-3 px-5 pb-5 pt-6 md:flex">
          <div className="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-white">
            <BarChart3 className="size-[19px]" aria-hidden="true" />
          </div>
          <span className="text-[17px] font-semibold">电商问数</span>
        </div>

        <div className="px-4 pb-4 pt-4 md:pt-0">
          <button
            type="button"
            onClick={clearConversation}
            disabled={isStreaming}
            className="flex min-h-10 w-full items-center gap-2.5 rounded-xl border border-slate-200 bg-white px-3 text-sm font-medium shadow-sm transition hover:border-accent/30 hover:bg-accent/5 disabled:opacity-50"
          >
            <Plus className="size-4 text-accent" aria-hidden="true" />
            新查询
          </button>
        </div>

        <div className="min-h-0 flex-1 overflow-y-auto px-3 pb-5">
          <h2 className="flex items-center gap-2 px-2.5 pb-2 text-xs font-medium text-slate-500">
            <Clock3 className="size-3.5" aria-hidden="true" />
            查询历史
          </h2>
          {loginRequired || accessDenied ? (
            <p className="px-2.5 py-2 text-sm text-slate-500">
              {accessDenied ? "当前账号没有问数权限。" : "登录后可查看历史查询。"}
            </p>
          ) : (
            <>
              {historyError && <p role="status" className="break-words px-2.5 py-2 text-xs text-red-700">{historyError}</p>}
              {history === null && session && !historyError && (
                <p className="px-2.5 py-2 text-sm text-slate-500">正在加载历史…</p>
              )}
              {history?.length === 0 && <p className="px-2.5 py-2 text-sm text-slate-500">暂无查询记录</p>}
              <ul className="space-y-0.5">
                {history?.map((entry) => (
                  <li key={entry.queryId}>
                    <button
                      type="button"
                      disabled={isStreaming}
                      onClick={() => void openHistory(entry)}
                      aria-current={entry.queryId === currentQueryId ? "true" : undefined}
                      title={entry.query}
                      className={cn(
                        "flex min-h-9 w-full items-center gap-2 rounded-lg px-2.5 py-2 text-left text-sm transition disabled:opacity-60",
                        entry.queryId === currentQueryId
                          ? "bg-accent/10 font-medium text-accent"
                          : "text-slate-600 hover:bg-slate-200/65 hover:text-slate-900",
                      )}
                    >
                      <MessageSquare className="size-3.5 shrink-0 opacity-60" aria-hidden="true" />
                      <span className="truncate">{entry.query}</span>
                    </button>
                  </li>
                ))}
              </ul>
            </>
          )}
        </div>
      </aside>

      <main className="flex min-h-0 min-w-0 flex-col">
        <header className="flex h-14 shrink-0 items-center justify-between gap-3 border-b border-slate-200/80 px-4 sm:px-6">
          <div className="flex min-w-0 items-center gap-2 text-sm">
            <BarChart3 className="size-4 shrink-0 text-accent md:hidden" aria-hidden="true" />
            <span className="shrink-0 font-medium md:hidden">电商问数</span>
            <span className="hidden shrink-0 text-slate-500 md:inline">分析工作台</span>
            <ChevronRight className="hidden size-3.5 shrink-0 text-slate-400 md:block" aria-hidden="true" />
            <span className="hidden truncate font-medium md:inline" title={messages[0]?.content}>
              {messages[0]?.content ?? "新查询"}
            </span>
          </div>
          <div className="flex shrink-0 items-center gap-2 text-sm">
            <button
              ref={historyToggleRef}
              type="button"
              aria-controls="query-history"
              aria-expanded={historyOpen}
              onClick={() => setHistoryOpen((open) => !open)}
              className="flex min-h-9 items-center gap-1.5 rounded-lg px-2 text-slate-600 hover:bg-slate-100 md:hidden"
            >
              {historyOpen ? <X className="size-4" aria-hidden="true" /> : <Clock3 className="size-4" aria-hidden="true" />}
              {historyOpen ? "关闭历史" : "查询历史"}
            </button>
            {loginRequired && <a href={session?.loginUrl} className="rounded-lg px-2.5 py-2 font-medium text-accent hover:bg-accent/5">登录</a>}
            {session?.name && (
              <button type="button" title={"退出登录 · " + session.name} onClick={() => void signOut()
                .then(() => window.location.assign("/"))
                .catch((error: Error) => setNotice(error.message))}
                className="inline-flex min-h-9 items-center gap-1.5 rounded-lg px-2 text-slate-600 hover:bg-slate-100">
                <LogOut className="size-4" aria-hidden="true" />
                退出登录
              </button>
            )}
          </div>
        </header>
        {(notice || accessDenied) && (
          <div className="workspace-column pt-3">
            {notice && <p role="status" className="break-words rounded-lg bg-red-50 px-3 py-2 text-sm text-red-800">{notice}</p>}
            {accessDenied && <p role="status" className="rounded-lg bg-amber-50 px-3 py-2 text-sm text-amber-900">当前账号没有问数权限。</p>}
          </div>
        )}

        <div ref={scrollRef} className="min-h-0 flex-1 overflow-y-auto overscroll-contain">
          {messages.length === 0 ? (
            <EmptyState examples={examples} onUseExample={(example) => {
              setDraft(example);
              document.getElementById("query-input")?.focus();
            }} />
          ) : (
            <div className="workspace-column flex flex-col gap-8 py-7 sm:py-10">
              {messages.map((message) => (
                <MessageBubble
                  key={message.id}
                  message={message}
                  onClarify={message.queryId && !isStreaming ? (option) =>
                    void startQuery(option, { queryId: message.queryId!, option }) : undefined}
                />
              ))}
            </div>
          )}
        </div>

        <Composer
          value={draft}
          disabled={!canSubmit}
          isStreaming={isStreaming}
          onChange={setDraft}
          onSubmit={() => startQuery()}
          onStop={stopQuery}
        />
      </main>
    </div>
  );
}
