import os
import unittest
from unittest.mock import patch

import httpx
from opentelemetry import trace

from app.agent.query_planner import PlanResponse
from main import app


class TelemetryTest(unittest.IsolatedAsyncioTestCase):
    async def test_agent_receives_java_trace_context(self):
        trace_id = "123456789012345678901234567890ab"

        class Planner:
            async def plan(self, request, report):
                actual = trace.get_current_span().get_span_context().trace_id
                if actual != int(trace_id, 16):
                    raise AssertionError(f"Unexpected trace ID {actual:x}")
                return PlanResponse(status="unsupported", message="测试")

        with (
            patch.dict(os.environ, {"SHOP_AGENT_TOKEN": "test-token"}),
            patch.object(app.state, "agent", Planner(), create=True),
        ):
            async with httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://agent"
            ) as client:
                response = await client.post(
                    "/internal/v1/plan",
                    json={
                        "query": "查销量",
                        "business_date": "2025-01-01",
                        "catalog": {},
                    },
                    headers={
                        "Authorization": "Bearer test-token",
                        "traceparent": f"00-{trace_id}-1111111111111111-01",
                    },
                )
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["status"], "unsupported")
