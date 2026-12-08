"""Internal Python planning service. Public query APIs are served by Java."""

import asyncio
import os
from contextlib import AsyncExitStack, asynccontextmanager
from hmac import compare_digest
from pathlib import Path
from time import monotonic
from typing import Annotated
from uuid import uuid4

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI, Header, HTTPException, Request
from openai import AsyncOpenAI
from opentelemetry import propagate, trace
from opentelemetry.trace import SpanKind
from redis.asyncio import Redis
from redis.backoff import NoBackoff
from redis.retry import Retry

from app.agent.embedding_cache import RedisEmbeddingCache
from app.agent.query_planner import (
    ExecutorAgent,
    ModelClient,
    PlannerAgent,
    PlanRequest,
    PlanResponse,
    QueryOrchestrator,
)
from app.agent.retrieval import HybridRetriever
from app.core.internal_http import internal_http_client
from app.core.telemetry import configure, event_logger, tracer

load_dotenv(Path(__file__).resolve().with_name(".env"))
logger = event_logger()
trace_provider = configure()


@asynccontextmanager
async def lifespan(app):
    model = os.environ["LLM_MODEL"]
    async with (
        internal_http_client(timeout=5) as http,
        AsyncOpenAI(
            api_key=os.environ["LLM_API_KEY"],
            base_url=os.getenv("LLM_BASE_URL"),
            timeout=10,
            max_retries=0,
        ) as openai,
    ):
        redis_url = os.getenv("SHOP_REDIS_URL", "redis://127.0.0.1:6379/0")
        client = ModelClient(openai)
        app.state.http = http
        async with AsyncExitStack() as stack:
            cache = None
            if redis_url:
                redis = await stack.enter_async_context(
                    Redis.from_url(
                        redis_url,
                        socket_timeout=0.2,
                        socket_connect_timeout=0.2,
                        retry=Retry(NoBackoff(), 0),
                        max_connections=32,
                    )
                )
                cache = RedisEmbeddingCache(
                    redis,
                    int(os.getenv("SHOP_REDIS_EMBEDDING_TTL_SECONDS", "86400")),
                    os.getenv("SHOP_REDIS_NAMESPACE", "shopkeeper"),
                )
            app.state.agent = QueryOrchestrator(
                HybridRetriever(http, cache),
                PlannerAgent(client, os.getenv("SHOP_PLANNER_MODEL", model)),
                ExecutorAgent(client, os.getenv("SHOP_EXECUTOR_MODEL", model)),
            )
            yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.middleware("http")
async def trace_plan(request: Request, call_next):
    if request.url.path != "/internal/v1/plan":
        return await call_next(request)
    context = propagate.extract(dict(request.headers))
    with tracer.start_as_current_span(
        "agent.http_plan",
        context=context,
        kind=SpanKind.SERVER,
        record_exception=False,
        set_status_on_exception=False,
    ) as span:
        response = await call_next(request)
        span.set_attribute("http.response.status_code", response.status_code)
        return response


@app.post("/internal/v1/plan", response_model=PlanResponse)
async def plan_query(
    request: PlanRequest,
    http_request: Request,
    authorization: Annotated[str, Header()] = "",
):
    token = os.environ.get("SHOP_AGENT_TOKEN", "")
    if not token or not compare_digest(
        authorization.encode(), f"Bearer {token}".encode()
    ):
        raise HTTPException(status_code=401, detail="Unauthorized")

    async def report(event):
        if request.query_id is None:
            return
        event.setdefault("call_id", str(uuid4()))
        url = os.getenv("SHOP_USAGE_URL", "http://127.0.0.1:8080/internal/v1/usage")
        headers = {"Authorization": authorization}
        propagate.inject(headers)
        for _ in range(2):
            try:
                response = await http_request.app.state.http.post(
                    url,
                    json={**event, "query_id": request.query_id},
                    headers=headers,
                    timeout=0.8,
                )
                response.raise_for_status()
                return
            except httpx.HTTPError:
                pass
        logger.warning(
            "usage.delivery_failed",
            extra={
                "fields": {
                    "query_id": request.query_id,
                    "call_id": event["call_id"],
                }
            },
        )

    span = trace.get_current_span()
    query_id = request.query_id
    span.set_attribute("shopkeeper.query.root_id", query_id or "")
    started = monotonic()
    outcome = "failed"
    task = asyncio.create_task(http_request.app.state.agent.plan(request, report))
    try:
        while not task.done():
            await asyncio.wait({task}, timeout=0.25)
            if not task.done() and await http_request.is_disconnected():
                outcome = "cancelled"
                raise HTTPException(status_code=499, detail="Java client disconnected")
        result = task.result()
        outcome = result.status
        return result
    except HTTPException:
        raise
    except Exception as error:
        span.set_attribute("error.type", type(error).__name__)
        logger.warning(
            "query.planning_failed",
            extra={
                "fields": {
                    "query_id": query_id,
                    "error_type": type(error).__name__,
                }
            },
        )
        raise HTTPException(
            status_code=502, detail="Query planner unavailable"
        ) from error
    finally:
        if not task.done():
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        span.set_attribute("shopkeeper.query.status", outcome)
        logger.info(
            "query.planning_completed",
            extra={
                "fields": {
                    "query_id": query_id,
                    "trace_id": f"{span.get_span_context().trace_id:032x}",
                    "status": outcome,
                    "duration_ms": int((monotonic() - started) * 1000),
                }
            },
        )
