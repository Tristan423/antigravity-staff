"""FastAPI application entry point with Bearer auth middleware and POST /v1/agent/tick."""

from __future__ import annotations

import hmac
from collections.abc import Awaitable, Callable

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from pydantic import ValidationError
from starlette.datastructures import UploadFile

from app.config import Settings
from app.planner.simcity_actions import build_idempotent_wait
from app.planner.state_machine import StateMachine
from app.schemas import (
    PROTOCOL_VERSION,
    CaptureOptions,
    HealthResponse,
    TickMeta,
    TickResponse,
)
from app.storage.state_store import StateStore
from app.vision.template_matcher import TemplateMatcher
from app.vision.vlm_fallback import VlmFallbackProvider, build_vlm_fallback


def create_app(
    settings: Settings | None = None,
    state_store: StateStore | None = None,
    template_matcher: TemplateMatcher | None = None,
    vlm_fallback: VlmFallbackProvider | None = None,
) -> FastAPI:
    cfg = settings or Settings()
    matcher = template_matcher or TemplateMatcher(templates_dir=cfg.templates_dir)
    resolved_vlm = vlm_fallback if vlm_fallback is not None else build_vlm_fallback(cfg)
    store_holder: dict[str, StateStore | None] = {"store": state_store}
    machine_holder: dict[str, StateMachine | None] = {"machine": None}

    def get_store() -> StateStore:
        store = store_holder["store"]
        if store is None:
            store = StateStore(db_path=cfg.db_path)
            store_holder["store"] = store
        return store

    def get_state_machine() -> StateMachine:
        machine = machine_holder["machine"]
        if machine is None:
            machine = StateMachine(
                store=get_store(),
                settings=cfg,
                vlm_fallback=resolved_vlm,
            )
            machine_holder["machine"] = machine
        return machine

    application = FastAPI(title="SimCity Auto Brain", version="0.4.0")
    application.state.settings = cfg
    application.state.template_matcher = matcher

    @application.middleware("http")
    async def bearer_auth_middleware(
        request: Request,
        call_next: Callable[[Request], Awaitable[Response]],
    ) -> Response:
        if request.url.path.startswith("/v1/"):
            expected_token = cfg.api_token.strip()
            if not expected_token:
                return JSONResponse(
                    status_code=401,
                    content={"detail": "Server API_TOKEN is not configured"},
                )

            auth_header = request.headers.get("Authorization", "")
            if not auth_header.startswith("Bearer "):
                return JSONResponse(
                    status_code=401,
                    content={"detail": "Missing or malformed Authorization Bearer header"},
                )

            provided_token = auth_header[len("Bearer ") :].strip()
            if not provided_token or not hmac.compare_digest(provided_token, expected_token):
                return JSONResponse(
                    status_code=403,
                    content={"detail": "Invalid Bearer token"},
                )

        return await call_next(request)

    @application.get("/health", response_model=HealthResponse)
    def health() -> HealthResponse:
        """Protocol v1 liveness and version check (public, no Bearer token required)."""
        return HealthResponse(status="ok", protocol_version=PROTOCOL_VERSION)

    @application.post("/v1/agent/tick", response_model=TickResponse)
    async def agent_tick(request: Request) -> TickResponse:
        """
        Core stateless tick endpoint (SPEC Section 4.1 & 4.5).
        Accepts multipart/form-data:
          - Part 1: meta (application/json string or file upload)
          - Part 2: frame (optional image/webp file upload)
        """
        form = await request.form()
        raw_meta = form.get("meta")
        if raw_meta is None:
            raise HTTPException(status_code=422, detail="Missing required multipart part 'meta'")

        if isinstance(raw_meta, UploadFile):
            meta_text = (await raw_meta.read()).decode("utf-8", errors="strict")
        else:
            meta_text = str(raw_meta)

        try:
            meta = TickMeta.model_validate_json(meta_text)
        except ValidationError as exc:
            raise HTTPException(status_code=422, detail=exc.errors()) from exc

        raw_frame = form.get("frame")
        frame_bytes: bytes | None = None
        if isinstance(raw_frame, UploadFile):
            data = await raw_frame.read()
            if data:
                frame_bytes = data
        elif isinstance(raw_frame, (bytes, bytearray)) and raw_frame:
            frame_bytes = bytes(raw_frame)

        store = get_store()
        accepted, _ = store.check_and_update_seq_id(meta.device_id, meta.seq_id)
        if not accepted:
            return TickResponse(
                protocol_version=PROTOCOL_VERSION,
                action_id=f"act_dup_{meta.seq_id}",
                state_label="DUPLICATE_SEQ",
                actions=build_idempotent_wait(1500),
                next_tick_delay_ms=1500,
                capture_options=CaptureOptions(),
            )

        perception = matcher.analyze_frame(frame_bytes)
        return get_state_machine().decide(
            meta=meta,
            perception=perception,
            frame_bytes=frame_bytes,
        )

    return application


app = create_app()
