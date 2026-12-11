"""Planner P0-P4 priority tree, deadlock protection, and OpenCV TemplateMatcher tests."""

from __future__ import annotations

import cv2
import numpy as np

from app.config import Settings
from app.planner.state_machine import (
    TEMPLATE_DAILY_BONUS,
    TEMPLATE_FREE_SLOT,
    TEMPLATE_NETWORK_RETRY,
    TEMPLATE_NEXT_ARROW,
    TEMPLATE_POPUP_CLOSE_X,
    TEMPLATE_PROD_ITEM,
    TEMPLATE_PRODUCTION_PANEL,
    TEMPLATE_TAX_BUBBLE,
    StateMachine,
)
from app.schemas import (
    ActionExecutionStatus,
    AgentAction,
    BezierDragAction,
    GlobalAction,
    GlobalActionKey,
    LastActionResult,
    ScreenInfo,
    SleepAction,
    TapAction,
    TickMeta,
    WaitAction,
)
from app.storage.state_store import StateStore
from app.vision.template_matcher import FramePerception, TemplateMatch, TemplateMatcher


def _make_meta(device_id: str = "dev-planner", seq_id: int = 1) -> TickMeta:
    return TickMeta(
        device_id=device_id,
        seq_id=seq_id,
        timestamp_ms=1765440000000,
        screen=ScreenInfo(phys_w=1080, phys_h=2400, capture_w=324, capture_h=720, rotation=90),
        battery_pct=85,
        last_action_result=LastActionResult(status=ActionExecutionStatus.NONE),
    )


def _match(name: str, cx: float, cy: float, score: float = 0.96) -> TemplateMatch:
    return TemplateMatch(
        name=name,
        score=score,
        center_norm=(cx, cy),
        bbox_norm=(max(0.0, cx - 0.05), max(0.0, cy - 0.05), min(1.0, cx + 0.05), min(1.0, cy + 0.05)),
    )


def test_priority_p0_network_retry_beats_all_lower_priorities() -> None:
    store = StateStore(":memory:")
    machine = StateMachine(store=store, settings=Settings(api_token="t"))
    perception = FramePerception(
        matches={
            TEMPLATE_NETWORK_RETRY: _match(TEMPLATE_NETWORK_RETRY, 0.50, 0.62),
            TEMPLATE_POPUP_CLOSE_X: _match(TEMPLATE_POPUP_CLOSE_X, 0.89, 0.14),
            TEMPLATE_TAX_BUBBLE: _match(TEMPLATE_TAX_BUBBLE, 0.40, 0.40),
            TEMPLATE_PRODUCTION_PANEL: _match(TEMPLATE_PRODUCTION_PANEL, 0.50, 0.50),
            TEMPLATE_FREE_SLOT: _match(TEMPLATE_FREE_SLOT, 0.51, 0.42),
        },
        frame_width=720,
        frame_height=324,
    )
    resp = machine.decide(_make_meta(), perception, now_ts=1000.0)
    assert resp.state_label == "RECOVERY"
    assert isinstance(resp.actions[0], TapAction)
    assert resp.actions[0].pos == (0.50, 0.62)
    store.close()


def test_priority_p1_popup_clear_beats_reward_and_production() -> None:
    store = StateStore(":memory:")
    machine = StateMachine(store=store, settings=Settings(api_token="t"))
    perception = FramePerception(
        matches={
            TEMPLATE_POPUP_CLOSE_X: _match(TEMPLATE_POPUP_CLOSE_X, 0.89, 0.14),
            TEMPLATE_DAILY_BONUS: _match(TEMPLATE_DAILY_BONUS, 0.12, 0.30),
            TEMPLATE_PRODUCTION_PANEL: _match(TEMPLATE_PRODUCTION_PANEL, 0.50, 0.50),
            TEMPLATE_FREE_SLOT: _match(TEMPLATE_FREE_SLOT, 0.51, 0.42),
        },
        frame_width=720,
        frame_height=324,
    )
    resp = machine.decide(_make_meta(), perception, now_ts=1000.0)
    assert resp.state_label == "POPUP_CLEAR"
    assert isinstance(resp.actions[0], TapAction)
    assert resp.actions[0].pos == (0.89, 0.14)
    store.close()


def test_priority_p2_daily_bonus_claims_once_and_updates_24h_cooldown() -> None:
    store = StateStore(":memory:")
    machine = StateMachine(store=store, settings=Settings(api_token="t"))
    perception = FramePerception(
        matches={
            TEMPLATE_DAILY_BONUS: _match(TEMPLATE_DAILY_BONUS, 0.15, 0.25),
            TEMPLATE_PRODUCTION_PANEL: _match(TEMPLATE_PRODUCTION_PANEL, 0.50, 0.50),
            TEMPLATE_FREE_SLOT: _match(TEMPLATE_FREE_SLOT, 0.51, 0.42),
        },
        frame_width=720,
        frame_height=324,
    )
    first = machine.decide(_make_meta(seq_id=1), perception, now_ts=1000.0)
    assert first.state_label == "TIMED_REWARD"
    assert isinstance(first.actions[0], TapAction)
    assert first.actions[0].pos == (0.15, 0.25)

    # Immediately afterward, daily bonus is no longer due, so P3 production wins.
    second = machine.decide(_make_meta(seq_id=2), perception, now_ts=1010.0)
    assert second.state_label == "PRODUCTION_CYCLE"
    assert isinstance(second.actions[0], BezierDragAction)
    store.close()


