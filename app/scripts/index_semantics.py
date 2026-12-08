"""Publish one immutable semantic catalog version to the online retrieval indexes."""

import argparse
import asyncio
import json
from pathlib import Path
from uuid import NAMESPACE_URL, uuid5

from dotenv import load_dotenv

from app.agent.retrieval import HybridRetriever
from app.core.internal_http import internal_http_client


def document_id(scope, *parts):
    return str(uuid5(NAMESPACE_URL, json.dumps([scope, *parts], sort_keys=True)))


async def publish(catalog, tenant):
    scope = {"tenant": tenant, "dataset": catalog["id"], "version": catalog["version"]}
    async with internal_http_client(timeout=60) as http:
        backend = HybridRetriever(http)
        for kind in ("dimensions", "metrics"):
            items = catalog[kind]
            vectors = await backend.embed(
                [
                    " ".join(
                        [
                            key,
                            item["label"],
                            *item.get("aliases", []),
                            item.get("definition", ""),
                        ]
                    )
                    for key, item in items.items()
                ]
            )
            url = f"{backend.qdrant}/collections/shop_{kind}"
            existing = await http.get(url)
            if existing.status_code == 404:
                created = await http.put(
                    url,
                    json={
                        "vectors": {"size": len(vectors[0]), "distance": "Cosine"},
                    },
                )
                created.raise_for_status()
            else:
                existing.raise_for_status()
            response = await http.put(
                url + "/points?wait=true",
                json={
                    "points": [
                        {
                            "id": document_id(scope, kind, key),
                            "vector": vector,
                            "payload": {**scope, "id": key},
                        }
                        for key, vector in zip(items, vectors, strict=True)
                    ]
                },
            )
            response.raise_for_status()

        index = backend.es + "/shop_values"
        status = await http.head(index)
        if status.status_code == 404:
            created = await http.put(
                index,
                json={
                    "mappings": {
                        "properties": {
                            key: {"type": "keyword"}
                            for key in (*scope, "dimension", "value", "pair")
                        }
                        | {"text": {"type": "text", "analyzer": "ik_max_word"}}
                    }
                },
            )
            created.raise_for_status()
        else:
            status.raise_for_status()
        lines = []
        for key, dimension in catalog["dimensions"].items():
            for value in dimension.get("values", []):
                lines.extend(
                    [
                        {"index": {"_id": document_id(scope, key, value)}},
                        {
                            **scope,
                            "dimension": key,
                            "value": value,
                            "text": value,
                            "pair": json.dumps([key, value], ensure_ascii=False),
                        },
                    ]
                )
        if lines:
            response = await http.post(
                index + "/_bulk?refresh=wait_for",
                content="".join(
                    json.dumps(line, ensure_ascii=False) + "\n" for line in lines
                ),
                headers={"Content-Type": "application/x-ndjson"},
            )
            response.raise_for_status()
            if response.json()["errors"]:
                raise RuntimeError("Elasticsearch reported index errors")


if __name__ == "__main__":
    load_dotenv(Path(__file__).resolve().parents[2] / ".env")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, default=Path("semantic/orders.json"))
    parser.add_argument("--tenant", default="demo")
    args = parser.parse_args()
    asyncio.run(
        publish(json.loads(args.catalog.read_text(encoding="utf-8")), args.tenant)
    )
