"""Generate natural-language query cases and verify them against local MySQL."""

import argparse
import json
import subprocess
import time
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
Q1 = (20250101, 20250401)
Q2 = (20250401, 20250701)
Q3 = (20250701, 20251001)
DIMENSIONS = {
    "region": "r.region_name",
    "category": "p.category",
    "product": "p.product_name",
    "member_level": "c.member_level",
    "order_date": "o.date_id",
}
METRICS = {
    "gmv": "SUM(CAST(o.order_amount AS DECIMAL(18,2)))",
    "aov": "ROUND(AVG(CAST(o.order_amount AS DECIMAL(18,2))), 2)",
    "units_sold": "SUM(o.order_quantity)",
    "order_count": "COUNT(*)",
}
JOINS = """
FROM dw.fact_order o
JOIN dw.dim_region r ON o.region_id = r.region_id
JOIN dw.dim_customer c ON o.customer_id = c.customer_id
JOIN dw.dim_product p ON o.product_id = p.product_id
"""


@dataclass(frozen=True)
class Case:
    name: str
    question: str
    sql: str | None = None
    columns: tuple[str, ...] = ()
    sort: tuple[str, str] | None = None


def literal(value):
    return f"CONVERT(0x{value.encode('utf-8').hex()} USING utf8mb4) COLLATE utf8mb4_general_ci"


def generate(catalog, regions):
    scope = ", ".join(map(literal, regions))
    fields = {**DIMENSIONS, **METRICS}

    def case(
        name,
        question,
        *,
        metrics=("gmv",),
        dimensions=(),
        period=Q2,
        filters=(),
        sort=None,
        limit=500,
    ):
        start, end = period
        columns = (*dimensions, *metrics)
        conditions = [
            f"o.date_id >= {start}",
            f"o.date_id < {end}",
            f"r.region_name IN ({scope})",
            *(f"{DIMENSIONS[field]} = {literal(value)}" for field, value in filters),
        ]
        clauses = [
            "SELECT " + ", ".join(f"{fields[key]} AS {key}" for key in columns),
            JOINS,
            "WHERE " + " AND ".join(conditions),
        ]
        if dimensions:
            groups = [DIMENSIONS[key] for key in dimensions]
            if "product" in dimensions:
                groups.append("o.product_id")
            clauses.append("GROUP BY " + ", ".join(groups))
        ordering = [f"{sort[0]} {sort[1]}"] if sort else []
        ordering.extend(key for key in dimensions if not sort or key != sort[0])
        if ordering:
            clauses.append("ORDER BY " + ", ".join(ordering))
        clauses.append(f"LIMIT {limit}")
        return Case(name, question, " ".join(clauses), columns, sort)

    cases = [
        case(
            "q1-regions",
            "统计 2025 年第一季度各大区的 GMV，按 GMV 降序",
            period=Q1,
            dimensions=("region",),
            sort=("gmv", "DESC"),
        ),
        case(
            "q2-regions",
            "统计 2025 年第二季度各大区的 GMV，按 GMV 降序",
            dimensions=("region",),
            sort=("gmv", "DESC"),
        ),
        case(
            "q2-regions-asc",
            "统计 2025 年第二季度各大区成交额，按成交额从低到高排序",
            dimensions=("region",),
            sort=("gmv", "ASC"),
        ),
        case(
            "q2-totals",
            "统计 2025 年第二季度的 GMV、订单数、销量和平均订单金额",
            metrics=("gmv", "order_count", "units_sold", "aov"),
        ),
        case(
            "q2-aov",
            "统计 2025 年第二季度各大区的客单价和订单量，按客单价降序",
            dimensions=("region",),
            metrics=("aov", "order_count"),
            sort=("aov", "DESC"),
        ),
        case(
            "q2-members",
            "统计 2025 年第二季度各会员等级的 GMV 和订单数，按 GMV 降序",
            dimensions=("member_level",),
            metrics=("gmv", "order_count"),
            sort=("gmv", "DESC"),
        ),
        case(
            "q2-top-products",
            "查询 2025 年第二季度销售额最高的前 5 个商品，按销售额降序",
            dimensions=("product",),
            sort=("gmv", "DESC"),
            limit=5,
        ),
        case(
            "q2-cross",
            "统计 2025 年第二季度按大区和商品品类分组的销售额和销量",
            dimensions=("region", "category"),
            metrics=("gmv", "units_sold"),
        ),
        case(
            "q2-days",
            "统计 2025 年 4 月 1 日至 4 月 7 日每天的订单数，按日期升序",
            period=(20250401, 20250408),
            dimensions=("order_date",),
            metrics=("order_count",),
            sort=("order_date", "ASC"),
        ),
        case(
            "q3-empty",
            "统计 2025 年第三季度各大区的 GMV，按 GMV 降序",
            period=Q3,
            dimensions=("region",),
            sort=("gmv", "DESC"),
        ),
        case(
            "q3-count-zero",
            "统计 2025 年第三季度的订单数",
            period=Q3,
            metrics=("order_count",),
        ),
        Case("unsupported-profit", "统计 2025 年第二季度各大区的毛利润和毛利率。"),
        Case("unsupported-status", "统计 2025 年第二季度的已退款订单数。"),
    ]
    for name, text, bounds in [
        ("q1-boundary", "3 月 31 日", (20250331, 20250401)),
        ("q2-first-day", "4 月 1 日", (20250401, 20250402)),
        ("q2-last-day", "6 月 30 日", (20250630, 20250701)),
    ]:
        cases.append(
            case(
                name,
                f"统计 2025 年 {text}的订单数和销售额",
                period=bounds,
                metrics=("order_count", "gmv"),
            )
        )
    for month, bounds in enumerate(
        [(20250401, 20250501), (20250501, 20250601), (20250601, 20250701)], 4
    ):
        cases.append(
            case(
                f"m{month}-categories",
                f"统计 2025 年 {month} 月各商品品类的销量和销售额，按销售额降序",
                period=bounds,
                dimensions=("category",),
                metrics=("units_sold", "gmv"),
                sort=("gmv", "DESC"),
            )
        )
    for index, region in enumerate(regions, 1):
        cases.append(
            case(
                f"q2-region-{index}",
                f"统计 {region}地区 2025 年第二季度的成交总额和订单数量",
                filters=(("region", region),),
                metrics=("gmv", "order_count"),
            )
        )
    values = catalog["dimensions"]
    member, category = (
        values[key]["values"][0] for key in ("member_level", "category")
    )
    cases.append(
        case(
            "q2-filter-mix",
            f"统计 2025 年第二季度{regions[0]}地区，{member}会员购买{category}的订单数与销售额",
            filters=(
                ("region", regions[0]),
                ("member_level", member),
                ("category", category),
            ),
            metrics=("order_count", "gmv"),
        )
    )
    return cases


