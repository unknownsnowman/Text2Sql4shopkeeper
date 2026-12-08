"""HTTP client for internal services running locally or on another host."""

import httpx


def internal_http_client(*, timeout: float) -> httpx.AsyncClient:
    # A None mount uses the client's direct transport, including when Windows
    # supplies a system proxy for the HTTP and HTTPS schemes.
    return httpx.AsyncClient(
        timeout=timeout,
        mounts={
            "all://127.0.0.1": None,
            "all://localhost": None,
            "all://[::1]": None,
        },
    )
