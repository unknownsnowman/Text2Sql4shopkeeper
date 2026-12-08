import { Check, LoaderCircle, X } from "lucide-react";
import type { ProgressStatus, StepState } from "../types/agent";

const statusLabels: Record<ProgressStatus, string> = {
  running: "执行中",
  success: "完成",
  error: "失败",
};

const icons = { running: LoaderCircle, success: Check, error: X };

export function StepRail({ steps = [] }: { steps?: StepState[] }) {
  if (!steps.length) return null;

  return (
    <ol aria-label="执行进度" className="mt-3 flex flex-wrap gap-2">
      {steps.map(({ step, status }) => {
        const Icon = icons[status];
        return (
          <li key={step} className={`inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-xs ${
            status === "error" ? "bg-red-50 text-red-800" : status === "running" ? "bg-accent/10 text-accent" : "bg-slate-100 text-slate-700"
          }`}>
            <Icon aria-hidden="true" className={status === "running" ? "size-3 animate-spin" : "size-3"} />
            {step}<span className="sr-only"> {statusLabels[status]}</span>
          </li>
        );
      })}
    </ol>
  );
}
