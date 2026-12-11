"""Core P0-P4 decision priority tree and deadlock guard (SPEC Section 5.2)."""

from __future__ import annotations

import time
import uuid

from app.config import Settings
from app.planner.simcity_actions import (
    DEFAULT_DEADLOCK_SLEEP_MS,
    build_cooldown_sleep_actions,
    build_deadlock_recovery_actions,
    build_popup_close_actions,
    build_production_drag_and_advance_actions,
    build_reconnect_retry_actions,
    build_timed_reward_actions,
)
from app.schemas import CaptureOptions, TickMeta, TickResponse, WaitAction
from app.storage.state_store import StateStore
from app.vision.template_matcher import FramePerception
from app.vision.vlm_fallback import NoopVlmFallback, VlmFallbackProvider

# Canonical template keys recognized by the P0-P4 priority tree.
TEMPLATE_NETWORK_RETRY = "network_retry"
TEMPLATE_POPUP_CLOSE_X = "close_x"
TEMPLATE_DAILY_BONUS = "daily_bonus"
TEMPLATE_TAX_BUBBLE = "tax_bubble"
TEMPLATE_PRODUCTION_PANEL = "production_panel"
TEMPLATE_FREE_SLOT = "free_slot"
TEMPLATE_PROD_ITEM = "prod_item"
TEMPLATE_NEXT_ARROW = "next_arrow"

DEFAULT_SHELF_ITEM_POS = (0.22, 0.78)


