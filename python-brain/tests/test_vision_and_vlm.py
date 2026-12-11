"""Phase 4 unit tests for templates.json manifest loading and OpenAI-compatible VLM fallback."""

from __future__ import annotations

import json
from pathlib import Path

import cv2
import httpx
import numpy as np

from app.config import Settings
from app.schemas import (
    ActionExecutionStatus,
    GlobalAction,
    GlobalActionKey,
    LastActionResult,
    ScreenInfo,
    TapAction,
    TickMeta,
)
from app.vision.template_matcher import MANIFEST_FILENAME, TemplateMatcher
from app.vision.vlm_fallback import (
    NoopVlmFallback,
    OpenAICompatibleVlmFallback,
    build_vlm_fallback,
)


def _sample_meta(device_id: str = "dev-vlm") -> TickMeta:
    return TickMeta(
        device_id=device_id,
        seq_id=7,
        timestamp_ms=1765440000000,
        screen=ScreenInfo(phys_w=1080, phys_h=2400, capture_w=324, capture_h=720, rotation=90),
        battery_pct=78,
        last_action_result=LastActionResult(status=ActionExecutionStatus.OK, executed_count=1),
    )


def test_build_vlm_fallback_returns_noop_when_key_or_url_missing() -> None:
    assert isinstance(build_vlm_fallback(Settings(vlm_api_key="", vlm_api_base_url="")), NoopVlmFallback)
    assert isinstance(
        build_vlm_fallback(Settings(vlm_api_key="", vlm_api_base_url="https://api.example.com/v1")),
        NoopVlmFallback,
    )
    assert isinstance(
        build_vlm_fallback(Settings(vlm_api_key="test-key", vlm_api_base_url="")),
        NoopVlmFallback,
    )
    noop = build_vlm_fallback(Settings())
    assert noop.suggest_recovery(_sample_meta(), b"webp") is None


def test_openai_vlm_fallback_parses_valid_actions_and_enforces_rate_limit() -> None:
    calls: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        assert request.headers["Authorization"] == "Bearer dummy-vlm-key"
        body = json.loads(request.content.decode("utf-8"))
        assert body["model"] == "gpt-4o-mini"
        # Confirm base64 WebP image attachment is included.
        content_parts = body["messages"][1]["content"]
        assert any(part.get("type") == "image_url" for part in content_parts)
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "message": {
                            "content": '```json\n{"actions":[{"type":"TAP","pos":[0.88,0.12],"hold_ms":60},{"type":"GLOBAL_ACTION","key":"BACK"}]}\n```'
                        }
                    }
                ]
            },
        )

    now = [100.0]
    client = httpx.Client(transport=httpx.MockTransport(handler))
    try:
        adapter = OpenAICompatibleVlmFallback(
            base_url="https://vlm.example.com/v1/",
            api_key="dummy-vlm-key",
            model="gpt-4o-mini",
            timeout_sec=5.0,
            min_interval_sec=60.0,
            http_client=client,
            clock=lambda: now[0],
        )
        actions = adapter.suggest_recovery(_sample_meta("dev-a"), b"RIFFwebp")
        assert actions is not None
        assert len(actions) == 2
        assert isinstance(actions[0], TapAction)
        assert actions[0].pos == (0.88, 0.12)
        assert actions[1] == GlobalAction(key=GlobalActionKey.BACK)
        assert len(calls) == 1

        # Second call within 60s cooldown is rate-limited without sending an HTTP request.
        now[0] = 120.0
        assert adapter.suggest_recovery(_sample_meta("dev-a"), b"RIFFwebp") is None
        assert len(calls) == 1

        # Another device is not blocked by dev-a's cooldown.
        assert adapter.suggest_recovery(_sample_meta("dev-b"), b"RIFFwebp") is not None
        assert len(calls) == 2

        # After cooldown elapses, dev-a can call again.
        now[0] = 161.0
        assert adapter.suggest_recovery(_sample_meta("dev-a"), b"RIFFwebp") is not None
        assert len(calls) == 3
    finally:
        client.close()


