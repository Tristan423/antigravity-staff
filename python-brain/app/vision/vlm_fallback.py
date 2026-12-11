"""Injectable VLM fallback interface for stuck/unknown dialog recovery (Phase 3 hook stub)."""

from __future__ import annotations

from typing import Protocol

from app.schemas import AgentAction, TickMeta


class VlmFallbackProvider(Protocol):
    """Hook invoked by StateMachine when a device hits >= 3 consecutive UNKNOWN frames."""

    def suggest_recovery(
        self,
        meta: TickMeta,
        frame_bytes: bytes | None,
    ) -> list[AgentAction] | None:
        ...


class NoopVlmFallback:
    """Default Phase 3 stub returning None so StateMachine executes deterministic recovery."""

    def suggest_recovery(
        self,
        meta: TickMeta,
        frame_bytes: bytes | None,
    ) -> list[AgentAction] | None:
        return None
