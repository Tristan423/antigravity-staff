"""Deterministic atomic action sequence builders for SimCity BuildIt (SPEC Sections 4.4 & 5.2)."""

from __future__ import annotations

from collections.abc import Sequence

from app.schemas import (
    AgentAction,
    BezierDragAction,
    GlobalAction,
    GlobalActionKey,
    NormalizedPoint,
    SleepAction,
    TapAction,
    WaitAction,
)

DEFAULT_IDEMPOTENT_WAIT_MS = 1500
DEFAULT_DEADLOCK_SLEEP_MS = 60_000
DEFAULT_MAX_COOLDOWN_SLEEP_MS = 300_000


def build_idempotent_wait(duration_ms: int = DEFAULT_IDEMPOTENT_WAIT_MS) -> list[AgentAction]:
    """Safe WAIT action returned on duplicate or rolled-back seq_id (SPEC Section 4.5)."""
    return [WaitAction(duration_ms=duration_ms)]


def build_reconnect_retry_actions(retry_pos: NormalizedPoint) -> list[AgentAction]:
    """P0 network reconnect popup retry action sequence."""
    return [
        TapAction(pos=retry_pos, hold_ms=65, jitter_px=2.0),
        WaitAction(duration_ms=1500),
    ]


def build_deadlock_recovery_actions(
    use_back: bool = True,
    sleep_ms: int = DEFAULT_DEADLOCK_SLEEP_MS,
) -> list[AgentAction]:
    """P0 deadlock guard: issue BACK first, then safe SLEEP(60000) to avoid blind taps."""
    if use_back:
        return [GlobalAction(key=GlobalActionKey.BACK)]
    return [SleepAction(duration_ms=sleep_ms, reason="UNKNOWN_DEADLOCK_GUARD")]


def build_popup_close_actions(close_pos: NormalizedPoint) -> list[AgentAction]:
    """P1 close unexpected promotional/event popup."""
    return [
        TapAction(pos=close_pos, hold_ms=60, jitter_px=2.5),
        WaitAction(duration_ms=350),
    ]


def build_timed_reward_actions(target_pos: NormalizedPoint) -> list[AgentAction]:
    """P2 harvest daily bonus or city tax/chest reward."""
    return [
        TapAction(pos=target_pos, hold_ms=65, jitter_px=2.0),
        WaitAction(duration_ms=500),
    ]


def build_production_drag_and_advance_actions(
    item_pos: NormalizedPoint,
    slot_positions: Sequence[NormalizedPoint],
    next_arrow_pos: NormalizedPoint | None = None,
) -> list[AgentAction]:
    """
    P3 2D production panel batch: drag item onto free slot(s), then optionally tap
    the top < / > arrow to advance to the next building of the same type.
    """
    actions: list[AgentAction] = []
    for idx, slot_pos in enumerate(slot_positions):
        actions.append(
            BezierDragAction(
                start=item_pos,
                end=slot_pos,
                pickup_hold_ms=70,
                duration_ms=480,
                hover_hold_ms=110,
                curvature=0.12,
            )
        )
        if idx + 1 < len(slot_positions):
            actions.append(WaitAction(duration_ms=200))

    if next_arrow_pos is not None:
        if actions:
            actions.append(WaitAction(duration_ms=350))
        actions.append(TapAction(pos=next_arrow_pos, hold_ms=60, jitter_px=2.0))
    return actions


def build_cooldown_sleep_actions(
    remaining_ms: int,
    max_sleep_ms: int = DEFAULT_MAX_COOLDOWN_SLEEP_MS,
    reason: str = "COOLDOWN",
) -> list[AgentAction]:
    """P4 energy-saving sleep capped at max_sleep_ms (default 300_000ms) for liveness."""
    bounded_ms = max(1_000, min(remaining_ms, max_sleep_ms))
    return [SleepAction(duration_ms=bounded_ms, reason=reason)]
