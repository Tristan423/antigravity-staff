"""End-to-end integration tests for POST /v1/agent/tick: Bearer auth, multipart, idempotency, and OpenCV matching."""

from __future__ import annotations

import json
from pathlib import Path

import cv2
import numpy as np
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.planner.state_machine import TEMPLATE_POPUP_CLOSE_X
from app.schemas import TickResponse
from app.storage.state_store import StateStore
from app.vision.template_matcher import TemplateMatcher


def _meta_json(
    seq_id: int = 1,
    device_id: str = "pixel-simcity-01",
    timestamp_ms: int = 1765440000000,
) -> str:
    return json.dumps(
        {
            "protocol_version": "1.0",
            "device_id": device_id,
            "seq_id": seq_id,
            "timestamp_ms": timestamp_ms,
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


def test_debug_save_frames_disabled_by_default_writes_nothing(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("DEBUG_SAVE_FRAMES_DIR", raising=False)
    monkeypatch.delenv("DEBUG_SAVE_FRAMES_MAX", raising=False)
    webp_bytes, _ = _synthetic_popup_frame_and_template()
    write_calls: list[Path] = []

    def _forbid_write(self: Path, _data: bytes) -> int:
        write_calls.append(self)
        raise AssertionError("Should not write any file when DEBUG_SAVE_FRAMES_DIR is empty")

    monkeypatch.setattr(Path, "write_bytes", _forbid_write)

    store = StateStore(":memory:")
    settings = Settings(api_token="debug-token", db_path=":memory:")
    assert settings.debug_save_frames_dir == ""
    assert settings.debug_save_frames_max == 50

    app = create_app(settings=settings, state_store=store)
    client = TestClient(app)
    resp = client.post(
        "/v1/agent/tick",
        headers={"Authorization": "Bearer debug-token"},
        files={
            "meta": (None, _meta_json(seq_id=1, timestamp_ms=1765440000111), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert resp.status_code == 200
    assert write_calls == []
    store.close()


def test_debug_save_frames_writes_raw_webp_and_enforces_max_cap(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    webp_bytes, _ = _synthetic_popup_frame_and_template()
    samples_dir = tmp_path / "nested" / "samples"
    monkeypatch.setenv("DEBUG_SAVE_FRAMES_DIR", str(samples_dir))
    monkeypatch.setenv("DEBUG_SAVE_FRAMES_MAX", "2")
    settings = Settings(api_token="debug-token", db_path=":memory:")
    assert settings.debug_save_frames_dir == str(samples_dir)
    assert settings.debug_save_frames_max == 2

    store = StateStore(":memory:")
    app = create_app(
        settings=settings,
        state_store=store,
    )
    client = TestClient(app)
    headers = {"Authorization": "Bearer debug-token"}

    # Invalid / non-image frame bytes should be ignored and not consume sample slots.
    corrupt = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=1, timestamp_ms=1765440000001), "application/json"),
            "frame": ("frame.webp", b"not-a-valid-webp", "image/webp"),
        },
    )
    assert corrupt.status_code == 200
    assert not samples_dir.exists()

    # Valid frame #1 -> written verbatim.
    r1 = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=2, device_id="pixel-01", timestamp_ms=1765440000002), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert r1.status_code == 200
    expected_1 = samples_dir / "pixel-01_2_1765440000002.webp"
    assert expected_1.is_file()
    assert expected_1.read_bytes() == webp_bytes

    # Duplicate seq_id=2 must not write another sample.
    dup = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=2, device_id="pixel-01", timestamp_ms=1765440000999), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert dup.status_code == 200
    assert len(list(samples_dir.glob("*.webp"))) == 1

    # Valid frame #2 with unsafe device_id characters -> sanitized inside samples_dir.
    r2 = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=3, device_id="../evil/dev", timestamp_ms=1765440000003), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert r2.status_code == 200
    saved_files = sorted(p.name for p in samples_dir.glob("*.webp"))
    assert len(saved_files) == 2
    assert "evil_dev_3_1765440000003.webp" in saved_files

    # Valid frame #3 exceeds DEBUG_SAVE_FRAMES_MAX=2 -> stops writing, endpoint still succeeds.
    r3 = client.post(
        "/v1/agent/tick",
        headers=headers,
        files={
            "meta": (None, _meta_json(seq_id=4, device_id="pixel-01", timestamp_ms=1765440000004), "application/json"),
            "frame": ("frame.webp", webp_bytes, "image/webp"),
        },
    )
    assert r3.status_code == 200
    assert sorted(p.name for p in samples_dir.glob("*.webp")) == saved_files
    store.close()


def test_debug_save_frames_io_error_does_not_interrupt_tick(
    tmp_path: Path,
    caplog: pytest.LogCaptureFixture,
) -> None:
    webp_bytes, _ = _synthetic_popup_frame_and_template()
    # Point DEBUG_SAVE_FRAMES_DIR at a regular file so mkdir/iterdir raises OSError.
    blocking_file = tmp_path / "not_a_directory"
    blocking_file.write_text("occupied", encoding="utf-8")

    store = StateStore(":memory:")
    app = create_app(
        settings=Settings(
            api_token="debug-token",
            db_path=":memory:",
            debug_save_frames_dir=str(blocking_file),
            debug_save_frames_max=5,
        ),
        state_store=store,
    )
    client = TestClient(app)

    with caplog.at_level("WARNING"):
        resp = client.post(
            "/v1/agent/tick",
            headers={"Authorization": "Bearer debug-token"},
            files={
                "meta": (None, _meta_json(seq_id=1, timestamp_ms=1765440000555), "application/json"),
                "frame": ("frame.webp", webp_bytes, "image/webp"),
            },
        )

    assert resp.status_code == 200
    TickResponse.model_validate(resp.json())
    assert any("Failed to save debug frame" in rec.message for rec in caplog.records)
    store.close()


