"""Scoped retrieval and bounded caching for the online planner."""

import asyncio
import json
import os
import re

import httpx

from app.agent.embedding_cache import LocalEmbeddingCache
from app.core.telemetry import tracer


class HybridRetriever:
    def __init__(self, http: httpx.AsyncClient, cache=None):
        self.http = http
        self.tei = os.getenv("SHOP_TEI_URL", "http://127.0.0.1:8081").rstrip("/")
        self.qdrant = os.getenv("SHOP_QDRANT_URL", "http://127.0.0.1:6333").rstrip("/")
        self.es = os.getenv("SHOP_ES_URL", "http://127.0.0.1:9200").rstrip("/")
        self.model_version = os.getenv("SHOP_EMBEDDING_VERSION", "bge-large-zh-v1.5")
        self.cache = cache if cache is not None else LocalEmbeddingCache()

    async def post(self, url, payload):
        response = await self.http.post(url, json=payload)
        response.raise_for_status()
        return response.json()

    async def embed(self, texts, query=False):
        prefix = "为这个句子生成表示以用于检索相关文章：" if query else ""
        return await self.post(
            self.tei + "/embed", {"inputs": [prefix + text for text in texts]}
        )

    @tracer.start_as_current_span("retrieval.embedding", record_exception=False)
    async def vectors(self, tenant, query, report):
        query = " ".join(query.split())
        texts = list(dict.fromkeys([query, *re.split(r"[，。；、！？,;!?]+", query)]))
        keys = [
            (tenant, self.model_version, "query-v1", t)
            for t in dict.fromkeys(text.strip() for text in texts)
            if t
        ][:4]
        found = await self.cache.get_many(keys)
        missing = [key for key in keys if key not in found]
        await report(
            {"kind": "embedding", "cache_hits": len(found), "cache_lookups": len(keys)}
        )
        if missing:
            encoded = await self.embed([key[-1] for key in missing], query=True)
            refreshed = dict(zip(missing, encoded, strict=True))
            found.update(refreshed)
            await self.cache.put_many(refreshed)
        return [found[key] for key in keys]

    @tracer.start_as_current_span("retrieval.hybrid", record_exception=False)
    async def recall(self, request, report):
        catalog = request.catalog
        scope = {
            "tenant": request.tenant,
            "dataset": catalog["id"],
            "version": catalog["version"],
        }

        @tracer.start_as_current_span("retrieval.vector_search", record_exception=False)
        async def semantic(kind, vectors_task):
            vectors = await vectors_task
            allowed = catalog[kind]
            if not allowed:
                return []
            filters = [
                {"key": key, "match": {"value": value}} for key, value in scope.items()
            ]
            filters.append({"key": "id", "match": {"any": list(allowed)}})
            responses = await asyncio.gather(
                *[
                    self.post(
                        f"{self.qdrant}/collections/shop_{kind}/points/query",
                        {
                            "query": vector,
                            "filter": {"must": filters},
                            "with_payload": True,
                            "limit": 6,
                        },
                    )
                    for vector in vectors
                ]
            )
            scores = {}
            for response in responses:
                for point in response["result"]["points"]:
                    item = point["payload"]
                    identifier = item.get("id")
                    if identifier in allowed and all(
                        item.get(k) == v for k, v in scope.items()
                    ):
                        scores[identifier] = max(
                            scores.get(identifier, -1), point["score"]
                        )
            return sorted(scores, key=scores.get, reverse=True)[:6]

        @tracer.start_as_current_span("retrieval.value_search", record_exception=False)
        async def values():
            allowed = {
                key: item["values"]
                for key, item in catalog["dimensions"].items()
                if item.get("values")
            }
            if not allowed:
                return []
            pairs = [
                json.dumps([key, value], ensure_ascii=False)
                for key, values in allowed.items()
                for value in values
            ]
            response = await self.post(
                self.es + "/shop_values/_search",
                {
                    "size": 12,
                    "query": {
                        "bool": {
                            "must": [{"match": {"text": request.query}}],
                            "filter": [
                                *[
                                    {"term": {key: value}}
                                    for key, value in scope.items()
                                ],
                                {"terms": {"pair": pairs}},
                            ],
                        }
                    },
                },
            )
            return [
                {"dimension": item["dimension"], "value": item["value"]}
                for hit in response["hits"]["hits"]
                if (item := hit["_source"])
                and all(item.get(key) == value for key, value in scope.items())
                and item.get("value") in allowed.get(item.get("dimension"), [])
            ]

        async with asyncio.TaskGroup() as tasks:
            vectors = tasks.create_task(
                self.vectors(request.tenant, request.query, report)
            )
            fields = tasks.create_task(semantic("dimensions", vectors))
            metrics = tasks.create_task(semantic("metrics", vectors))
            field_values = tasks.create_task(values())
        return {
            "fields": fields.result(),
            "metrics": metrics.result(),
            "values": field_values.result(),
        }