def test_priority_p3_production_drag_and_arrow_traversal_sets_building_timer() -> None:
    store = StateStore(":memory:")
    machine = StateMachine(
        store=store,
        settings=Settings(api_token="t", default_production_duration_sec=180),
    )
    perception = FramePerception(
        matches={
            TEMPLATE_PRODUCTION_PANEL: _match(TEMPLATE_PRODUCTION_PANEL, 0.50, 0.50),
            TEMPLATE_PROD_ITEM: _match(TEMPLATE_PROD_ITEM, 0.22, 0.78),
            TEMPLATE_FREE_SLOT: _match(TEMPLATE_FREE_SLOT, 0.51, 0.42),
            TEMPLATE_NEXT_ARROW: _match(TEMPLATE_NEXT_ARROW, 0.89, 0.14),
        },
        frame_width=720,
        frame_height=324,
    )
    resp = machine.decide(_make_meta(), perception, now_ts=2000.0)
    assert resp.state_label == "PRODUCTION_CYCLE"
    assert isinstance(resp.actions[0], BezierDragAction)
    assert resp.actions[0].start == (0.22, 0.78)
    assert resp.actions[0].end == (0.51, 0.42)
    assert isinstance(resp.actions[1], WaitAction)
    assert isinstance(resp.actions[2], TapAction)
    assert resp.actions[2].pos == (0.89, 0.14)

    assert store.get_next_ready_timestamp("dev-planner", after_ts=2000.0) == 2180.0
    store.close()


def test_priority_p4_cooldown_sleep_caps_at_300s() -> None:
    store = StateStore(":memory:")
    store.upsert_building_timer("dev-planner", "factory_1", ready_at_ts=2000.0, now_ts=1000.0)
    machine = StateMachine(store=store, settings=Settings(api_token="t", max_sleep_ms=300_000))

    resp = machine.decide(_make_meta(), FramePerception(), now_ts=1000.0)
    assert resp.state_label == "COOLDOWN_SLEEP"
    assert len(resp.actions) == 1
    assert isinstance(resp.actions[0], SleepAction)
    assert resp.actions[0].duration_ms == 300_000
    assert resp.next_tick_delay_ms == 300_000
    store.close()


def test_deadlock_guard_triggers_after_three_unknowns_with_back_then_sleep() -> None:
    store = StateStore(":memory:")
    machine = StateMachine(store=store, settings=Settings(api_token="t"))

    r1 = machine.decide(_make_meta(seq_id=1), FramePerception(), now_ts=100.0)
    r2 = machine.decide(_make_meta(seq_id=2), FramePerception(), now_ts=102.0)
    r3 = machine.decide(_make_meta(seq_id=3), FramePerception(), now_ts=104.0)
    r4 = machine.decide(_make_meta(seq_id=4), FramePerception(), now_ts=106.0)

    assert r1.state_label == "UNKNOWN"
    assert r2.state_label == "UNKNOWN"
    assert r3.state_label == "RECOVERY"
    assert r3.actions == [GlobalAction(key=GlobalActionKey.BACK)]
    assert r4.state_label == "RECOVERY"
    assert isinstance(r4.actions[0], SleepAction)
    assert r4.actions[0].duration_ms == 60_000
    store.close()


def test_deadlock_guard_invokes_injected_vlm_fallback_hook() -> None:
    class FakeVlmFallback:
        def __init__(self) -> None:
            self.calls = 0

        def suggest_recovery(
            self,
            meta: TickMeta,
            frame_bytes: bytes | None,
        ) -> list[AgentAction] | None:
            self.calls += 1
            return [TapAction(pos=(0.75, 0.20), hold_ms=60, jitter_px=1.0)]

    store = StateStore(":memory:")
    fake_vlm = FakeVlmFallback()
    machine = StateMachine(store=store, settings=Settings(api_token="t"), vlm_fallback=fake_vlm)

    machine.decide(_make_meta(seq_id=1), FramePerception(), frame_bytes=b"img1", now_ts=10.0)
    machine.decide(_make_meta(seq_id=2), FramePerception(), frame_bytes=b"img2", now_ts=12.0)
    assert fake_vlm.calls == 0

    r3 = machine.decide(_make_meta(seq_id=3), FramePerception(), frame_bytes=b"img3", now_ts=14.0)
    assert fake_vlm.calls == 1
    assert r3.state_label == "RECOVERY"
    assert isinstance(r3.actions[0], TapAction)
    assert r3.actions[0].pos == (0.75, 0.20)
    store.close()


def test_template_matcher_decodes_webp_and_outputs_normalized_coords() -> None:
    # Build a synthetic 200x100 textured frame with a distinct high-contrast marker at (140..170, 20..40).
    rng = np.random.default_rng(7)
    frame = rng.integers(30, 90, size=(100, 200, 3), dtype=np.uint8)
    template = np.zeros((20, 30, 3), dtype=np.uint8)
    cv2.rectangle(template, (2, 2), (27, 17), (240, 240, 240), thickness=2)
    cv2.line(template, (3, 3), (26, 16), (255, 255, 255), thickness=2)
    cv2.line(template, (26, 3), (3, 16), (255, 255, 255), thickness=2)
    frame[20:40, 140:170] = template

    ok, encoded = cv2.imencode(".webp", frame, [cv2.IMWRITE_WEBP_QUALITY, 95])
    assert ok is True

    matcher = TemplateMatcher()
    matcher.register_template(TEMPLATE_POPUP_CLOSE_X, template, threshold=0.80)
    perception = matcher.analyze_frame(encoded.tobytes())

    assert perception.frame_width == 200
    assert perception.frame_height == 100
    match = perception.get(TEMPLATE_POPUP_CLOSE_X)
    assert match is not None
    assert match.score >= 0.80
    # Expected center: x=(140+15)/200=0.775, y=(20+10)/100=0.30
    assert abs(match.center_norm[0] - 0.775) < 0.02
    assert abs(match.center_norm[1] - 0.30) < 0.02
