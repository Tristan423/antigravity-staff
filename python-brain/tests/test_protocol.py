"""Protocol v1 schema, boundary validation, and /health endpoint tests."""

from __future__ import annotations

import json

import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from app.main import app
from app.schemas import (
    PROTOCOL_VERSION,
    ActionExecutionStatus,
    BezierDragAction,
    CaptureOptions,
    GlobalAction,
    GlobalActionKey,
    HealthResponse,
    LastActionResult,
    ScreenInfo,
    SleepAction,
    TapAction,
    TickMeta,
    TickResponse,
    WaitAction,
)


def _sample_tick_meta_payload() -> dict:
    return {
        "protocol_version": "1.0",
        "device_id": "pixel-simcity-01",
        "seq_id": 1042,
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
            "action_id": "act_9f82c1",
            "status": "OK",
            "executed_count": 2,
            "elapsed_ms": 940,
            "error_code": None,
        },
    }


def _sample_tick_response_payload() -> dict:
    return {
        "protocol_version": "1.0",
        "action_id": "act_9f82c2",
        "state_label": "PRODUCTION_PANEL",
        "actions": [
            {
                "type": "BEZIER_DRAG",
                "start": [0.22, 0.78],
                "end": [0.51, 0.42],
                "pickup_hold_ms": 70,
                "duration_ms": 480,
                "hover_hold_ms": 110,
                "curvature": 0.12,
            },
            {
                "type": "WAIT",
                "duration_ms": 350,
            },
            {
                "type": "TAP",
                "pos": [0.89, 0.14],
                "hold_ms": 60,
                "jitter_px": 2.5,
            },
            {
                "type": "GLOBAL_ACTION",
                "key": "BACK",
            },
            {
                "type": "SLEEP",
                "duration_ms": 60000,
                "reason": "COOLDOWN",
            },
        ],
        "next_tick_delay_ms": 1200,
        "capture_options": {
            "webp_quality": 70,
            "max_side_px": 720,
            "roi": None,
        },
    }


def test_health_endpoint_returns_spec_payload() -> None:
    client = TestClient(app)
    resp = client.get("/health")
    assert resp.status_code == 200
    assert resp.json() == {"status": "ok", "protocol_version": PROTOCOL_VERSION}
    HealthResponse.model_validate(resp.json())


def test_tick_meta_matches_spec_section_42_and_round_trips() -> None:
    payload = _sample_tick_meta_payload()
    meta = TickMeta.model_validate(payload)

    assert meta.protocol_version == "1.0"
    assert meta.device_id == "pixel-simcity-01"
    assert meta.seq_id == 1042
    assert meta.screen == ScreenInfo(
        phys_w=1080, phys_h=2400, capture_w=324, capture_h=720, rotation=90
    )
    assert meta.battery_pct == 82
    assert meta.last_action_result.status == ActionExecutionStatus.OK
    assert meta.last_action_result.error_code is None

    dumped = json.loads(meta.model_dump_json())
    assert dumped == payload


@pytest.mark.parametrize(
    "status",
    ["OK", "CANCELLED", "PERMISSION_LOST", "EXECUTION_ERROR", "NONE"],
)
def test_last_action_result_supports_all_spec_statuses(status: str) -> None:
    payload = _sample_tick_meta_payload()
    payload["last_action_result"]["status"] = status
    if status == "NONE":
        payload["last_action_result"]["action_id"] = None
        payload["last_action_result"]["executed_count"] = 0
        payload["last_action_result"]["elapsed_ms"] = 0
    meta = TickMeta.model_validate(payload)
    assert meta.last_action_result.status.value == status


def test_tick_response_matches_spec_section_43_and_44_round_trips() -> None:
    payload = _sample_tick_response_payload()
    response = TickResponse.model_validate(payload)

    assert response.protocol_version == "1.0"
    assert response.action_id == "act_9f82c2"
    assert response.state_label == "PRODUCTION_PANEL"
    assert isinstance(response.actions[0], BezierDragAction)
    assert isinstance(response.actions[1], WaitAction)
    assert isinstance(response.actions[2], TapAction)
    assert response.actions[3] == GlobalAction(key=GlobalActionKey.BACK)
    assert response.actions[4] == SleepAction(duration_ms=60000, reason="COOLDOWN")
    assert response.capture_options == CaptureOptions(
        webp_quality=70, max_side_px=720, roi=None
    )

    dumped = json.loads(response.model_dump_json())
    assert dumped == payload


def test_optional_action_fields_may_be_omitted_on_wire() -> None:
    response = TickResponse.model_validate(
        {
            "action_id": "act_minimal",
            "state_label": "IDLE",
            "actions": [
                {"type": "TAP", "pos": [0.0, 1.0]},
                {"type": "BEZIER_DRAG", "start": [0.1, 0.2], "end": [0.9, 0.8]},
                {"type": "GLOBAL_ACTION", "key": "HOME"},
                {"type": "SLEEP", "duration_ms": 5000},
            ],
            "next_tick_delay_ms": 0,
        }
    )
    assert response.protocol_version == "1.0"
    assert isinstance(response.actions[0], TapAction)
    assert response.actions[0].hold_ms is None
    assert response.actions[0].jitter_px is None
    assert isinstance(response.actions[1], BezierDragAction)
    assert response.actions[1].curvature is None
    assert response.actions[3] == SleepAction(duration_ms=5000, reason=None)
    assert response.capture_options == CaptureOptions(
        webp_quality=70, max_side_px=720, roi=None
    )


