"""Plan queries against an authorized business catalog supplied by the platform."""

import asyncio
import json
import re
from collections.abc import Callable
from dataclasses import dataclass
from datetime import date
from typing import Annotated, Literal, cast
from uuid import uuid4

from openai import AsyncOpenAI
from openai.types.chat import ChatCompletionMessageParam, ChatCompletionToolParam
from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    StringConstraints,
    ValidationError,
    model_validator,
)

from app.core.telemetry import tracer

SemanticId = Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,63}$")]
ShortText = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, max_length=240)
]


class Contract(BaseModel):
    model_config = ConfigDict(extra="forbid")


class Filter(Contract):
    field: SemanticId
    op: Literal["eq", "gte", "lt"]
    value: ShortText


class Sort(Contract):
    field: SemanticId
    direction: Literal["asc", "desc"]


class QueryPlan(Contract):
    dataset: SemanticId
    metrics: list[SemanticId] = Field(min_length=1, max_length=4)
    dimensions: list[SemanticId] = Field(default_factory=list, max_length=5)
    filters: list[Filter] = Field(default_factory=list, max_length=12)
    order_by: list[Sort] = Field(default_factory=list, max_length=5)
    limit: int = Field(default=100, ge=1, le=500, strict=True)


class PlanRequest(Contract):
    query: Annotated[
        str, StringConstraints(strip_whitespace=True, min_length=1, max_length=2000)
    ]
    business_date: date
    catalog: dict
    feedback: ShortText | None = None
    tenant: ShortText = "demo"
    query_id: str | None = None
    confirmation: ShortText | None = None


class PlanResponse(Contract):
    status: Literal["ready", "needs_clarification", "unsupported"]
    plan: QueryPlan | None = None
    message: ShortText | None = None
    options: list[ShortText] = Field(default_factory=list, max_length=5)

    @model_validator(mode="after")
    def check_outcome(self):
        if self.status == "ready":
            if self.plan is None or self.message is not None or self.options:
                raise ValueError("ready requires a plan only")
        elif self.plan is not None or self.message is None:
            raise ValueError("other outcomes require a message and no plan")
        return self


def terms(identifier, item):
    return [identifier, item["label"], *item.get("aliases", [])]


def match(query, candidates):
    query = query.casefold()
    return [
        item
        for item in candidates
        if any(term.casefold() in query for term in candidates[item])
    ]


class DatasetArguments(Contract):
    dataset_id: SemanticId


class MetricArguments(DatasetArguments):
    metric: ShortText


class ValueArguments(DatasetArguments):
    dimension_id: SemanticId
    phrase: ShortText


@dataclass(frozen=True)
class CatalogTool:
    description: str
    arguments: type[DatasetArguments]
    execute: Callable

    def definition(self, name: str) -> ChatCompletionToolParam:
        return {
            "type": "function",
            "function": {
                "name": name,
                "description": self.description,
                "parameters": self.arguments.model_json_schema(),
            },
        }


def dataset_schema(catalog, args: DatasetArguments) -> dict:
    return {
        "id": args.dataset_id,
        "version": catalog["version"],
        "grain": catalog["grain"],
        "default_time_dimension": catalog["default_time_dimension"],
        "dimensions": {
            key: {name: value for name, value in item.items() if name != "values"}
            for key, item in catalog["dimensions"].items()
        },
    }


def metric_definition(catalog, args: MetricArguments) -> list[dict]:
    return [
        {"id": key, "version": catalog["version"], **item}
        for key, item in catalog["metrics"].items()
        if any(args.metric.casefold() in term.casefold() for term in terms(key, item))
    ]


def dimension_values(catalog, args: ValueArguments) -> list[str]:
    phrase = args.phrase.casefold()
    dimension = catalog["dimensions"].get(args.dimension_id, {})
    return [
        value
        for value in dimension.get("values", [])
        if phrase in value.casefold() or value.casefold() in phrase
    ][:8]


