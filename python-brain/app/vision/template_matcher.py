"""OpenCV template matching framework with templates.json manifest loading and normalized coordinates."""

from __future__ import annotations

import io
import logging
from dataclasses import dataclass, field
from pathlib import Path
from typing import Literal

import cv2
import numpy as np
from PIL import Image
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator

from app.schemas import NormalizedRoi

logger = logging.getLogger(__name__)

MANIFEST_FILENAME = "templates.json"


class ReferenceResolution(BaseModel):
    model_config = ConfigDict(extra="forbid")

    width: int = Field(..., gt=0)
    height: int = Field(..., gt=0)
    orientation: Literal["landscape", "portrait"] = "landscape"


class TemplateManifestEntry(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(..., min_length=1)
    file: str = Field(..., min_length=1)
    threshold: float = Field(default=0.85, ge=0.0, le=1.0, allow_inf_nan=False)
    roi: NormalizedRoi | None = None
    priority: str | None = None
    description: str = ""
    enabled: bool = True

    @field_validator("name", "file")
    @classmethod
    def _validate_non_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("field must not be blank")
        return value.strip()

    @field_validator("roi")
    @classmethod
    def _validate_roi(cls, value: NormalizedRoi | None) -> NormalizedRoi | None:
        if value is not None:
            x1, y1, x2, y2 = value
            if not (x1 < x2 and y1 < y2):
                raise ValueError("roi must satisfy x1 < x2 and y1 < y2")
        return value


class TemplateManifest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    schema_version: Literal["1.0"] = "1.0"
    reference_resolution: ReferenceResolution | None = None
    templates: list[TemplateManifestEntry] = Field(default_factory=list)


@dataclass(frozen=True)
class TemplateSpec:
    name: str
    image_gray: np.ndarray
    threshold: float = 0.85
    roi: tuple[float, float, float, float] | None = None
    description: str = ""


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
    """Multi-template OpenCV matcher with manifest loading and safe empty-dir degradation."""

    SUPPORTED_EXTS = {".png", ".webp", ".jpg", ".jpeg"}

    def __init__(self, templates_dir: str | Path | None = None) -> None:
        self._templates: dict[str, TemplateSpec] = {}
        self._missing_files: list[str] = []
        self._manifest: TemplateManifest | None = None
        if templates_dir is not None:
            self.load_templates_from_dir(Path(templates_dir))

    @property
    def template_names(self) -> list[str]:
        return sorted(self._templates.keys())

    @property
    def missing_files(self) -> list[str]:
        return list(self._missing_files)

    @property
    def manifest(self) -> TemplateManifest | None:
        return self._manifest

    def get_spec(self, name: str) -> TemplateSpec | None:
        return self._templates.get(name)

    def register_template(
        self,
        name: str,
        image: np.ndarray,
        threshold: float = 0.85,
        roi: tuple[float, float, float, float] | None = None,
        description: str = "",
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
            description=description,
        )

    @staticmethod
    def load_manifest(manifest_path: Path) -> TemplateManifest:
        """Strictly loads and validates a templates.json manifest file."""
        return TemplateManifest.model_validate_json(manifest_path.read_text(encoding="utf-8"))

    def load_templates_from_dir(
        self,
        templates_dir: Path,
        default_threshold: float = 0.85,
    ) -> int:
        """
        Loads templates from [templates_dir].
        - If templates.json exists, loads entries according to its thresholds & ROIs,
          safely skipping missing image files (recorded in missing_files).
        - If templates.json is absent, falls back to loading any image files in the directory.
        - Safely degrades to 0 loaded templates if the directory is missing, empty, or malformed.
        """
        self._missing_files.clear()
        self._manifest = None

        if not templates_dir.exists() or not templates_dir.is_dir():
            return 0

        manifest_path = templates_dir / MANIFEST_FILENAME
        if manifest_path.is_file():
            try:
                manifest = self.load_manifest(manifest_path)
            except (OSError, ValidationError, ValueError) as exc:
                logger.warning("Failed to parse %s, degrading safely: %s", manifest_path, exc)
                return 0
            self._manifest = manifest
            return self._load_from_manifest(templates_dir, manifest)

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

    def _load_from_manifest(self, templates_dir: Path, manifest: TemplateManifest) -> int:
        base_resolved = templates_dir.resolve()
        loaded = 0
        for entry in manifest.templates:
            if not entry.enabled:
                continue
            candidate = (templates_dir / entry.file).resolve()
            if not candidate.is_relative_to(base_resolved):
                logger.warning("Skipping unsafe template path outside templates_dir: %s", entry.file)
                self._missing_files.append(entry.file)
                continue
            if not candidate.is_file():
                self._missing_files.append(entry.file)
                continue
            img = decode_image_bytes(candidate.read_bytes())
            if img is None:
                logger.warning("Failed to decode template image %s", candidate)
                self._missing_files.append(entry.file)
                continue
            self.register_template(
                name=entry.name,
                image=img,
                threshold=entry.threshold,
                roi=entry.roi,
                description=entry.description,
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