def test_capture_options_accepts_valid_normalized_roi() -> None:
    opts = CaptureOptions(webp_quality=85, max_side_px=640, roi=(0.1, 0.2, 0.8, 0.9))
    assert json.loads(opts.model_dump_json()) == {
        "webp_quality": 85,
        "max_side_px": 640,
        "roi": [0.1, 0.2, 0.8, 0.9],
    }


@pytest.mark.parametrize(
    "mutator",
    [
        lambda d: d.__setitem__("protocol_version", "2.0"),
        lambda d: d.__setitem__("device_id", "   "),
        lambda d: d.__setitem__("seq_id", -1),
        lambda d: d.__setitem__("timestamp_ms", -10),
        lambda d: d.__setitem__("battery_pct", -1),
        lambda d: d.__setitem__("battery_pct", 101),
        lambda d: d["screen"].__setitem__("phys_w", 0),
        lambda d: d["screen"].__setitem__("capture_h", -720),
        lambda d: d["screen"].__setitem__("rotation", 45),
        lambda d: d["last_action_result"].__setitem__("status", "UNKNOWN_STATUS"),
        lambda d: d["last_action_result"].__setitem__("executed_count", -1),
        lambda d: d["last_action_result"].__setitem__("elapsed_ms", -5),
        lambda d: d.__setitem__("unexpectedField", True),
    ],
)
def test_tick_meta_rejects_invalid_boundaries_and_extra_fields(mutator) -> None:
    payload = _sample_tick_meta_payload()
    mutator(payload)
    with pytest.raises(ValidationError):
        TickMeta.model_validate(payload)


@pytest.mark.parametrize(
    "bad_action",
    [
        {"type": "TAP", "pos": [-0.01, 0.5]},
        {"type": "TAP", "pos": [0.5, 1.01]},
        {"type": "TAP", "pos": [0.5]},
        {"type": "TAP", "pos": [0.1, 0.2, 0.3]},
        {"type": "TAP", "pos": [float("nan"), 0.5]},
        {"type": "TAP", "pos": [0.5, 0.5], "hold_ms": 0},
        {"type": "TAP", "pos": [0.5, 0.5], "jitter_px": -0.5},
        {"type": "BEZIER_DRAG", "start": [0.2, 0.2], "end": [1.2, 0.5]},
        {
            "type": "BEZIER_DRAG",
            "start": [0.2, 0.2],
            "end": [0.8, 0.8],
            "duration_ms": 0,
        },
        {
            "type": "BEZIER_DRAG",
            "start": [0.2, 0.2],
            "end": [0.8, 0.8],
            "curvature": 1.5,
        },
        {"type": "WAIT", "duration_ms": 0},
        {"type": "GLOBAL_ACTION", "key": "RECENTS"},
        {"type": "SLEEP", "duration_ms": -100},
        {"type": "SWIPE_UNKNOWN", "start": [0.1, 0.1], "end": [0.2, 0.2]},
        {"type": "WAIT", "duration_ms": 100, "extra_key": "nope"},
    ],
)
def test_actions_reject_invalid_coordinates_durations_and_discriminators(
    bad_action: dict,
) -> None:
    payload = _sample_tick_response_payload()
    payload["actions"] = [bad_action]
    with pytest.raises(ValidationError):
        TickResponse.model_validate(payload)


@pytest.mark.parametrize(
    "bad_capture_options",
    [
        {"webp_quality": 0, "max_side_px": 720, "roi": None},
        {"webp_quality": 101, "max_side_px": 720, "roi": None},
        {"webp_quality": 70, "max_side_px": 0, "roi": None},
        {"webp_quality": 70, "max_side_px": 720, "roi": [0.5, 0.2, 0.5, 0.8]},
        {"webp_quality": 70, "max_side_px": 720, "roi": [0.1, 0.9, 0.8, 0.2]},
        {"webp_quality": 70, "max_side_px": 720, "roi": [0.1, 0.2, 1.1, 0.8]},
        {"webp_quality": 70, "max_side_px": 720, "roi": [0.1, 0.2, 0.8]},
    ],
)
def test_capture_options_rejects_invalid_bounds(bad_capture_options: dict) -> None:
    with pytest.raises(ValidationError):
        CaptureOptions.model_validate(bad_capture_options)


def test_default_last_action_result_represents_first_tick() -> None:
    result = LastActionResult()
    assert result.action_id is None
    assert result.status == ActionExecutionStatus.NONE
    assert result.executed_count == 0
    assert result.elapsed_ms == 0
    assert result.error_code is None
