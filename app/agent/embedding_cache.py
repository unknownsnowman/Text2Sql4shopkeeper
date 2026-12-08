"""Bounded embedding caches for local and shared deployments."""

import asyncio
import hashlib
import json
import logging
import math
from collections import OrderedDict
from time import monotonic

from redis.asyncio import Redis
from redis.exceptions import RedisError

logger = logging.getLogger(__name__)


class LocalEmbeddingCache:
    def __init__(self):
        self.entries = OrderedDict()

    async def get_many(self, keys):
        results = {}
        for key in keys:
            if key in self.entries:
                self.entries.move_to_end(key)
                results[key] = self.entries[key]
        return results

    async def put_many(self, vectors):
        for key, vector in vectors.items():
            self.entries[key] = vector
            self.entries.move_to_end(key)
        while len(self.entries) > 2048:
            self.entries.popitem(last=False)


class RedisEmbeddingCache:
    def __init__(self, client: Redis, ttl_seconds: int, namespace: str):
        if ttl_seconds <= 0:
            raise ValueError("SHOP_REDIS_EMBEDDING_TTL_SECONDS must be positive")
        self.client = client
        self.ttl_seconds = ttl_seconds
        self.prefix = f"{namespace}:embedding:v1:"
        self.retry_at = 0.0

    def key(self, parts):
        digest = hashlib.sha256(
            json.dumps(parts, ensure_ascii=False).encode()
        ).hexdigest()
        return self.prefix + digest

    def unavailable(self, error):
        self.retry_at = monotonic() + 2
        logger.warning(
            "Redis embedding cache unavailable (%s); recomputing cache misses",
            type(error).__name__,
        )

    async def get_many(self, keys):
        if not keys or monotonic() < self.retry_at:
            return {}
        try:
            async with asyncio.timeout(0.25):
                values = await self.client.mget([self.key(key) for key in keys])
        except (RedisError, OSError, TimeoutError) as error:
            self.unavailable(error)
            return {}
        results = {}
        for key, payload in zip(keys, values, strict=True):
            if payload is None:
                continue
            try:
                vector = json.loads(payload)
                if (
                    isinstance(vector, list)
                    and vector
                    and all(
                        type(item) in (int, float) and math.isfinite(item)
                        for item in vector
                    )
                ):
                    results[key] = vector
            except ValueError, OverflowError:
                continue
        return results

    async def put_many(self, vectors):
        if not vectors or monotonic() < self.retry_at:
            return
        try:
            async with asyncio.timeout(0.25):
                async with self.client.pipeline(transaction=False) as pipe:
                    for key, vector in vectors.items():
                        pipe.set(self.key(key), json.dumps(vector), ex=self.ttl_seconds)
                    await pipe.execute()
        except (RedisError, OSError, TimeoutError) as error:
            self.unavailable(error)
