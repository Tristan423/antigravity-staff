"""End-to-end integration tests for POST /v1/agent/tick: Bearer auth, multipart, idempotency, and OpenCV matching."""

from __future__ import annotations

import json

import cv2
import numpy as np
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.planner.state_machine import TEMPLATE_POPUP_CLOSE_X
from app.schemas import TickResponse
from app.storage.state_store import StateStore
from app.vision.template_matcher import TemplateMatcher


def _meta_json(seq_id: int = 1, device_id: str = "pixel-simcity-01") -> str:
    return json.dumps(
        {
            "protocol_version": "1.0",
            "device_id": device_id,
            "seq_id": seq_id,
            "timestamp_ms": 1765440000000,
            "screen": {
                "phys_w": 1080,
                "phys_h": 2400,
                "capture_w": 324,
                "capture_h": 720,
                "rotation": 90,
            },
            "battery_pct": 82,
            "last_action_result": {
                "action_id": None if seq_id == 1 else f"act_{seq_id - 1}",
                "status": "NONE" if seq_id == 1 else "OK",
                "executed_count": 0 if seq_id == 1 else 1,
                "elapsed_ms": 0 if seq_id == 1 else 520,
                "error_code": None,
            },
        }
    )


def _synthetic_popup_frame_and_template() -> tuple[bytes, np.ndarray]:
    rng = np.random.default_rng(99)
    frame = rng.integers(20, 70, size=(120, 240, 3), dtype=np.uint8)
    tmpl = np.zeros((24, 24, 3), dtype=np.uint8)
    cv2.line(tmpl, (3, 3), (20, 20), (255, 255, 255), thickness=3)
    cv2.line(tmpl, (20, 3), (3, 20), (255, 255, 255), thickness=3)
    frame[12:36, 192:216] = tmpl
    ok, encoded = cv2.imencode(".webp", frame, [cv2.IMWRITE_WEBP_QUALITY, 95])
    assert ok is True
    return encoded.tobytes(), tmpl


def test_bearer_auth_enforced_on_v1_but_not_health() -> None:
    store = StateStore(":memory:")
    app = create_app(
        settings=Settings(api_token="test-secret-token", db_path=":memory:"),
        state_store=store,
    )
    client = TestClient(app)

    # /health stays public without Authorization header.
    health_resp = client.get("/health")
    assert health_resp.status_code == 200
    assert health_resp.json() == {"status": "ok", "protocol_version": "1.0"}

    # Missing header -> 401.
    no_auth = client.post("/v1/agent/tick", data={"meta": _meta_json(1)})
    assert no_auth.status_code == 401

    # Wrong token -> 403.
    bad_auth = client.post(
        "/v1/agent/tick",
        headers={"Authorization": "Bearer wrong-token"},
        data={"meta": _meta_json(1)},
    )
    assert bad_auth.status_code == 403
    store.close()


def test_unset_server_token_fails_closed_with_401() -> None:
    store = StateStore(":memory:")
    app = create_app(
        settings=Settings(api_token="", db_path=":memory:"),
        state_store=store,
    )
    client = TestClient(app)
    resp = client.post(
        "/v1/agent/tick",
        headers={"Authorization": "Bearer anything"},
        data={"meta": _meta_json(1)},
    )
    assert resp.status_code == 401
    store.close()


def test_tick_multipart_webp_matches_template_and_guards_duplicate_seq_id() -> None:
    webp_bytes, close_tmpl = _synthetic_popup_frame_and_template()
    store = StateStore(":memory:")
    matcher = TemplateMatcher()
    matcher.register_template(TEMPLATE_POPUP_CLOSE_X, close_tmpl, threshold=0.80)

    app = create_app(
        settings=Settings(api_token="phase3-token", db_path=":memory:"),
        state_store=store,
        template_matcher=matcher,
    )
    client = TestClient(app)
    headers = {"Authorization": "Bearer phase3-token"}

    # Simulates OkHttp MultipartBody: Part 1 meta (no filename, application/json) + Part 2 frame (image/webp).
    first = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=10), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert first.status_code == 200
    parsed = TickResponse.model_validate(first.json())
    assert parsed.state_label == "POPUP_CLEAR"
    assert parsed.actions[0].type == "TAP"
    assert abs(parsed.actions[0].pos[0] - (204.0 / 240.0)) < 0.02
    assert abs(parsed.actions[0].pos[1] - (24.0 / 120.0)) < 0.02

    # Duplicate seq_id=10 must return safe WAIT(1500) without re-executing popup tap.
    dup = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=10), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert dup.status_code == 200
    dup_parsed = TickResponse.model_validate(dup.json())
    assert dup_parsed.state_label == "DUPLICATE_SEQ"
    assert len(dup_parsed.actions) == 1
    assert dup_parsed.actions[0].type == "WAIT"
    assert dup_parsed.actions[0].duration_ms == 1500

    # Rolled-back seq_id=9 also returns safe WAIT(1500).
    rollback = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={"meta": ("meta.json", _meta_json(seq_id=9), "application/json")},
    )
    assert rollback.status_code == 200
    rb_parsed = TickResponse.model_validate(rollback.json())
    assert rb_parsed.state_label == "DUPLICATE_SEQ"
    assert rb_parsed.actions[0].type == "WAIT"
    assert rb_parsed.actions[0].duration_ms == 1500
    store.close()


def test_tick_rejects_missing_or_invalid_meta_with_422() -> None:
    store = StateStore(":memory:")
    app = create_app(
        settings=Settings(api_token="phase3-token", db_path=":memory:"),
        state_store=store,
    )
    client = TestClient(app)
    headers = {"Authorization": "Bearer phase3-token"}

    missing = client.post("/v1/agent/tick", headers=headers, files={"frame": ("a.webp", b"x", "image/webp")})
    assert missing.status_code == 422

    invalid = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={"meta": (None, '{"protocol_version":"9.9"}', "application/json")},
    )
    assert invalid.status_code == 422
    store.close()
