/**
 * 首页空状态组件
 * 展示产品入口信息和可点击的示例问数问题
 */
import { ArrowUpRight, BarChart3, MessageSquareText } from "lucide-react";

type EmptyStateProps = {
  examples: string[];
  onUseExample: (example: string) => void;
};

export function EmptyState({ examples, onUseExample }: EmptyStateProps) {
  return (
    <div className="workspace-column flex min-h-full flex-col justify-center py-8 sm:py-12">
      <div className="mb-8 text-center">
        <div className="mx-auto mb-4 grid size-12 place-items-center rounded-2xl border border-accent/10 bg-accent/5 text-accent">
          <BarChart3 className="size-6" aria-hidden="true" />
        </div>
        <h1 className="text-balance text-3xl font-semibold leading-tight sm:text-4xl">
          今天想查什么？
        </h1>
        <p className="mt-3 text-sm leading-6 text-slate-500">用一句话查询销售额、订单、商品和会员数据。</p>
      </div>

      <div className="mx-auto grid w-full max-w-[680px] gap-2.5 sm:grid-cols-2">
        {examples.map((example) => (
          <button
            key={example}
            type="button"
            onClick={() => onUseExample(example)}
            className="group flex min-h-16 items-center gap-2.5 rounded-xl border border-slate-200 bg-white px-3.5 py-3 text-left text-sm leading-5 text-slate-700 transition hover:border-accent/30 hover:bg-accent/5"
          >
            <MessageSquareText className="size-4 shrink-0 text-slate-400 group-hover:text-accent" aria-hidden="true" />
            <span className="flex-1">{example}</span>
            <ArrowUpRight className="size-3.5 shrink-0 text-slate-400 group-hover:text-accent" aria-hidden="true" />
          </button>
        ))}
      </div>
    </div>
  );
}
