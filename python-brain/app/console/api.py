"""Public static shell and private sample APIs under the existing /v1/ Bearer middleware."""

from __future__ import annotations

import io
from contextlib import contextmanager
from pathlib import Path

from fastapi import APIRouter, HTTPException, Response
from fastapi.responses import FileResponse
from PIL import Image
from pydantic import BaseModel, ConfigDict

from app.config import Settings
from app.console.calibration import Crop, Drafts, replay
from app.storage.debug_frames import MAX_PREVIEW_BYTES, DebugFrames, Sample
from app.vision.template_matcher import TemplateMatcher, decode_image_bytes

STATIC = Path(__file__).with_name("static")
API = "/v1/admin"


class CaptureSetting(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    enabled: bool


@contextmanager
def storage_errors():
    try:
        yield
    except FileNotFoundError as exc:
        raise HTTPException(404, "样张已不存在，请刷新列表") from exc
    except (OSError, RuntimeError) as exc:
        raise HTTPException(503, "无法访问样张或模板，请检查服务端目录与权限") from exc
    except ValueError as exc:
        raise HTTPException(422, "样张过大或无法读取") from exc


def _describe(sample: Sample) -> dict:
    width = height = 0
    if sample.size <= MAX_PREVIEW_BYTES:
        try:
            with Image.open(sample.path, formats=["WEBP", "PNG", "JPEG"]) as image:
                width, height = image.size
        except (OSError, ValueError, Image.DecompressionBombError):
            pass  # Allow removing a corrupt file from the console.
    return {
        "id": sample.key,
        "bytes": sample.size,
        "timestamp_ms": sample.modified_ms,
        "width": width,
        "height": height,
    }


def _validated(data: bytes) -> str:
    try:
        with Image.open(io.BytesIO(data), formats=["WEBP", "PNG", "JPEG"]) as image:
            if image.width * image.height > 4096 * 4096 or getattr(image, "is_animated", False):
                raise HTTPException(422, "仅支持单帧、最多 1600 万像素的样张")
            image.verify()
            return Image.MIME[image.format]
    except (OSError, SyntaxError, ValueError, Image.DecompressionBombError) as exc:
        raise HTTPException(422, "样张已损坏或格式不受支持") from exc


def console_router(cfg: Settings, frames: DebugFrames, live: TemplateMatcher) -> APIRouter:
    router = APIRouter()
    drafts = Drafts(cfg.templates_dir, live)

    @router.get("/console", include_in_schema=False)
    @router.get("/console/", include_in_schema=False)
    def console():
        return FileResponse(STATIC / "index.html", media_type="text/html")

    @router.get("/console/app.css", include_in_schema=False)
    def stylesheet():
        return FileResponse(STATIC / "app.css", media_type="text/css")

    @router.get("/console/app.js", include_in_schema=False)
    def script():
        return FileResponse(STATIC / "app.js", media_type="text/javascript")

    @router.get(API + "/frames")
    def index():
        with storage_errors():
            enabled, samples = frames.snapshot()
            candidates = live.manifest.templates if live.manifest else []
            return {
                "enabled": enabled,
                "configured": frames.root is not None,
                "limit": frames.limit,
                "frames": [_describe(sample) for sample in samples],
                "templates": [{"name": entry.name, "roi": entry.roi} for entry in candidates],
                "live": live.template_names,
                "drafts": drafts.names(),
            }

    @router.put(API + "/capture")
    def set_capture(body: CaptureSetting):
        if body.enabled and frames.root is None:
            raise HTTPException(409, "请先配置 DEBUG_SAVE_FRAMES_DIR 和正数上限")
        frames.set_enabled(body.enabled)
        return {"enabled": body.enabled}

    @router.get(API + "/frames/{key}")
    def preview(key: str):
        with storage_errors():
            data = frames.read(key)
            return Response(data, media_type=_validated(data))

    @router.delete(API + "/frames/{key}", status_code=204)
    def remove(key: str):
        with storage_errors():
            frames.delete(key)
            return Response(status_code=204)

    @router.post(API + "/frames/{key}/templates")
    def crop(key: str, body: Crop):
        with storage_errors():
            data = frames.read(key)
            _validated(data)
            frame = decode_image_bytes(data)
            if frame is None:
                raise HTTPException(422, "样张解码失败")
            return drafts.save(frame, body)

    @router.post(API + "/frames/{key}/replay")
    def simulate(key: str):
        with storage_errors():
            data = frames.read(key)
            _validated(data)
            return replay(data, drafts.matcher(), cfg)

    return router