def baselines(cases, docker):
    statements = []
    for case in cases:
        if case.sql:
            columns = ", ".join(f"checked.{column}" for column in case.columns)
            statements.extend(
                [
                    f"SELECT 'case:{case.name}';",
                    f"SELECT JSON_ARRAY({columns}) FROM ({case.sql}) AS checked;",
                ]
            )
    if not statements:
        return {}
    statements.insert(0, "START TRANSACTION READ ONLY;")
    statements.append("ROLLBACK;")
    result = subprocess.run(
        [
            docker,
            "compose",
            "-f",
            "docker/docker-compose.yaml",
            "exec",
            "-T",
            "mysql",
            "sh",
            "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -u root --batch --raw --skip-column-names --default-character-set=utf8mb4',
        ],
        cwd=ROOT,
        input="\n".join(statements).encode(),
        capture_output=True,
        timeout=45,
    )
    if result.returncode:
        raise RuntimeError(result.stderr.decode("utf-8", errors="replace"))
    expected = {}
    for line in result.stdout.decode("utf-8").splitlines():
        if line.startswith("case:"):
            rows = expected[line.removeprefix("case:")] = []
        else:
            rows.append(json.loads(line))
    return expected


def matches(case, status, expected_rows, event):
    if case.sql is None:
        return status == "unsupported" and event.get("type") != "result"
    data = event.get("data")
    if status != "succeeded" or not isinstance(data, list):
        return False
    if any(not isinstance(row, dict) or set(row) != set(case.columns) for row in data):
        return False
    actual = [tuple(row[column] for column in case.columns) for row in data]
    if Counter(actual) != Counter(map(tuple, expected_rows)):
        return False
    if case.sort:
        column, direction = case.sort
        ordered = [row[column] for row in data]
        return ordered == sorted(ordered, reverse=direction == "DESC")
    return True