def test_v1_status_enforces_bearer_auth() -> None:
    store = StateStore(":memory:")
    app = create_app(
        settings=Settings(api_token="status-secret", db_path=":memory:"),
        state_store=store,
    )
    client = TestClient(app)

    missing = client.get("/v1/status")
    assert missing.status_code == 401

    wrong = client.get("/v1/status", headers={"Authorization": "Bearer wrong-token"})
    assert wrong.status_code == 403

    store.close()

    # Server without API_TOKEN must fail closed with 401.
    store_unconfigured = StateStore(":memory:")
    app_unconfigured = create_app(
        settings=Settings(api_token="", db_path=":memory:"),
        state_store=store_unconfigured,
    )
    client_unconfigured = TestClient(app_unconfigured)
    assert (
        client_unconfigured.get(
            "/v1/status",
            headers={"Authorization": "Bearer anything"},
        ).status_code
        == 401
    )
    store_unconfigured.close()


def test_v1_status_reports_templates_and_saved_frames_accurately(tmp_path: Path) -> None:
    webp_bytes, template_img = _synthetic_popup_frame_and_template()
    matcher = TemplateMatcher()
    matcher.register_template("close_x", template_img, threshold=0.90)

    # 1. Disabled by default (DEBUG_SAVE_FRAMES_DIR="") -> debug_save_frames_enabled=False, saved_frames_count=0.
    store_disabled = StateStore(":memory:")
    app_disabled = create_app(
        settings=Settings(
            api_token="status-secret",
            db_path=":memory:",
            debug_save_frames_dir="",
            debug_save_frames_max=50,
        ),
        state_store=store_disabled,
        template_matcher=matcher,
    )
    client_disabled = TestClient(app_disabled)
    resp_disabled = client_disabled.get(
        "/v1/status",
        headers={"Authorization": "Bearer status-secret"},
    )
    assert resp_disabled.status_code == 200
    body_disabled = resp_disabled.json()
    assert body_disabled["status"] == "ok"
    assert body_disabled["protocol_version"] == "1.0"
    assert body_disabled["enabled_templates_count"] == 1
    assert body_disabled["debug_save_frames_enabled"] is False
    assert body_disabled["saved_frames_count"] == 0
    assert isinstance(body_disabled["server_time_ms"], int)
    assert body_disabled["server_time_ms"] > 0
    store_disabled.close()

    # 2. Enabled with DEBUG_SAVE_FRAMES_DIR -> tracks exact .webp count and ignores non-webp files.
    samples_dir = tmp_path / "status_samples"
    store_enabled = StateStore(":memory:")
    app_enabled = create_app(
        settings=Settings(
            api_token="status-secret",
            db_path=":memory:",
            debug_save_frames_dir=str(samples_dir),
            debug_save_frames_max=10,
        ),
        state_store=store_enabled,
        template_matcher=matcher,
    )
    client_enabled = TestClient(app_enabled)
    headers = {"Authorization": "Bearer status-secret"}

    # Before directory exists -> enabled=True, count=0.
    before = client_enabled.get("/v1/status", headers=headers)
    assert before.status_code == 200
    assert before.json()["debug_save_frames_enabled"] is True
    assert before.json()["saved_frames_count"] == 0

    for seq_id in (1, 2):
        tick_resp = client_enabled.post(
            "/v1/agent/tick",
            headers=headers,
            files={
                "meta": (
                    None,
                    _meta_json(seq_id=seq_id, timestamp_ms=1765440000000 + seq_id),
                    "application/json",
                ),
                "frame": ("frame.webp", webp_bytes, "image/webp"),
            },
        )
        assert tick_resp.status_code == 200

    # Non-webp file in same directory must not inflate saved_frames_count.
    (samples_dir / "README.txt").write_text("ignore me", encoding="utf-8")

    after = client_enabled.get("/v1/status", headers=headers)
    assert after.status_code == 200
    body_after = after.json()
    assert body_after["enabled_templates_count"] == 1
    assert body_after["debug_save_frames_enabled"] is True
    assert body_after["saved_frames_count"] == 2
    store_enabled.close()

    # 3. Non-empty dir with max=0 is treated as disabled -> saved_frames_count=0.
    store_zero_cap = StateStore(":memory:")
    app_zero_cap = create_app(
        settings=Settings(
            api_token="status-secret",
            db_path=":memory:",
            debug_save_frames_dir=str(samples_dir),
            debug_save_frames_max=0,
        ),
        state_store=store_zero_cap,
        template_matcher=matcher,
    )
    client_zero_cap = TestClient(app_zero_cap)
    resp_zero = client_zero_cap.get("/v1/status", headers=headers)
    assert resp_zero.status_code == 200
    assert resp_zero.json()["debug_save_frames_enabled"] is False
    assert resp_zero.json()["saved_frames_count"] == 0
    store_zero_cap.close()

