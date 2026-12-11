"""OpenCV template matching framework with normalized [0.0, 1.0] coordinate output."""

from __future__ import annotations

import io
from dataclasses import dataclass, field
from pathlib import Path

import cv2
import numpy as np
from PIL import Image


@dataclass(frozen=True)
class TemplateSpec:
    name: str
    image_gray: np.ndarray
    threshold: float = 0.85
    roi: tuple[float, float, float, float] | None = None


@dataclass(frozen=True)
class TemplateMatch:
    name: str
    score: float
    center_norm: tuple[float, float]
    bbox_norm: tuple[float, float, float, float]


@dataclass(frozen=True)
class FramePerception:
    matches: dict[str, TemplateMatch] = field(default_factory=dict)
    frame_width: int = 0
    frame_height: int = 0

    def has(self, name: str) -> bool:
        return name in self.matches

    def get(self, name: str) -> TemplateMatch | None:
        return self.matches.get(name)


def pixel_to_norm(px: float, py: float, width: int, height: int) -> tuple[float, float]:
    """Converts pixel coordinates into clamped normalized [0.0, 1.0] coordinates."""
    if width <= 0 or height <= 0:
        raise ValueError(f"Frame dimensions must be positive, got {width}x{height}")
    nx = min(max(px / float(width), 0.0), 1.0)
    ny = min(max(py / float(height), 0.0), 1.0)
    return (nx, ny)


def decode_image_bytes(frame_bytes: bytes) -> np.ndarray | None:
    """Decodes WebP/PNG/JPEG frame bytes into an OpenCV BGR ndarray."""
    if not frame_bytes:
        return None
    buf = np.frombuffer(frame_bytes, dtype=np.uint8)
    decoded = cv2.imdecode(buf, cv2.IMREAD_COLOR)
    if decoded is not None and decoded.size > 0:
        return decoded
    # Fallback through Pillow in case OpenCV lacks a specific codec variant.
    try:
        with Image.open(io.BytesIO(frame_bytes)) as pil_img:
            rgb = np.array(pil_img.convert("RGB"))
            return cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
    except Exception:
        return None


class TemplateMatcher:
    """Multi-template OpenCV matcher producing normalized coordinates relative to the frame."""

    SUPPORTED_EXTS = {".png", ".webp", ".jpg", ".jpeg"}

    def __init__(self, templates_dir: str | Path | None = None) -> None:
        self._templates: dict[str, TemplateSpec] = {}
        if templates_dir is not None:
            self.load_templates_from_dir(Path(templates_dir))

    @property
    def template_names(self) -> list[str]:
        return sorted(self._templates.keys())

    def register_template(
        self,
        name: str,
        image: np.ndarray,
        threshold: float = 0.85,
        roi: tuple[float, float, float, float] | None = None,
    ) -> None:
        if not name or not name.strip():
            raise ValueError("Template name must not be blank")
        if not (0.0 <= threshold <= 1.0):
            raise ValueError("threshold must be in [0.0, 1.0]")
        gray = self._to_gray(image)
        if gray.size == 0:
            raise ValueError(f"Template '{name}' image is empty")
        self._templates[name] = TemplateSpec(
            name=name,
            image_gray=gray,
            threshold=threshold,
            roi=roi,
        )

    def load_templates_from_dir(
        self,
        templates_dir: Path,
        default_threshold: float = 0.85,
    ) -> int:
        if not templates_dir.exists() or not templates_dir.is_dir():
            return 0
        loaded = 0
        for file_path in sorted(templates_dir.iterdir()):
            if not file_path.is_file():
                continue
            if file_path.suffix.lower() not in self.SUPPORTED_EXTS:
                continue
            img = decode_image_bytes(file_path.read_bytes())
            if img is None:
                continue
            self.register_template(
                name=file_path.stem,
                image=img,
                threshold=default_threshold,
            )
            loaded += 1
        return loaded

    def match_template(
        self,
        frame_bgr: np.ndarray,
        name: str,
    ) -> TemplateMatch | None:
        spec = self._templates.get(name)
        if spec is None:
            return None

        frame_gray = self._to_gray(frame_bgr)
        frame_h, frame_w = frame_gray.shape[:2]
        if frame_h <= 0 or frame_w <= 0:
            return None

        x_off = 0
        y_off = 0
        search_region = frame_gray
        if spec.roi is not None:
            rx1, ry1, rx2, ry2 = spec.roi
            x1 = max(0, min(frame_w - 1, int(rx1 * frame_w)))
            y1 = max(0, min(frame_h - 1, int(ry1 * frame_h)))
            x2 = max(x1 + 1, min(frame_w, int(rx2 * frame_w)))
            y2 = max(y1 + 1, min(frame_h, int(ry2 * frame_h)))
            search_region = frame_gray[y1:y2, x1:x2]
            x_off = x1
            y_off = y1

        tmpl_h, tmpl_w = spec.image_gray.shape[:2]
        reg_h, reg_w = search_region.shape[:2]
        if tmpl_h > reg_h or tmpl_w > reg_w:
            return None

        result = cv2.matchTemplate(search_region, spec.image_gray, cv2.TM_CCOEFF_NORMED)
        _, max_val, _, max_loc = cv2.minMaxLoc(result)
        score = float(max_val)
        if score < spec.threshold:
            return None

        abs_x = x_off + max_loc[0]
        abs_y = y_off + max_loc[1]
        center_norm = pixel_to_norm(
            abs_x + tmpl_w / 2.0,
            abs_y + tmpl_h / 2.0,
            frame_w,
            frame_h,
        )
        top_left_norm = pixel_to_norm(abs_x, abs_y, frame_w, frame_h)
        bottom_right_norm = pixel_to_norm(abs_x + tmpl_w, abs_y + tmpl_h, frame_w, frame_h)
        return TemplateMatch(
            name=spec.name,
            score=score,
            center_norm=center_norm,
            bbox_norm=(
                top_left_norm[0],
                top_left_norm[1],
                bottom_right_norm[0],
                bottom_right_norm[1],
            ),
        )

    def analyze_frame(self, frame_bytes: bytes | None) -> FramePerception:
        if not frame_bytes:
            return FramePerception()
        frame_bgr = decode_image_bytes(frame_bytes)
        if frame_bgr is None:
            return FramePerception()
        frame_h, frame_w = frame_bgr.shape[:2]
        matches: dict[str, TemplateMatch] = {}
        for name in self._templates:
            matched = self.match_template(frame_bgr, name)
            if matched is not None:
                matches[name] = matched
        return FramePerception(
            matches=matches,
            frame_width=frame_w,
            frame_height=frame_h,
        )

    @staticmethod
    def _to_gray(image: np.ndarray) -> np.ndarray:
        if image.ndim == 2:
            return image
        if image.shape[2] == 4:
            return cv2.cvtColor(image, cv2.COLOR_BGRA2GRAY)
        return cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