class StateMachine:
    """Evaluates incoming frames strictly in P0 -> P1 -> P2 -> P3 -> P4 priority order."""

    def __init__(
        self,
        store: StateStore,
        settings: Settings | None = None,
        vlm_fallback: VlmFallbackProvider | None = None,
    ) -> None:
        self._store = store
        self._settings = settings or Settings()
        self._vlm_fallback: VlmFallbackProvider = vlm_fallback or NoopVlmFallback()

    def decide(
        self,
        meta: TickMeta,
        perception: FramePerception,
        frame_bytes: bytes | None = None,
        now_ts: float | None = None,
    ) -> TickResponse:
        now = time.time() if now_ts is None else now_ts
        device_id = meta.device_id
        action_id = f"act_{uuid.uuid4().hex[:8]}"

        # P0a — Network reconnect dialog recovery (highest priority).
        retry_match = perception.get(TEMPLATE_NETWORK_RETRY)
        if retry_match is not None:
            self._store.record_decision(
                device_id=device_id,
                action_id=action_id,
                state_label="RECOVERY",
                is_unknown=False,
                now_ts=now,
            )
            return TickResponse(
                action_id=action_id,
                state_label="RECOVERY",
                actions=build_reconnect_retry_actions(retry_match.center_norm),
                next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                capture_options=CaptureOptions(),
            )

        # P1 — Unexpected promotional / event popup dismissal.
        close_match = perception.get(TEMPLATE_POPUP_CLOSE_X)
        if close_match is not None:
            self._store.record_decision(
                device_id=device_id,
                action_id=action_id,
                state_label="POPUP_CLEAR",
                is_unknown=False,
                now_ts=now,
            )
            return TickResponse(
                action_id=action_id,
                state_label="POPUP_CLEAR",
                actions=build_popup_close_actions(close_match.center_norm),
                next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                capture_options=CaptureOptions(),
            )

        # P2 — Timed reward collection (due daily bonus or visible tax/chest bubble).
        daily_match = perception.get(TEMPLATE_DAILY_BONUS)
        tax_match = perception.get(TEMPLATE_TAX_BUBBLE)
        if daily_match is not None and self._store.is_daily_bonus_due(device_id, now_ts=now):
            self._store.set_daily_bonus_next_ts(
                device_id=device_id,
                next_ts=now + self._settings.daily_bonus_interval_sec,
                now_ts=now,
            )
            self._store.record_decision(
                device_id=device_id,
                action_id=action_id,
                state_label="TIMED_REWARD",
                is_unknown=False,
                now_ts=now,
            )
            return TickResponse(
                action_id=action_id,
                state_label="TIMED_REWARD",
                actions=build_timed_reward_actions(daily_match.center_norm),
                next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                capture_options=CaptureOptions(),
            )
        if tax_match is not None:
            self._store.record_decision(
                device_id=device_id,
                action_id=action_id,
                state_label="TIMED_REWARD",
                is_unknown=False,
                now_ts=now,
            )
            return TickResponse(
                action_id=action_id,
                state_label="TIMED_REWARD",
                actions=build_timed_reward_actions(tax_match.center_norm),
                next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                capture_options=CaptureOptions(),
            )

        # P3 — 2D panel production cycle & < / > building traversal.
        if perception.has(TEMPLATE_PRODUCTION_PANEL):
            free_slot = perception.get(TEMPLATE_FREE_SLOT)
            next_arrow = perception.get(TEMPLATE_NEXT_ARROW)
            if free_slot is not None:
                prod_item = perception.get(TEMPLATE_PROD_ITEM)
                item_pos = prod_item.center_norm if prod_item is not None else DEFAULT_SHELF_ITEM_POS
                actions = build_production_drag_and_advance_actions(
                    item_pos=item_pos,
                    slot_positions=[free_slot.center_norm],
                    next_arrow_pos=next_arrow.center_norm if next_arrow is not None else None,
                )
                self._store.upsert_building_timer(
                    device_id=device_id,
                    building_key="active_production",
                    ready_at_ts=now + self._settings.default_production_duration_sec,
                    now_ts=now,
                )
                self._store.record_decision(
                    device_id=device_id,
                    action_id=action_id,
                    state_label="PRODUCTION_CYCLE",
                    is_unknown=False,
                    now_ts=now,
                )
                return TickResponse(
                    action_id=action_id,
                    state_label="PRODUCTION_CYCLE",
                    actions=actions,
                    next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                    capture_options=CaptureOptions(),
                )
            if next_arrow is not None:
                self._store.upsert_building_timer(
                    device_id=device_id,
                    building_key="active_production",
                    ready_at_ts=now + self._settings.default_production_duration_sec,
                    now_ts=now,
                )
                self._store.record_decision(
                    device_id=device_id,
                    action_id=action_id,
                    state_label="PRODUCTION_CYCLE",
                    is_unknown=False,
                    now_ts=now,
                )
                return TickResponse(
                    action_id=action_id,
                    state_label="PRODUCTION_CYCLE",
                    actions=build_production_drag_and_advance_actions(
                        item_pos=DEFAULT_SHELF_ITEM_POS,
                        slot_positions=[],
                        next_arrow_pos=next_arrow.center_norm,
                    ),
                    next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                    capture_options=CaptureOptions(),
                )

        # P4 — Energy-saving cooldown sleep when future harvest timers are active.
        next_ready_ts = self._store.get_next_ready_timestamp(device_id, after_ts=now)
        if next_ready_ts is not None:
            remaining_ms = int((next_ready_ts - now) * 1000)
            sleep_actions = build_cooldown_sleep_actions(
                remaining_ms=remaining_ms,
                max_sleep_ms=self._settings.max_sleep_ms,
                reason="COOLDOWN",
            )
            sleep_delay_ms = sleep_actions[0].duration_ms
            self._store.record_decision(
                device_id=device_id,
                action_id=action_id,
                state_label="COOLDOWN_SLEEP",
                is_unknown=False,
                now_ts=now,
            )
            return TickResponse(
                action_id=action_id,
                state_label="COOLDOWN_SLEEP",
                actions=sleep_actions,
                next_tick_delay_ms=sleep_delay_ms,
                capture_options=CaptureOptions(),
            )

        # P0b — UNKNOWN frame tracking & >= 3 consecutive UNKNOWN deadlock protection.
        session = self._store.record_decision(
            device_id=device_id,
            action_id=action_id,
            state_label="UNKNOWN",
            is_unknown=True,
            now_ts=now,
        )
        if session.consecutive_unknown >= self._settings.unknown_deadlock_threshold:
            fallback_actions = None
            try:
                fallback_actions = self._vlm_fallback.suggest_recovery(meta, frame_bytes)
            except Exception:
                fallback_actions = None

            if fallback_actions:
                return TickResponse(
                    action_id=action_id,
                    state_label="RECOVERY",
                    actions=fallback_actions,
                    next_tick_delay_ms=self._settings.default_next_tick_delay_ms,
                    capture_options=CaptureOptions(),
                )

            use_back = session.consecutive_unknown == self._settings.unknown_deadlock_threshold
            recovery_actions = build_deadlock_recovery_actions(
                use_back=use_back,
                sleep_ms=DEFAULT_DEADLOCK_SLEEP_MS,
            )
            delay_ms = (
                self._settings.default_next_tick_delay_ms
                if use_back
                else DEFAULT_DEADLOCK_SLEEP_MS
            )
            return TickResponse(
                action_id=action_id,
                state_label="RECOVERY",
                actions=recovery_actions,
                next_tick_delay_ms=delay_ms,
                capture_options=CaptureOptions(),
            )

        return TickResponse(
            action_id=action_id,
            state_label="UNKNOWN",
            actions=[WaitAction(duration_ms=1500)],
            next_tick_delay_ms=1500,
            capture_options=CaptureOptions(),
        )
