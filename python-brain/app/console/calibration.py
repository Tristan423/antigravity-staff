"""Write versioned, offline template drafts. No write access to the live manifest."""

from __future__ import annotations

import threading
from contextlib import closing
from pathlib import Path
from uuid import uuid4

import cv2
import numpy as np
from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field

from app.config import Settings
from app.planner.state_machine import TEMPLATE_PROD_ITEM, StateMachine
from app.schemas import LastActionResult, ScreenInfo, TickMeta
from app.storage.state_store import StateStore
from app.vision.template_matcher import (
    MANIFEST_FILENAME,
    TemplateManifest,
    TemplateManifestEntry,
    TemplateMatcher,
)
from app.vision.vlm_fallback import NoopVlmFallback


class Crop(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    name: str = Field(pattern=r"^[a-z][a-z0-9_]{0,47}$")
    x: int = Field(ge=0)
    y: int = Field(ge=0)
    width: int = Field(ge=4)
    height: int = Field(ge=4)
    replace: bool = False


class Drafts:
    """Share the production matcher for reads only. Publish each draft by manifest swap."""

    def __init__(self, directory: str, live: TemplateMatcher):
        self.root = Path(directory) / ".console"
        self.live = live
        self.lock = threading.Lock()

    def _file(self, name: str) -> Path:
        path = self.root / name
        if (
            self.root.is_symlink()
            or path.is_symlink()
            or path.name != name
            or not path.resolve().is_relative_to(self.root.resolve())
        ):
            raise HTTPException(409, "模板路径无效，请检查草稿目录")
        return path

    def _manifest(self) -> TemplateManifest:
        path = self._file(MANIFEST_FILENAME)
        if not path.exists():
            return TemplateManifest()
        try:
            manifest = TemplateMatcher.load_manifest(path)
        except ValueError as exc:
            raise HTTPException(409, "模板清单损坏，已停止写入") from exc
        for entry in manifest.templates:
            if not self._file(entry.file).is_file():
                raise HTTPException(409, "草稿图片缺失，请检查或恢复清单")
        return manifest

    def names(self) -> list[str]:
        with self.lock:
            return [entry.name for entry in self._manifest().templates]

    def matcher(self) -> TemplateMatcher:
        # Build a fresh matcher so running ticks cannot observe partially edited templates.
        with self.lock:
            manifest = self._manifest()
            result = TemplateMatcher()
            for name in self.live.template_names:
                spec = self.live.get_spec(name)
                result.register_template(name, spec.image_gray, spec.threshold, spec.roi)
            for entry in manifest.templates:
                if entry.enabled:
                    draft = cv2.imread(str(self._file(entry.file)), cv2.IMREAD_COLOR)
                    if draft is None:
                        raise HTTPException(409, "无法解码模板草稿")
                    result.register_template(entry.name, draft, entry.threshold, entry.roi)
            return result

    def save(self, frame: np.ndarray, crop: Crop) -> dict:
        x, y, w, h = crop.x, crop.y, crop.width, crop.height
        if x + w > frame.shape[1] or y + h > frame.shape[0]:
            raise HTTPException(422, "选框超出原图范围")
        image = frame[y : y + h, x : x + w]
        gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
        if gray.std() < 1.0:
            raise HTTPException(422, "选框接近纯色，请包含更清晰的轮廓")
        with self.lock:
            manifest = self._manifest()
            entries = {entry.name: entry for entry in manifest.templates}
            existing = entries.get(crop.name)
            if existing is not None and not crop.replace:
                raise HTTPException(409, "已存在同名草稿，请确认后再替换")
            original = self.live.manifest or TemplateManifest()
            base = existing or next((e for e in original.templates if e.name == crop.name), None)
            filename = f"{crop.name}-{uuid4().hex}.png"
            entry = (
                base.model_copy(update={"file": filename, "enabled": True})
                if base
                else TemplateManifestEntry(name=crop.name, file=filename)
            )
            # Run the same search region and threshold as offline replay.
            probe = TemplateMatcher()
            probe.register_template(entry.name, image, entry.threshold, entry.roi)
            match = probe.match_template(frame, entry.name)
            if entry.roi:
                left, top, right, bottom = entry.roi
                fh, fw = frame.shape[:2]
                if not (
                    int(left * fw) <= x
                    and x + w <= int(right * fw)
                    and int(top * fh) <= y
                    and y + h <= int(bottom * fh)
                ):
                    raise HTTPException(422, "选框超出该模板的搜索区域，请调整框选或改用新名称")
            if match is None:
                raise HTTPException(422, "自检未达到模板阈值")
            ok, encoded = cv2.imencode(".png", image)
            if not ok:
                raise HTTPException(422, "裁剪编码失败")
            entries[entry.name] = entry
            updated = manifest.model_copy(update={"templates": list(entries.values())})
            self.root.mkdir(parents=True, exist_ok=True)
            target = self._file(filename)
            temp = self._file(f".{uuid4().hex}.tmp")
            try:
                with target.open("xb") as out:
                    out.write(encoded.tobytes())
                with temp.open("x", encoding="utf-8") as out:
                    out.write(updated.model_dump_json(indent=2))
                if existing is not None:
                    # Preserve a working previous manifest and its versioned PNGs for rollback.
                    previous = self._file(f"before-{filename}.json")
                    with previous.open("x", encoding="utf-8") as out:
                        out.write(manifest.model_dump_json(indent=2))
                temp.replace(self._file(MANIFEST_FILENAME))
            except OSError:
                target.unlink(missing_ok=True)
                raise
            finally:
                temp.unlink(missing_ok=True)
        return {
            "name": entry.name,
            "score": match.score,
            "threshold": entry.threshold,
            "bbox_norm": match.bbox_norm,
            "offline": True,
        }


def replay(data: bytes, matcher: TemplateMatcher, settings: Settings) -> dict:
    """Start with an empty device session on every replay. Never call the configured VLM."""
    perception = matcher.analyze_frame(data)
    width, height = perception.frame_width, perception.frame_height
    if not width or not height:
        raise HTTPException(422, "样张无法解码")
    meta = TickMeta(
        device_id="offline",
        seq_id=1,
        timestamp_ms=0,
        battery_pct=100,
        screen=ScreenInfo(
            phys_w=width, phys_h=height, capture_w=width, capture_h=height, rotation=0
        ),
        last_action_result=LastActionResult(),
    )
    with closing(StateStore(":memory:")) as temporary:
        machine = StateMachine(temporary, settings, vlm_fallback=NoopVlmFallback())
        decision = machine.decide(meta, perception)
    return {
        "offline": True,
        "default_drag_origin": not perception.has(TEMPLATE_PROD_ITEM)
        and any(action.type == "BEZIER_DRAG" for action in decision.actions),
        "matches": list(perception.matches.values()),
        "decision": decision,
    }
