"""SQLite persistence for device sessions, seq_id idempotency, building timers, and unknown counts."""

from __future__ import annotations

import sqlite3
import threading
import time
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class DeviceSession:
    device_id: str
    last_seq_id: int
    last_action_id: str | None
    last_state_label: str | None
    consecutive_unknown: int
    daily_bonus_next_ts: float
    updated_at: float


@dataclass(frozen=True)
class BuildingTimer:
    device_id: str
    building_key: str
    ready_at_ts: float
    updated_at: float


class StateStore:
    """Thread-safe SQLite store backing per-device automation state."""

    def __init__(self, db_path: str | Path = ":memory:") -> None:
        self._db_path_str = str(db_path)
        self._lock = threading.RLock()
        if self._db_path_str != ":memory:":
            path = Path(self._db_path_str)
            path.parent.mkdir(parents=True, exist_ok=True)
        self._conn = sqlite3.connect(self._db_path_str, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self.init_schema()

    def init_schema(self) -> None:
        with self._lock:
            if self._db_path_str != ":memory:":
                self._conn.execute("PRAGMA journal_mode=WAL;")
            self._conn.execute(
                """
                CREATE TABLE IF NOT EXISTS device_sessions (
                    device_id TEXT PRIMARY KEY,
                    last_seq_id INTEGER NOT NULL DEFAULT -1,
                    last_action_id TEXT,
                    last_state_label TEXT,
                    consecutive_unknown INTEGER NOT NULL DEFAULT 0,
                    daily_bonus_next_ts REAL NOT NULL DEFAULT 0.0,
                    updated_at REAL NOT NULL
                )
                """
            )
            self._conn.execute(
                """
                CREATE TABLE IF NOT EXISTS building_timers (
                    device_id TEXT NOT NULL,
                    building_key TEXT NOT NULL,
                    ready_at_ts REAL NOT NULL,
                    updated_at REAL NOT NULL,
                    PRIMARY KEY (device_id, building_key)
                )
                """
            )
            self._conn.commit()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def get_session(self, device_id: str) -> DeviceSession | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM device_sessions WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            return self._row_to_session(row) if row is not None else None

    def get_or_create_session(
        self,
        device_id: str,
        now_ts: float | None = None,
    ) -> DeviceSession:
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            existing = self.get_session(device_id)
            if existing is not None:
                return existing
            self._conn.execute(
                """
                INSERT INTO device_sessions (
                    device_id, last_seq_id, last_action_id, last_state_label,
                    consecutive_unknown, daily_bonus_next_ts, updated_at
                ) VALUES (?, -1, NULL, NULL, 0, 0.0, ?)
                """,
                (device_id, ts),
            )
            self._conn.commit()
            session = self.get_session(device_id)
            assert session is not None
            return session

    def check_and_update_seq_id(
        self,
        device_id: str,
        seq_id: int,
        now_ts: float | None = None,
    ) -> tuple[bool, DeviceSession]:
        """
        Idempotency guard per SPEC Section 4.5.
        Returns (accepted, session): accepted=False if seq_id <= last_seq_id.
        """
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            session = self.get_or_create_session(device_id, now_ts=ts)
            if seq_id <= session.last_seq_id:
                return False, session
            self._conn.execute(
                """
                UPDATE device_sessions
                SET last_seq_id = ?, updated_at = ?
                WHERE device_id = ?
                """,
                (seq_id, ts, device_id),
            )
            self._conn.commit()
            updated = self.get_session(device_id)
            assert updated is not None
            return True, updated

    def record_decision(
        self,
        device_id: str,
        action_id: str,
        state_label: str,
        is_unknown: bool,
        now_ts: float | None = None,
    ) -> DeviceSession:
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            session = self.get_or_create_session(device_id, now_ts=ts)
            next_unknown = session.consecutive_unknown + 1 if is_unknown else 0
            self._conn.execute(
                """
                UPDATE device_sessions
                SET last_action_id = ?,
                    last_state_label = ?,
                    consecutive_unknown = ?,
                    updated_at = ?
                WHERE device_id = ?
                """,
                (action_id, state_label, next_unknown, ts, device_id),
            )
            self._conn.commit()
            updated = self.get_session(device_id)
            assert updated is not None
            return updated

    def set_daily_bonus_next_ts(
        self,
        device_id: str,
        next_ts: float,
        now_ts: float | None = None,
    ) -> DeviceSession:
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            self.get_or_create_session(device_id, now_ts=ts)
            self._conn.execute(
                """
                UPDATE device_sessions
                SET daily_bonus_next_ts = ?, updated_at = ?
                WHERE device_id = ?
                """,
                (next_ts, ts, device_id),
            )
            self._conn.commit()
            updated = self.get_session(device_id)
            assert updated is not None
            return updated

    def is_daily_bonus_due(
        self,
        device_id: str,
        now_ts: float | None = None,
    ) -> bool:
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            session = self.get_or_create_session(device_id, now_ts=ts)
            return ts >= session.daily_bonus_next_ts

    def upsert_building_timer(
        self,
        device_id: str,
        building_key: str,
        ready_at_ts: float,
        now_ts: float | None = None,
    ) -> BuildingTimer:
        ts = time.time() if now_ts is None else now_ts
        with self._lock:
            self.get_or_create_session(device_id, now_ts=ts)
            self._conn.execute(
                """
                INSERT INTO building_timers (device_id, building_key, ready_at_ts, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(device_id, building_key)
                DO UPDATE SET ready_at_ts = excluded.ready_at_ts,
                              updated_at = excluded.updated_at
                """,
                (device_id, building_key, ready_at_ts, ts),
            )
            self._conn.commit()
            return BuildingTimer(
                device_id=device_id,
                building_key=building_key,
                ready_at_ts=ready_at_ts,
                updated_at=ts,
            )

    def get_building_timers(self, device_id: str) -> list[BuildingTimer]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT device_id, building_key, ready_at_ts, updated_at
                FROM building_timers
                WHERE device_id = ?
                ORDER BY ready_at_ts ASC, building_key ASC
                """,
                (device_id,),
            ).fetchall()
            return [
                BuildingTimer(
                    device_id=row["device_id"],
                    building_key=row["building_key"],
                    ready_at_ts=float(row["ready_at_ts"]),
                    updated_at=float(row["updated_at"]),
                )
                for row in rows
            ]

    def get_next_ready_timestamp(
        self,
        device_id: str,
        after_ts: float | None = None,
    ) -> float | None:
        """
        Returns the earliest future ready timestamp across building timers (and scheduled daily bonus),
        or None if no future cooldown timers are scheduled.
        """
        now = time.time() if after_ts is None else after_ts
        with self._lock:
            candidates: list[float] = []
            row = self._conn.execute(
                """
                SELECT MIN(ready_at_ts) AS earliest
                FROM building_timers
                WHERE device_id = ? AND ready_at_ts > ?
                """,
                (device_id, now),
            ).fetchone()
            if row is not None and row["earliest"] is not None:
                candidates.append(float(row["earliest"]))

            session = self.get_session(device_id)
            if session is not None and session.daily_bonus_next_ts > now:
                candidates.append(session.daily_bonus_next_ts)

            return min(candidates) if candidates else None

    def clear_ready_building_timers(
        self,
        device_id: str,
        up_to_ts: float,
    ) -> int:
        with self._lock:
            cursor = self._conn.execute(
                """
                DELETE FROM building_timers
                WHERE device_id = ? AND ready_at_ts <= ?
                """,
                (device_id, up_to_ts),
            )
            self._conn.commit()
            return cursor.rowcount

    @staticmethod
    def _row_to_session(row: sqlite3.Row) -> DeviceSession:
        return DeviceSession(
            device_id=row["device_id"],
            last_seq_id=int(row["last_seq_id"]),
            last_action_id=row["last_action_id"],
            last_state_label=row["last_state_label"],
            consecutive_unknown=int(row["consecutive_unknown"]),
            daily_bonus_next_ts=float(row["daily_bonus_next_ts"]),
            updated_at=float(row["updated_at"]),
        )