CATALOG_TOOLS = {
    "get_dataset_schema": CatalogTool(
        "Get an authorized dataset's grain, dimensions, and supported filters.",
        DatasetArguments,
        dataset_schema,
    ),
    "get_metric_definition": CatalogTool(
        "Find approved metric definitions by logical ID, name or alias.",
        MetricArguments,
        metric_definition,
    ),
    "resolve_dimension_values": CatalogTool(
        "Resolve a phrase to approved filter values for an authorized dimension.",
        ValueArguments,
        dimension_values,
    ),
}


def call_tool(catalog: dict, name: str, arguments: str) -> object:
    tool = CATALOG_TOOLS.get(name)
    if tool is None:
        return {"error": "工具不可用"}
    try:
        parsed = tool.arguments.model_validate_json(arguments)
    except ValidationError:
        return {"error": "工具参数无效"}
    if parsed.dataset_id != catalog["id"]:
        return {"error": "该数据集不可用"}
    return tool.execute(catalog, parsed)


def initial_messages(
    request, candidates, work_plan, observations
) -> list[ChatCompletionMessageParam]:
    catalog = request.catalog
    instructions = {
        "date": request.business_date.isoformat(),
        "dataset": catalog["id"],
        "metric_candidates": match(
            request.query,
            {key: terms(key, item) for key, item in catalog["metrics"].items()},
        ),
        "dimension_candidates": match(
            request.query,
            {key: terms(key, item) for key, item in catalog["dimensions"].items()},
        ),
        "value_candidates": {
            key: [value for value in item["values"] if value in request.query]
            for key, item in catalog["dimensions"].items()
            if item.get("values")
        },
        "available_metrics": {
            key: item["label"] for key, item in catalog["metrics"].items()
        },
        "available_dimensions": {
            key: {"label": item["label"], "operators": item["operators"]}
            for key, item in catalog["dimensions"].items()
        },
        "platform_feedback": request.feedback,
        "user_confirmation": request.confirmation,
        "hybrid_candidates": candidates,
        "work_plan": work_plan.model_dump(),
        "step_results": observations,
        "response_schema": PlanResponse.model_json_schema(),
    }
    return [
        {
            "role": "system",
            "content": (
                "你是订单语义查询计划助手。输出严格 JSON，禁止生成 SQL。"
                "只使用目录中的逻辑标识，时间值使用 YYYY-MM-DD，区间以 gte/lt 表示。"
                "保留用户要求的每个约束。无法确认筛选值或指标含义时用 needs_clarification，"
                "不能表达的查询用 unsupported。已匹配的值可以直接使用，其余先通过工具查证。"
                "返回 ready 时，将 dataset、metrics、dimensions、filters、order_by 和 limit 放在 plan 对象内。"
                "排序项使用 field 和 direction（asc 或 desc），筛选项使用 field、op 和 value。"
                '无计划时返回类似 {"status":"unsupported","message":"此查询超出目录能力"} 的 JSON。\n'
                + json.dumps(instructions, ensure_ascii=False)
            ),
        },
        {"role": "user", "content": request.query},
    ]


class WorkStep(Contract):
    action: Literal["resolve_metric", "resolve_dimension", "resolve_filter"]
    term: ShortText
    dimension: SemanticId | None = None


class WorkPlan(Contract):
    requirements: list[ShortText] = Field(min_length=1, max_length=16)
    steps: list[WorkStep] = Field(max_length=12)


class StepResult(Contract):
    step: WorkStep
    result: dict | list


class PlanMismatch(ValueError):
    pass


def quarter_range(term, business_date):
    match = re.fullmatch(
        r"(?:(\d{4})\s*年|(今年|去年))?\s*第?([一二三四1-4])\s*季度", term
    )
    if match is None:
        return None
    year = int(match[1]) if match[1] else business_date.year - (match[2] == "去年")
    quarter = "一二三四1234".index(match[3]) % 4 + 1
    month = (quarter - 1) * 3 + 1
    end = date(year + 1, 1, 1) if quarter == 4 else date(year, month + 3, 1)
    return [
        {"op": "gte", "value": date(year, month, 1).isoformat()},
        {"op": "lt", "value": end.isoformat()},
    ]


