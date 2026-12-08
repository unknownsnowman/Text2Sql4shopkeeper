import type { AgentEvent } from "../types/agent";

const api = (import.meta.env.VITE_API_BASE_URL?.replace(/\/$/, "") ?? "") + "/api/v1";
const queriesUrl = api + "/queries";

export type Session = { oidc: boolean; name?: string; authorized?: boolean; loginUrl?: string; csrfHeader?: string; csrfToken?: string };
export type HistoryEntry = { queryId: string; query: string; createdAt: string; status: string };

async function getJson<T>(url: string): Promise<T> {
  const response = await fetch(url, { cache: "no-store" });
  if (!response.ok) throw new Error(`读取失败（HTTP ${response.status}）`);
  return await response.json() as T;
}

export const getSession = () => getJson<Session>(api + "/session");
export const getHistory = () => getJson<HistoryEntry[]>(queriesUrl);
export const getQuery = (id: string) => getJson<{
  events: AgentEvent[];
  status: string;
  usage?: AgentEvent["usage"];
}>(`${queriesUrl}/${id}`);

async function postHeaders() {
  const session = await getSession();
  return {
    "Content-Type": "application/json",
    ...(session.csrfHeader && session.csrfToken ? { [session.csrfHeader]: session.csrfToken } : {}),
  };
}

export async function signOut() {
  const response = await fetch("/logout", { method: "POST", headers: await postHeaders() });
  if (!response.ok) throw new Error(`退出失败（HTTP ${response.status}）`);
}

type QueryOptions = {
  signal: AbortSignal;
  onQueryId: (id: string) => void;
  onEvent: (event: AgentEvent) => void;
  clarification?: { queryId: string; option: string };
};

export async function streamQuery(query: string, options: QueryOptions) {
  const { signal, clarification } = options;
  signal.throwIfAborted();
  const url = clarification ? `${queriesUrl}/${clarification.queryId}/clarify` : queriesUrl;
  const response = await fetch(url, {
    method: "POST",
    headers: await postHeaders(),
    body: JSON.stringify(clarification ? { option: clarification.option } : { query }),
  });
  if (!response.ok) throw new Error(`提交失败（HTTP ${response.status}）`);

  const { queryId } = (await response.json()) as { queryId: string };
  options.onQueryId(queryId);
  await resumeQuery(queryId, 0, signal, options.onEvent);
}

export async function resumeQuery(
  queryId: string, after: number, signal: AbortSignal, onEvent: (event: AgentEvent) => void,
) {
  let cursor = after ? String(after) : "";
  try {
    for (let attempt = 0; attempt < 3; attempt++) {
      signal.throwIfAborted();
      try {
        const stream = await fetch(`${queriesUrl}/${queryId}/events`, {
          headers: {
            Accept: "text/event-stream",
            ...(cursor ? { "Last-Event-ID": cursor } : {}),
          },
          signal,
        });
        if (!stream.ok || !stream.body) {
          throw new Error(`无法订阅查询（HTTP ${stream.status}）`);
        }
        const finished = await readEvents(stream.body, (id, event) => {
          cursor = id;
          onEvent(event);
        });
        if (finished) return;
      } catch (error) {
        if (signal.aborted || attempt === 2) throw error;
      }
    }
    throw new Error("查询连接已中断。");
  } finally {
    if (signal.aborted) {
      const cancelled = await fetch(`${queriesUrl}/${queryId}/cancel`, {
        method: "POST", headers: await postHeaders(),
      });
      if (!cancelled.ok) throw new Error(`取消请求失败（HTTP ${cancelled.status}）`);
    }
  }
}

async function readEvents(
  body: ReadableStream<Uint8Array>,
  onEvent: (id: string, event: AgentEvent) => void,
) {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) return false;
      buffer += decoder.decode(value, { stream: true });
      const frames = buffer.split(/\r?\n\r?\n/);
      buffer = frames.pop() ?? "";
      for (const frame of frames) {
        const lines = frame.split(/\r?\n/);
        const id = lines.find((line) => line.startsWith("id:"))?.slice(3).trim();
        const payload = lines.filter((line) => line.startsWith("data:"))
          .map((line) => line.slice(5).trimStart()).join("\n");
        if (!id || !payload) continue;
        const event = JSON.parse(payload) as AgentEvent;
        onEvent(id, event);
        if (event.type !== "progress") return true;
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