def test_openai_vlm_fallback_degrades_safely_on_timeout_http_error_and_bad_payload() -> None:
    def timeout_handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("timed out", request=request)

    with httpx.Client(transport=httpx.MockTransport(timeout_handler)) as client:
        adapter = OpenAICompatibleVlmFallback(
            base_url="https://vlm.example.com/v1",
            api_key="k",
            min_interval_sec=0.0,
            http_client=client,
        )
        assert adapter.suggest_recovery(_sample_meta(), b"img") is None

    def error_500_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, text="server overloaded")

    with httpx.Client(transport=httpx.MockTransport(error_500_handler)) as client:
        adapter = OpenAICompatibleVlmFallback(
            base_url="https://vlm.example.com/v1",
            api_key="k",
            min_interval_sec=0.0,
            http_client=client,
        )
        assert adapter.suggest_recovery(_sample_meta(), b"img") is None

    def invalid_coords_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "message": {
                            "content": '{"actions":[{"type":"TAP","pos":[1.5,0.5]}]}'
                        }
                    }
                ]
            },
        )

    with httpx.Client(transport=httpx.MockTransport(invalid_coords_handler)) as client:
        adapter = OpenAICompatibleVlmFallback(
            base_url="https://vlm.example.com/v1",
            api_key="k",
            min_interval_sec=0.0,
            http_client=client,
        )
        assert adapter.suggest_recovery(_sample_meta(), b"img") is None


def test_repo_templates_json_manifest_validates_and_degrades_without_images() -> None:
    repo_templates_dir = Path(__file__).resolve().parent.parent / "assets" / "templates"
    manifest = TemplateMatcher.load_manifest(repo_templates_dir / MANIFEST_FILENAME)
    assert manifest.schema_version == "1.0"
    assert len(manifest.templates) >= 8

    matcher = TemplateMatcher(templates_dir=repo_templates_dir)
    assert matcher.manifest is not None
    # On a fresh clone without user screenshots, missing files are tracked safely without crashing.
    assert matcher.template_names == []
    assert len(matcher.missing_files) == len(manifest.templates)


def test_template_matcher_empty_and_missing_dirs_degrade_safely(tmp_path: Path) -> None:
    missing_dir = tmp_path / "does_not_exist"
    assert TemplateMatcher(templates_dir=missing_dir).template_names == []

    empty_dir = tmp_path / "empty"
    empty_dir.mkdir()
    assert TemplateMatcher(templates_dir=empty_dir).template_names == []

    corrupt_dir = tmp_path / "corrupt"
    corrupt_dir.mkdir()
    (corrupt_dir / MANIFEST_FILENAME).write_text("{not valid json", encoding="utf-8")
    assert TemplateMatcher(templates_dir=corrupt_dir).template_names == []


def test_template_matcher_loads_manifest_with_roi_threshold_and_blocks_path_traversal(
    tmp_path: Path,
) -> None:
    rng = np.random.default_rng(123)
    frame = rng.integers(25, 80, size=(120, 240, 3), dtype=np.uint8)
    marker = np.zeros((20, 20, 3), dtype=np.uint8)
    cv2.line(marker, (2, 2), (17, 17), (255, 255, 255), thickness=2)
    cv2.line(marker, (17, 2), (2, 17), (255, 255, 255), thickness=2)
    # Place marker in top-right corner (x=200..220, y=10..30).
    frame[10:30, 200:220] = marker

    cv2.imwrite(str(tmp_path / "close_x.png"), marker)
    cv2.imwrite(str(tmp_path / "outside.png"), marker)

    manifest_data = {
        "schema_version": "1.0",
        "reference_resolution": {"width": 240, "height": 120, "orientation": "landscape"},
        "templates": [
            {
                "name": "close_x",
                "file": "close_x.png",
                "threshold": 0.85,
                "roi": [0.75, 0.0, 1.0, 0.40],
                "description": "Top-right close button",
            },
            {
                "name": "wrong_roi_marker",
                "file": "outside.png",
                "threshold": 0.85,
                "roi": [0.0, 0.50, 0.40, 1.0],
                "description": "ROI excludes top-right marker",
            },
            {
                "name": "disabled_entry",
                "file": "close_x.png",
                "enabled": False,
            },
            {
                "name": "traversal_attempt",
                "file": "../escape.png",
            },
        ],
    }
    (tmp_path / MANIFEST_FILENAME).write_text(json.dumps(manifest_data), encoding="utf-8")

    matcher = TemplateMatcher(templates_dir=tmp_path)
    assert matcher.template_names == ["close_x", "wrong_roi_marker"]
    assert "../escape.png" in matcher.missing_files
    spec = matcher.get_spec("close_x")
    assert spec is not None
    assert spec.roi == (0.75, 0.0, 1.0, 0.40)
    assert spec.description == "Top-right close button"

    ok, webp_buf = cv2.imencode(".webp", frame, [cv2.IMWRITE_WEBP_QUALITY, 95])
    assert ok is True
    perception = matcher.analyze_frame(webp_buf.tobytes())
    assert perception.has("close_x")
    assert not perception.has("wrong_roi_marker")
    close_match = perception.get("close_x")
    assert close_match is not None
    assert abs(close_match.center_norm[0] - (210.0 / 240.0)) < 0.02
    assert abs(close_match.center_norm[1] - (20.0 / 120.0)) < 0.02