def verify_plan(response, observations, question):
    plan = response.plan
    if plan is None:
        return
    filters = {(item.field, item.op, item.value) for item in plan.filters}
    for observation in observations:
        step, result = observation.step, observation.result
        if (
            step.action == "resolve_metric"
            and isinstance(result, list)
            and len(result) == 1
        ):
            if result[0]["id"] not in plan.metrics:
                raise PlanMismatch("最终查询缺少已确认的指标。")
        elif (
            step.action == "resolve_filter"
            and step.dimension
            and isinstance(result, list)
        ):
            if result and isinstance(result[0], dict):
                if any(
                    (step.dimension, item["op"], item["value"]) not in filters
                    for item in result
                ):
                    raise PlanMismatch("最终查询缺少已确认的时间区间。")
            elif len(result) == 1 and (step.dimension, "eq", result[0]) not in filters:
                raise PlanMismatch("最终查询缺少已确认的筛选值。")
    top = re.search(r"前\s*(\d+)\s*(?:个|名|条|位|的|$)", question)
    if top and (plan.limit != int(top[1]) or not plan.order_by):
        raise PlanMismatch("最终查询缺少用户要求的排序或前 N 条限制。")


def model_json(message):
    content = (message.content or "").strip()
    if content.startswith("```json") and content.endswith("```"):
        content = content.removeprefix("```json").removesuffix("```").strip()
    return content


class ModelClient:
    def __init__(self, client: AsyncOpenAI):
        self.client = client

    async def complete(self, stage, report, **options):
        event = {
            "kind": "model",
            "call_id": str(uuid4()),
            "stage": stage,
            "model": options["model"],
        }
        response = None
        try:
            if (
                self.client.base_url.host == "api.deepseek.com"
                and "tools" not in options
            ):
                options["response_format"] = {"type": "json_object"}
            response = await self.client.chat.completions.create(
                temperature=0, max_tokens=2000, **options
            )
        finally:
            usage = response.usage if response is not None else None
            if usage is not None:
                details = usage.prompt_tokens_details
                cached = details.cached_tokens if details is not None else None
                extra = usage.model_extra or {}
                if cached is None:
                    cached = extra.get("prompt_cache_hit_tokens")
                event.update(
                    input_tokens=usage.prompt_tokens,
                    output_tokens=usage.completion_tokens,
                    total_tokens=usage.total_tokens,
                )
                if type(cached) is int and 0 <= cached <= usage.prompt_tokens:
                    event["cached_input_tokens"] = cached
            await asyncio.shield(report(event))
        if not response.choices:
            raise ValueError("Model returned no choices")
        return response.choices[0].message


class PlannerAgent:
    def __init__(self, client, model):
        self.client = client
        self.model = model

    @tracer.start_as_current_span("agent.planner", record_exception=False)
    async def plan(self, request, candidates, report):
        message = await self.client.complete(
            "planner",
            report,
            model=self.model,
            messages=[
                {
                    "role": "system",
                    "content": (
                        "你生成问数工作计划。只输出 JSON。requirements 必须列出用户显式要求，"
                        "包括日期、指标、筛选、分组、排序和条数。steps 列出按顺序执行的核对步骤，"
                        "term 保留用户原词，resolve_filter 应填写逻辑维度 ID。保留歧义，不替用户选口径。"
                        '示例 JSON：{"requirements":["查询 GMV"],"steps":[{"action":"resolve_metric","term":"GMV"}]}。'
                        + json.dumps(WorkPlan.model_json_schema(), ensure_ascii=False)
                    ),
                },
                {
                    "role": "user",
                    "content": json.dumps(
                        {
                            "question": request.query,
                            "candidates": candidates,
                            "dimensions": list(request.catalog["dimensions"]),
                            "metrics": list(request.catalog["metrics"]),
                            "feedback": request.feedback,
                            "confirmation": request.confirmation,
                        },
                        ensure_ascii=False,
                    ),
                },
            ],
        )
        return WorkPlan.model_validate_json(model_json(message))


