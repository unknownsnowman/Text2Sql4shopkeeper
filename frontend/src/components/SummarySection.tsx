/**
 * 查询解释组件
 * 展示结果含义 SQL 逻辑和指标口径三段解释内容
 */
import { BookOpen, Lightbulb, Sigma } from "lucide-react";
import type { SummaryEvent } from "../types/agent";

const sections = [
  {
    key: "result_summary" as const,
    icon: Lightbulb,
    title: "结果含义",
  },
  {
    key: "sql_explanation" as const,
    icon: Sigma,
    title: "SQL 解释",
  },
  {
    key: "metric_definition" as const,
    icon: BookOpen,
    title: "指标口径",
  },
];

export function SummarySection({ summary }: { summary: SummaryEvent }) {
  return (
    <div className="mt-4 rounded-xl border border-slate-200 bg-slate-50">
      <div className="border-b border-slate-200 px-4 py-2.5 text-sm font-semibold">
        查询解读
      </div>
      <div className="divide-y divide-slate-200">
        {sections.map(({ key, icon: Icon, title }) => {
          const text = summary[key];
          if (!text) return null;
          return (
            <div key={key} className="flex gap-3 px-4 py-3">
              <Icon className="mt-0.5 size-4 shrink-0 text-accent" aria-hidden="true" />
              <div className="min-w-0">
                <div className="text-xs font-semibold text-slate-600">{title}</div>
                <p className="mt-1 whitespace-pre-wrap break-words text-sm leading-6 text-slate-700">{text}</p>
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}
