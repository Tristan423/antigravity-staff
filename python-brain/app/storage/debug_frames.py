"""Single-worker sample storage shared by tick, status, and the mobile console."""

from __future__ import annotations

import hashlib
import logging
import re
import threading
from dataclasses import dataclass
from pathlib import Path

from app.config import Settings
from app.schemas import TickMeta

logger = logging.getLogger(__name__)
MAX_PREVIEW_BYTES = 8 * 1024 * 1024


@dataclass(frozen=True)
class Sample:
    key: str
    path: Path
    size: int
    modified_ms: int


class DebugFrames:
    def __init__(self, settings: Settings):
        directory = settings.debug_save_frames_dir.strip()
        self.limit = settings.debug_save_frames_max
        self.root = Path(directory) if directory and self.limit > 0 else None
        self.enabled = self.root is not None
        self._lock = threading.Lock()

    def _samples(self) -> list[Sample]:
        if self.root is None or not self.root.exists():
            return []
        root = self.root.resolve()
        samples = []
        for path in root.iterdir():
            if path.suffix.lower() != ".webp" or path.is_symlink() or not path.is_file():
                continue
            stat = path.stat()
            # The client never supplies a path. Replacing a file invalidates old selections.
            version = f"{path.name}:{stat.st_ino}:{stat.st_mtime_ns}:{stat.st_size}"
            key = hashlib.sha256(version.encode("utf-8", "surrogateescape")).hexdigest()[:32]
            samples.append(Sample(key, path, stat.st_size, stat.st_mtime_ns // 1_000_000))
        return samples

    def snapshot(self) -> tuple[bool, list[Sample]]:
        with self._lock:
            return self.enabled, sorted(self._samples(), key=lambda f: f.modified_ms, reverse=True)

    def status(self) -> tuple[bool, int]:
        with self._lock:
            try:
                return self.enabled, len(self._samples()) if self.enabled else 0
            except OSError:
                logger.warning("Cannot count debug frames")
                return self.enabled, 0

    def set_enabled(self, enabled: bool) -> None:
        with self._lock:
            if enabled and self.root is None:
                raise ValueError("Set DEBUG_SAVE_FRAMES_DIR and a positive limit first")
            self.enabled = enabled

    def _select(self, key: str) -> Sample:
        for sample in self._samples():
            if sample.key == key:
                return sample
        raise FileNotFoundError

    def read(self, key: str) -> bytes:
        with self._lock:
            sample = self._select(key)
            if sample.size > MAX_PREVIEW_BYTES:
                raise ValueError("Sample too large")
            return sample.path.read_bytes()

    def delete(self, key: str) -> None:
        with self._lock:
            self._select(key).path.unlink()

    def save(self, meta: TickMeta, data: bytes) -> None:
        """A failed debug write must never prevent a tick response."""
        with self._lock:
            if not self.enabled or self.root is None or not data:
                return
            try:
                self.root.mkdir(parents=True, exist_ok=True)
                if len(self._samples()) >= self.limit:
                    return
                device = re.sub(r"[^A-Za-z0-9._-]+", "_", meta.device_id).strip("._") or "device"
                path = self.root / f"{device}_{meta.seq_id}_{meta.timestamp_ms}.webp"
                # Exclusive creation also rejects an existing symlink or another sample.
                with path.open("xb") as target:
                    target.write(data)
            except (OSError, ValueError):
                logger.warning("Failed to save debug frame for seq_id=%d", meta.seq_id)