class ExecutorAgent:
    MAX_MODEL_ROUNDS = 4
    MAX_TOOL_CALLS = 8

    def __init__(self, client: ModelClient, model: str):
        self.client = client
        self.model = model

    @tracer.start_as_current_span("agent.executor", record_exception=False)
    async def execute(self, request, candidates, work_plan, report) -> PlanResponse:
        catalog = request.catalog
        observations = []
        for step in work_plan.steps:
            args = {"dataset_id": catalog["id"]}
            if step.action == "resolve_metric":
                name = "get_metric_definition"
                args["metric"] = step.term
            elif step.action == "resolve_dimension":
                name = "get_dataset_schema"
            elif step.dimension and step.dimension != catalog["default_time_dimension"]:
                name = "resolve_dimension_values"
                args.update(dimension_id=step.dimension, phrase=step.term)
            else:
                result = quarter_range(step.term, request.business_date)
                if result and step.dimension == catalog["default_time_dimension"]:
                    observations.append(StepResult(step=step, result=result))
                continue
            result = call_tool(catalog, name, json.dumps(args))
            if (
                step.action == "resolve_metric"
                and isinstance(result, list)
                and len(result) > 1
            ):
                selected = [
                    item for item in result if item["label"] == request.confirmation
                ]
                if len(selected) != 1:
                    return PlanResponse(
                        status="needs_clarification",
                        message=f"请确认「{step.term}」的指标口径。",
                        options=[item["label"] for item in result][:5],
                    )
                result = selected
            observations.append(StepResult(step=step, result=result))
        messages = initial_messages(
            request, candidates, work_plan, [item.model_dump() for item in observations]
        )
        tools = [tool.definition(name) for name, tool in CATALOG_TOOLS.items()]
        remaining_calls = self.MAX_TOOL_CALLS
        repair_format = False
        for round_number in range(self.MAX_MODEL_ROUNDS):
            message = await self.client.complete(
                "executor",
                report,
                model=self.model,
                messages=messages,
                **({} if repair_format else {"tools": tools}),
            )
            calls = message.tool_calls or []
            if not calls:
                try:
                    response = PlanResponse.model_validate_json(model_json(message))
                except ValidationError as error:
                    if repair_format or round_number + 1 == self.MAX_MODEL_ROUNDS:
                        raise
                    fields = [
                        {
                            "field": ".".join(map(str, item["loc"])),
                            "error": item["type"],
                        }
                        for item in error.errors(
                            include_url=False, include_input=False
                        )[:8]
                    ]
                    messages.append(
                        {
                            "role": "user",
                            "content": "上次输出未通过 JSON 校验。请保留原问题的全部条件，"
                            "按系统消息的结构直接返回完整 JSON，不再调用工具。校验问题："
                            + json.dumps(fields, ensure_ascii=False),
                        }
                    )
                    repair_format = True
                    continue
                verify_plan(response, observations, request.query)
                return response
            if (
                len(calls) > remaining_calls
                or round_number + 1 == self.MAX_MODEL_ROUNDS
            ):
                break
            remaining_calls -= len(calls)
            if any(call.type != "function" for call in calls):
                raise ValueError("Model requested an unsupported tool type")
            assistant = {
                "role": "assistant",
                "content": message.content,
                "tool_calls": [call.model_dump() for call in calls],
            }
            reasoning = (message.model_extra or {}).get("reasoning_content")
            if isinstance(reasoning, str):
                assistant["reasoning_content"] = reasoning
            messages.append(cast(ChatCompletionMessageParam, assistant))
            for call in calls:
                result = call_tool(catalog, call.function.name, call.function.arguments)
                messages.append(
                    {
                        "role": "tool",
                        "content": json.dumps(result, ensure_ascii=False),
                        "tool_call_id": call.id,
                    }
                )
        return PlanResponse(
            status="unsupported", message="未能确认查询所需的业务口径。"
        )


class QueryOrchestrator:
    def __init__(self, retriever, planner: PlannerAgent, executor: ExecutorAgent):
        self.retriever = retriever
        self.planner = planner
        self.executor = executor

    async def plan(self, request: PlanRequest, report) -> PlanResponse:
        async with asyncio.timeout(25):
            candidates = await self.retriever.recall(request, report)
            for attempt in range(2):
                work_plan = await self.planner.plan(request, candidates, report)
                try:
                    return await self.executor.execute(
                        request, candidates, work_plan, report
                    )
                except PlanMismatch as error:
                    if attempt == 1:
                        return PlanResponse(status="unsupported", message=str(error))
                    request = request.model_copy(update={"feedback": str(error)})
