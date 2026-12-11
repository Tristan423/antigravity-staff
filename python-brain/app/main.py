"""FastAPI entry point for python-brain (Phase 1: health endpoint only)."""

from fastapi import FastAPI

from app.schemas import PROTOCOL_VERSION, HealthResponse

app = FastAPI(title="SimCity Auto Brain", version="0.1.0")


@app.get("/health", response_model=HealthResponse)
def health() -> HealthResponse:
    """Protocol v1 liveness and version check."""
    return HealthResponse(status="ok", protocol_version=PROTOCOL_VERSION)
