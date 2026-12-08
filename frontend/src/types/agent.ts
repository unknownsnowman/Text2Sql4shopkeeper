/**
 * 智能体类型定义
 * 定义问数智能体前端使用的 SSE 事件、流程步骤和聊天消息类型
 */
export type ProgressStatus = "running" | "success" | "error";

/** 多查询拆分时的归属标记：query_index=第几个子查询（0 起），query_total=总数 */
export type QueryTag = {
  query_index?: number;
  query_total?: number;
  query_text?: string;
};

export type ProgressEvent = QueryTag & {
  type: "progress";
  step: string;
  status: ProgressStatus;
};

export type ResultEvent = QueryTag & {
  type: "result";
  data: unknown;
  semanticVersion: string;
  regions: string[];
};

export type SummaryEvent = QueryTag & {
  type: "summary";
  /** 结果含义解读 */
  result_summary: string;
  /** SQL 逻辑解释 */
  sql_explanation: string;
  /** 指标口径说明 */
  metric_definition: string;
};

export type ErrorEvent = QueryTag & {
  type: "error";
  message: string;
};

export type UsageSummary = {
  available: boolean;
  inputTokens?: number;
  outputTokens?: number;
  knownCalls?: number;
  unknownCalls?: number;
  cacheReportedCalls?: number;
  promptCacheHitRate?: number | null;
  embeddingCacheHitRate?: number | null;
};

export type AgentEvent = (ProgressEvent | ResultEvent | ErrorEvent | {
  type: "needs_clarification" | "unsupported" | "cancelled";
  message: string;
  options?: string[];
}) & { usage?: UsageSummary };

export type StepState = {
  step: string;
  status: ProgressStatus;
  updatedAt: number;
};

export type ChatMessage = {
  id: string;
  role: "user" | "assistant";
  content: string;
  createdAt: number;
  status?: "streaming" | "done" | "error";
  steps?: StepState[];
  result?: unknown;
  summary?: SummaryEvent;
  error?: string;
  queryId?: string;
  options?: string[];
  resultScope?: string;
  usage?: UsageSummary;
};
