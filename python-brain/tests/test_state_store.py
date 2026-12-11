"""SQLite StateStore unit tests: sessions, seq_id idempotency, timers, and unknown counters."""

from __future__ import annotations

from pathlib import Path

from app.storage.state_store import StateStore


def test_seq_id_idempotency_accepts_zero_and_monotonic_rejects_duplicate_and_rollback() -> None:
    store = StateStore(":memory:")
    try:
        accepted0, s0 = store.check_and_update_seq_id("dev-1", 0, now_ts=1000.0)
        assert accepted0 is True
        assert s0.last_seq_id == 0

        accepted_dup, s_dup = store.check_and_update_seq_id("dev-1", 0, now_ts=1001.0)
        assert accepted_dup is False
        assert s_dup.last_seq_id == 0

        accepted5, s5 = store.check_and_update_seq_id("dev-1", 5, now_ts=1002.0)
        assert accepted5 is True
        assert s5.last_seq_id == 5

        accepted_rollback, s_rb = store.check_and_update_seq_id("dev-1", 3, now_ts=1003.0)
        assert accepted_rollback is False
        assert s_rb.last_seq_id == 5

        # Independent device maintains its own seq_id sequence.
        accepted_other, s_other = store.check_and_update_seq_id("dev-2", 1, now_ts=1004.0)
        assert accepted_other is True
        assert s_other.last_seq_id == 1
    finally:
        store.close()


def test_consecutive_unknown_increments_and_resets_on_known_state() -> None:
    store = StateStore(":memory:")
    try:
        s1 = store.record_decision("dev-1", "act_1", "UNKNOWN", is_unknown=True, now_ts=100.0)
        s2 = store.record_decision("dev-1", "act_2", "UNKNOWN", is_unknown=True, now_ts=101.0)
        s3 = store.record_decision("dev-1", "act_3", "UNKNOWN", is_unknown=True, now_ts=102.0)
        assert (s1.consecutive_unknown, s2.consecutive_unknown, s3.consecutive_unknown) == (1, 2, 3)

        s4 = store.record_decision("dev-1", "act_4", "POPUP_CLEAR", is_unknown=False, now_ts=103.0)
        assert s4.consecutive_unknown == 0
        assert s4.last_action_id == "act_4"
        assert s4.last_state_label == "POPUP_CLEAR"
    finally:
        store.close()


def test_daily_bonus_and_building_timers_persistence(tmp_path: Path) -> None:
    db_file = tmp_path / "nested" / "brain.sqlite3"
    store = StateStore(db_file)
    try:
        assert store.is_daily_bonus_due("dev-1", now_ts=1000.0) is True
        store.set_daily_bonus_next_ts("dev-1", next_ts=87_400.0, now_ts=1000.0)
        assert store.is_daily_bonus_due("dev-1", now_ts=1001.0) is False
        assert store.is_daily_bonus_due("dev-1", now_ts=87_400.0) is True

        store.upsert_building_timer("dev-1", "factory_1", ready_at_ts=1500.0, now_ts=1000.0)
        store.upsert_building_timer("dev-1", "hardware_store", ready_at_ts=1200.0, now_ts=1000.0)
        store.upsert_building_timer("dev-1", "factory_1", ready_at_ts=1300.0, now_ts=1010.0)

        timers = store.get_building_timers("dev-1")
        assert [(t.building_key, t.ready_at_ts) for t in timers] == [
            ("hardware_store", 1200.0),
            ("factory_1", 1300.0),
        ]
        assert store.get_next_ready_timestamp("dev-1", after_ts=1050.0) == 1200.0

        cleared = store.clear_ready_building_timers("dev-1", up_to_ts=1250.0)
        assert cleared == 1
        assert store.get_next_ready_timestamp("dev-1", after_ts=1250.0) == 1300.0
    finally:
        store.close()

    # Reopen on disk and confirm SQLite durability.
    reopened = StateStore(db_file)
    try:
        session = reopened.get_session("dev-1")
        assert session is not None
        assert session.daily_bonus_next_ts == 87_400.0
        assert reopened.get_next_ready_timestamp("dev-1", after_ts=1250.0) == 1300.0
    finally:
        reopened.close()
