"""Trace context and span names for the planning service."""

import json
import logging
import os
from datetime import UTC, datetime

from opentelemetry import trace
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.sdk.trace.sampling import ParentBased, TraceIdRatioBased

tracer = trace.get_tracer("shopkeeper.agent")


class JsonFormatter(logging.Formatter):
    def format(self, record):
        return json.dumps(
            {
                "timestamp": datetime.fromtimestamp(record.created, UTC).isoformat(),
                "service": "shopkeeper-agent",
                "level": record.levelname,
                "event": record.getMessage(),
                **getattr(record, "fields", {}),
            },
            ensure_ascii=False,
        )


def event_logger():
    logger = logging.getLogger("shopkeeper.agent")
    logger.setLevel(os.getenv("SHOP_LOG_LEVEL", "INFO"))
    handler = logging.StreamHandler()
    handler.setFormatter(JsonFormatter())
    logger.handlers[:] = [handler]
    logger.propagate = False
    return logger


def configure():
    provider = TracerProvider(
        resource=Resource.create({"service.name": "shopkeeper-agent"}),
        sampler=ParentBased(
            TraceIdRatioBased(float(os.getenv("SHOP_TRACE_SAMPLE_RATE", "0.1")))
        ),
    )
    if os.getenv("SHOP_OTLP_ENABLED", "").lower() == "true":
        provider.add_span_processor(
            BatchSpanProcessor(
                OTLPSpanExporter(
                    endpoint=os.getenv(
                        "SHOP_OTLP_TRACES_URL", "http://127.0.0.1:4318/v1/traces"
                    ),
                )
            )
        )
    trace.set_tracer_provider(provider)
    return provider