def run_api(base_url, cases, expected, timeout):
    terminal = {
        "succeeded",
        "failed",
        "unsupported",
        "needs_clarification",
        "cancelled",
    }
    results = {}
    with httpx.Client(base_url=base_url, timeout=8, trust_env=False) as client:
        for case in cases:
            query_id = None
            started = time.monotonic()
            try:
                response = client.post("/api/v1/queries", json={"query": case.question})
                response.raise_for_status()
                query_id = response.json()["queryId"]
                while time.monotonic() - started < timeout:
                    response = client.get(f"/api/v1/queries/{query_id}")
                    response.raise_for_status()
                    query = response.json()
                    if query["status"] in terminal:
                        break
                    time.sleep(0.5)
                else:
                    client.post(f"/api/v1/queries/{query_id}/cancel").raise_for_status()
                    raise TimeoutError("query deadline exceeded")
                event = query["events"][-1] if query.get("events") else {}
                passed = matches(case, query["status"], expected.get(case.name), event)
                result = {
                    "pass": passed,
                    "status": query["status"],
                    "queryId": query_id,
                }
                if not passed:
                    result["event"] = {
                        key: event[key]
                        for key in ("type", "message", "data")
                        if key in event
                    }
            except (httpx.HTTPError, TimeoutError) as error:
                result = {"pass": False, "status": str(error), "queryId": query_id}
            results[case.name] = result
            print(
                f"{'PASS' if result['pass'] else 'FAIL'} {case.name} {result['status']}",
                flush=True,
            )
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--docker", default="docker", help="Docker CLI executable")
    parser.add_argument("--output", type=Path, help="JSON report file")
    parser.add_argument(
        "--only", action="append", help="run the given case ID; repeat to select more"
    )
    parser.add_argument(
        "--region", action="append", help="limit baselines to Java's authorized regions"
    )
    parser.add_argument("--api", help="run live queries through a local Vite origin")
    parser.add_argument(
        "--timeout", type=int, default=45, help="per-query deadline in seconds"
    )
    args = parser.parse_args()
    catalog = json.loads((ROOT / "semantic/orders.json").read_text(encoding="utf-8"))
    available = catalog["dimensions"]["region"]["values"]
    regions = list(dict.fromkeys(args.region or available))
    if not set(regions).issubset(available):
        parser.error("unsupported region")
    if args.api and httpx.URL(args.api).host not in {"127.0.0.1", "localhost", "::1"}:
        parser.error("--api must address the local Vite origin")
    cases = generate(catalog, regions)
    if args.only:
        selected = set(args.only)
        unknown = selected.difference(case.name for case in cases)
        if unknown:
            parser.error("unknown case IDs: " + ", ".join(sorted(unknown)))
        cases = [case for case in cases if case.name in selected]
    expected = baselines(cases, args.docker)
    results = run_api(args.api, cases, expected, args.timeout) if args.api else {}
    report = [
        {
            "id": case.name,
            "question": case.question,
            "expected_status": "succeeded" if case.sql else "unsupported",
            "expected_rows": [
                dict(zip(case.columns, row, strict=True)) for row in expected[case.name]
            ]
            if case.sql
            else None,
            **({"actual": results[case.name]} if args.api else {}),
        }
        for case in cases
    ]
    payload = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(payload + "\n", encoding="utf-8")
        print(f"Report: {args.output}")
    else:
        print(payload)
    if args.api:
        print(f"Passed {sum(item['pass'] for item in results.values())}/{len(cases)}")
        return int(not all(item["pass"] for item in results.values()))
    print(
        f"MySQL baselines: {len(expected)}; unsupported cases: {len(cases) - len(expected)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
