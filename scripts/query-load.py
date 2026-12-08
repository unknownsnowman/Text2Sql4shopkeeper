"""Measure fixed-concurrency query throughput and end-to-end latency."""

import argparse
import asyncio
import json
import math
import time
from collections import Counter
from itertools import cycle
from pathlib import Path

import httpx

TERMINAL = {"succeeded", "failed", "unsupported", "needs_clarification", "cancelled"}
ROOT = Path(__file__).resolve().parents[1]


def row_counts(rows):
    return Counter(tuple(sorted(row.items())) for row in rows)


async def measure(client, cases, concurrency, warmup, duration, timeout):
    selected = cycle(cases)
    samples = []
    window_start = time.monotonic() + warmup
    window_end = window_start + duration

    async def worker():
        while (started := time.monotonic()) < window_end:
            name, question, expected = next(selected)
            status = "failed"
            query_id = None
            try:
                async with asyncio.timeout(timeout):
                    response = await client.post(
                        "/api/v1/queries", json={"query": question}
                    )
                    response.raise_for_status()
                    query_id = response.json()["queryId"]
                    while True:
                        response = await client.get(f"/api/v1/queries/{query_id}")
                        response.raise_for_status()
                        result = response.json()
                        status = result["status"]
                        if status in TERMINAL:
                            if status == "succeeded":
                                rows = result["events"][-1].get("data")
                                if (
                                    not isinstance(rows, list)
                                    or row_counts(rows) != expected
                                ):
                                    status = "result_mismatch"
                            break
                        await asyncio.sleep(0.5)
            except httpx.HTTPStatusError as error:
                status = f"http_{error.response.status_code}"
            except httpx.TimeoutException, TimeoutError:
                status = "timeout"
            except httpx.RequestError:
                status = "transport_error"
            except TypeError, ValueError, KeyError, IndexError, AttributeError:
                status = "invalid_response"

            completed = time.monotonic()
            if started >= window_start:
                samples.append(
                    {
                        "case": name,
                        "query_id": query_id,
                        "status": status,
                        "elapsed_s": completed - started,
                        "completed_in_window": completed < window_end,
                        "completed_at_s": completed - window_start,
                    }
                )
            if status == "timeout" and query_id:
                # Let the service release the timed-out task before replacing it.
                try:
                    await client.post(f"/api/v1/queries/{query_id}/cancel", timeout=2)
                except httpx.HTTPError:
                    pass

    await asyncio.gather(*(worker() for _ in range(concurrency)))
    return samples


def summarize(samples, duration):
    statuses = Counter(sample["status"] for sample in samples)
    successful = [sample for sample in samples if sample["status"] == "succeeded"]
    durations = sorted(sample["elapsed_s"] for sample in successful)

    def percentile(p):
        return (
            round(durations[math.ceil(len(durations) * p) - 1], 3)
            if durations
            else None
        )

    in_window = [sample for sample in successful if sample["completed_in_window"]]
    buckets = []
    for start in range(0, duration, 30):
        end = min(start + 30, duration)
        completed = sum(start <= sample["completed_at_s"] < end for sample in in_window)
        buckets.append(
            {
                "start_s": start,
                "end_s": end,
                "successful_per_s": round(completed / (end - start), 3),
            }
        )
    return {
        "requests": len(samples),
        "statuses": dict(statuses),
        "success_pct": round(100 * len(successful) / len(samples), 2)
        if samples
        else None,
        "successful_per_s": round(len(in_window) / duration, 3),
        "throughput_by_window": buckets,
        "p50_success_s": percentile(0.50),
        "p95_success_s": percentile(0.95),
        "p95_sample_count": len(durations),
    }


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--api", required=True, help="local Vite origin; sends real model requests"
    )
    parser.add_argument(
        "--baseline", type=Path, default=ROOT / "data/query-smoke-baseline.json"
    )
    parser.add_argument("--concurrency", type=int, default=2)
    parser.add_argument(
        "--warmup", type=int, default=30, help="unmeasured warmup seconds"
    )
    parser.add_argument(
        "--duration", type=int, default=180, help="measurement window in seconds"
    )
    parser.add_argument(
        "--timeout", type=int, default=90, help="deadline per query in seconds"
    )
    parser.add_argument(
        "--only", action="append", help="case ID; repeat to select multiple"
    )
    parser.add_argument("--output", type=Path, required=True, help="JSON report path")
    args = parser.parse_args()
    if httpx.URL(args.api).host not in {"127.0.0.1", "localhost", "::1"}:
        parser.error("--api must address the local Vite origin")
    if min(args.concurrency, args.duration, args.timeout) < 1 or args.warmup < 0:
        parser.error(
            "concurrency, duration and timeout must be positive; warmup can be zero"
        )

    baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
    available = {
        item["id"]: item for item in baseline if item["expected_status"] == "succeeded"
    }
    names = args.only or ["q2-regions", "q2-totals", "q2-top-products", "q3-empty"]
    unknown = set(names).difference(available)
    if unknown:
        parser.error(
            "case missing or not a successful baseline: " + ", ".join(sorted(unknown))
        )
    cases = [
        (
            name,
            available[name]["question"],
            row_counts(available[name]["expected_rows"]),
        )
        for name in names
    ]
    print(
        f"Concurrency {args.concurrency}; warmup {args.warmup}s; measure {args.duration}s",
        flush=True,
    )
    async with httpx.AsyncClient(
        base_url=args.api, trust_env=False, timeout=8
    ) as client:
        response = await client.get("/api/v1/session")
        response.raise_for_status()
        if response.json().get("oidc"):
            parser.error(
                "this runner requires the local Vite proxy with development token authentication"
            )
        samples = await measure(
            client, cases, args.concurrency, args.warmup, args.duration, args.timeout
        )
    summary = summarize(samples, args.duration)
    report = {
        "configuration": {
            "concurrency": args.concurrency,
            "warmup_s": args.warmup,
            "duration_s": args.duration,
            "cases": names,
        },
        "summary": summary,
        "samples": samples,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary, indent=2))
    print(f"Report: {args.output}")
    return int(
        not samples or any(sample["status"] != "succeeded" for sample in samples)
    )


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
