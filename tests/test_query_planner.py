import json
import unittest
from datetime import date
from pathlib import Path
from unittest.mock import AsyncMock

import httpx
from openai import AsyncOpenAI
from openai.types.chat import ChatCompletionMessage

from app.agent.query_planner import (
    ExecutorAgent,
    ModelClient,
    PlannerAgent,
    PlanRequest,
    QueryOrchestrator,
    WorkPlan,
)
from app.agent.retrieval import HybridRetriever


class QueryAgentTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.catalog = json.loads(
            Path("semantic/orders.json").read_text(encoding="utf-8")
        )
        self.catalog["dimensions"]["region"]["values"] = ["华东"]
        self.request = PlanRequest(
            query="华东一季度销售额",
            catalog=self.catalog,
            business_date=date(2025, 6, 1),
        )
        self.events = []
        self.model_requests = []
        self.encoded = 0

    async def report(self, event):
        self.events.append(event)

    def retrieval(self, request):
        payload = json.loads(request.content)
        if request.url.path == "/embed":
            self.encoded += len(payload["inputs"])
            return httpx.Response(200, json=[[1.0, 0.0] for _ in payload["inputs"]])
        scope = {"tenant": "demo", "dataset": "orders", "version": "orders-v1"}
        if request.url.path.endswith("/_search"):
            filters = payload["query"]["bool"]["filter"]
            self.assertIn({"term": {"version": "orders-v1"}}, filters)
            self.assertTrue(
                all("华北" not in item for item in filters[-1]["terms"]["pair"])
            )
            return httpx.Response(
                200,
                json={
                    "hits": {
                        "hits": [
                            {
                                "_source": {
                                    **scope,
                                    "dimension": "region",
                                    "value": value,
                                }
                            }
                            for value in ("华东", "华北")
                        ]
                    }
                },
            )
        self.assertIn(
            {"key": "tenant", "match": {"value": "demo"}}, payload["filter"]["must"]
        )
        identifier = "region" if "dimensions" in request.url.path else "gmv"
        return httpx.Response(
            200,
            json={
                "result": {
                    "points": [
                        {"score": 0.9, "payload": {**scope, "id": identifier}},
                        {
                            "score": 0.99,
                            "payload": {**scope, "tenant": "other", "id": "aov"},
                        },
                    ]
                }
            },
        )

    def model(self, request):
        body = json.loads(request.content)
        self.model_requests.append(body)
        if body["model"] == "planner":
            self.assertIn('"value": "华东"', body["messages"][-1]["content"])
            self.assertNotIn("华北", body["messages"][-1]["content"])
            result = {
                "requirements": ["华东", "一季度", "销售额"],
                "steps": [
                    {"action": "resolve_metric", "term": "销售额"},
                    {"action": "resolve_filter", "term": "华东", "dimension": "region"},
                    {
                        "action": "resolve_filter",
                        "term": "一季度",
                        "dimension": "order_date",
                    },
                ],
            }
        else:
            self.assertIn('"value": "2025-04-01"', body["messages"][0]["content"])
            result = {
                "status": "ready",
                "plan": {
                    "dataset": "orders",
                    "metrics": ["gmv"],
                    "filters": [
                        {"field": "region", "op": "eq", "value": "华东"},
                        {"field": "order_date", "op": "gte", "value": "2025-01-01"},
                        {"field": "order_date", "op": "lt", "value": "2025-04-01"},
                    ],
                },
            }
        return httpx.Response(
            200,
            json={
                "id": "mock",
                "object": "chat.completion",
                "created": 1,
                "model": body["model"],
                "choices": [
                    {
                        "index": 0,
                        "finish_reason": "stop",
                        "message": {"role": "assistant", "content": json.dumps(result)},
                    }
                ],
                "usage": {
                    "prompt_tokens": 20,
                    "completion_tokens": 10,
                    "total_tokens": 30,
                    "prompt_tokens_details": {"cached_tokens": 5},
                },
            },
        )

    async def test_hybrid_recall_agents_and_usage(self):
        async with (
            httpx.AsyncClient(
                transport=httpx.MockTransport(self.retrieval)
            ) as retrieval,
            AsyncOpenAI(
                api_key="test",
                http_client=httpx.AsyncClient(
                    transport=httpx.MockTransport(self.model)
                ),
            ) as model,
        ):
            retriever = HybridRetriever(retrieval)
            client = ModelClient(model)
            agent = QueryOrchestrator(
                retriever,
                PlannerAgent(client, "planner"),
                ExecutorAgent(client, "executor"),
            )
            result = await agent.plan(self.request, self.report)
            self.assertEqual(result.plan.metrics, ["gmv"])
            self.assertEqual(
                [event["kind"] for event in self.events],
                ["embedding", "model", "model"],
            )
            self.assertEqual(
                [event["stage"] for event in self.events[1:]], ["planner", "executor"]
            )
            self.assertEqual(self.events[1]["cached_input_tokens"], 5)
            await retriever.recall(self.request, self.report)
            self.assertEqual(self.encoded, 1)
            self.assertEqual(self.events[-1]["cache_hits"], 1)

    async def test_failed_model_reports_unknown_usage(self):
        async with AsyncOpenAI(
            api_key="test",
            max_retries=0,
            http_client=httpx.AsyncClient(
                transport=httpx.MockTransport(lambda _: httpx.Response(500))
            ),
        ) as model:
            with self.assertRaises(Exception):
                await ModelClient(model).complete(
                    "planner", self.report, model="test", messages=[]
                )
        self.assertEqual(len(self.events), 1)
        self.assertNotIn("input_tokens", self.events[0])

    async def test_clarification_uses_original_question_and_confirmed_metric(self):
        self.catalog["metrics"]["paid"] = {
            "label": "实付金额",
            "aliases": ["销售额"],
            "definition": "订单实付金额之和",
        }
        work = WorkPlan.model_validate(
            {
                "requirements": ["销售额"],
                "steps": [{"action": "resolve_metric", "term": "销售额"}],
            }
        )
        client = AsyncMock()
        executor = ExecutorAgent(client, "executor")
        result = await executor.execute(self.request, {}, work, self.report)
        self.assertEqual(result.status, "needs_clarification")
        self.assertIn("实付金额", result.options)
        client.complete.assert_not_awaited()
        client.complete.return_value = ChatCompletionMessage(
            role="assistant",
            content='{"status":"ready","plan":{"dataset":"orders","metrics":["paid"]}}',
        )
        confirmed = self.request.model_copy(update={"confirmation": "实付金额"})
        result = await executor.execute(confirmed, {}, work, self.report)
        self.assertEqual(result.plan.metrics, ["paid"])

    async def test_executor_retries_invalid_output_as_json(self):
        client = AsyncMock()
        client.complete.side_effect = [
            ChatCompletionMessage(
                role="assistant", content='{"status":"ready","metrics":["gmv"]}'
            ),
            ChatCompletionMessage(
                role="assistant",
                content='{"status":"ready","plan":{"dataset":"orders","metrics":["gmv"]}}',
            ),
        ]
        work = WorkPlan(requirements=["GMV"], steps=[])
        executor = ExecutorAgent(client, "executor")
        result = await executor.execute(self.request, {}, work, self.report)
        self.assertEqual(result.plan.metrics, ["gmv"])
        self.assertEqual(client.complete.await_count, 2)
        retry = client.complete.await_args.kwargs
        self.assertNotIn("tools", retry)
        self.assertIn("校验", retry["messages"][-1]["content"])
