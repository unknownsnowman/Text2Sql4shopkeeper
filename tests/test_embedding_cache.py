import json
import os
import unittest
from unittest.mock import AsyncMock, MagicMock
from uuid import uuid4

import httpx
from redis.asyncio import Redis
from redis.exceptions import ConnectionError

from app.agent.embedding_cache import RedisEmbeddingCache
from app.agent.retrieval import HybridRetriever


class EmbeddingCacheTest(unittest.IsolatedAsyncioTestCase):
    async def test_shared_vectors_ttl_and_tenant_isolation(self):
        entries = {}
        keys_written = []
        client = MagicMock(spec=Redis)
        client.mget = AsyncMock(
            side_effect=lambda keys: [entries.get(key) for key in keys]
        )
        pipeline = client.pipeline.return_value.__aenter__.return_value
        pending = {}

        def enqueue(key, value, *, ex):
            keys_written.append((key, ex))
            pending[key] = value

        def execute():
            entries.update(pending)
            pending.clear()

        pipeline.set = MagicMock(side_effect=enqueue)
        pipeline.execute = AsyncMock(side_effect=execute)
        embed = AsyncMock(return_value=[[0.5, 0.6]])
        report = AsyncMock()
        async with httpx.AsyncClient() as http:
            first = HybridRetriever(http, RedisEmbeddingCache(client, 60, "test"))
            second = HybridRetriever(http, RedisEmbeddingCache(client, 60, "test"))
            first.embed = second.embed = embed
            self.assertEqual(
                await first.vectors("east", "销售额", report), [[0.5, 0.6]]
            )
            self.assertEqual(
                await second.vectors("east", "销售额", report), [[0.5, 0.6]]
            )
            self.assertEqual(report.call_args.args[0]["cache_hits"], 1)
            self.assertEqual(embed.await_count, 1)
            await second.vectors("west", "销售额", report)
            self.assertEqual(report.call_args.args[0]["cache_hits"], 0)
            self.assertEqual(embed.await_count, 2)
        self.assertEqual(len({key for key, _ in keys_written}), 2)
        self.assertTrue(
            all("销售额" not in key and ttl == 60 for key, ttl in keys_written)
        )
        self.assertEqual(json.loads(next(iter(entries.values()))), [0.5, 0.6])

    async def test_connection_failure_recomputes_vectors(self):
        client = MagicMock(spec=Redis)
        client.mget = AsyncMock(side_effect=ConnectionError("unavailable"))
        async with httpx.AsyncClient() as http:
            retriever = HybridRetriever(http, RedisEmbeddingCache(client, 60, "test"))
            retriever.embed = AsyncMock(return_value=[[1.0]])
            report = AsyncMock()
            with self.assertLogs("app.agent.embedding_cache", level="WARNING"):
                self.assertEqual(
                    await retriever.vectors("east", "销量", report), [[1.0]]
                )
            report.assert_awaited_once_with(
                {"kind": "embedding", "cache_hits": 0, "cache_lookups": 1}
            )
            client.pipeline.assert_not_called()

    @unittest.skipUnless(
        os.getenv("SHOP_TEST_REDIS_URL"), "requires a test Redis server"
    )
    async def test_real_redis_shares_vectors_across_connections(self):
        url = os.environ["SHOP_TEST_REDIS_URL"]
        namespace = f"shopkeeper-test:{uuid4()}"
        query = ("demo", "embedding-v1", "query-v1", "销售额")
        async with Redis.from_url(url) as first, Redis.from_url(url) as second:
            writer = RedisEmbeddingCache(first, 60, namespace)
            reader = RedisEmbeddingCache(second, 60, namespace)
            try:
                self.assertEqual(await reader.get_many([query]), {})
                await writer.put_many({query: [0.4, 0.25]})
                self.assertEqual(await reader.get_many([query]), {query: [0.4, 0.25]})
                self.assertGreater(await second.ttl(reader.key(query)), 0)
            finally:
                await first.delete(writer.key(query))
