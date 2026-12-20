"""Pydantic v2 Protocol v1 schemas strictly aligned with android-agent ProtocolModels.kt."""

from __future__ import annotations

from enum import Enum
from typing import Annotated, Literal, Union

from pydantic import BaseModel, ConfigDict, Field, field_validator

PROTOCOL_VERSION: Literal["1.0"] = "1.0"

NormalizedCoord = Annotated[float, Field(ge=0.0, le=1.0, allow_inf_nan=False)]
NormalizedPoint = tuple[NormalizedCoord, NormalizedCoord]
NormalizedRoi = tuple[NormalizedCoord, NormalizedCoord, NormalizedCoord, NormalizedCoord]


class ProtocolBaseModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class HealthResponse(ProtocolBaseModel):
    status: str = Field(default="ok", min_length=1)
    protocol_version: Literal["1.0"] = PROTOCOL_VERSION

    @field_validator("status")
    @classmethod
    def _validate_status_not_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("status must not be blank")
        return value


class StatusResponse(ProtocolBaseModel):
    status: str = Field(default="ok", min_length=1)
    protocol_version: Literal["1.0"] = PROTOCOL_VERSION
    enabled_templates_count: int = Field(default=0, ge=0)
    debug_save_frames_enabled: bool = False
    saved_frames_count: int = Field(default=0, ge=0)
    server_time_ms: int = Field(..., ge=0)

    @field_validator("status")
    @classmethod
    def _validate_status_not_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("status must not be blank")
        return value



class ActionExecutionStatus(str, Enum):
    OK = "OK"
    CANCELLED = "CANCELLED"
    PERMISSION_LOST = "PERMISSION_LOST"
    EXECUTION_ERROR = "EXECUTION_ERROR"
    NONE = "NONE"


class GlobalActionKey(str, Enum):
    BACK = "BACK"
    HOME = "HOME"


class ScreenInfo(ProtocolBaseModel):
    phys_w: int = Field(..., gt=0)
    phys_h: int = Field(..., gt=0)
    capture_w: int = Field(..., gt=0)
    capture_h: int = Field(..., gt=0)
    rotation: Literal[0, 90, 180, 270]


class LastActionResult(ProtocolBaseModel):
    action_id: str | None = None
    status: ActionExecutionStatus = ActionExecutionStatus.NONE
    executed_count: int = Field(default=0, ge=0)
    elapsed_ms: int = Field(default=0, ge=0)
    error_code: str | None = None


class TickMeta(ProtocolBaseModel):
    protocol_version: Literal["1.0"] = PROTOCOL_VERSION
    device_id: str = Field(..., min_length=1)
    seq_id: int = Field(..., ge=0)
    timestamp_ms: int = Field(..., ge=0)
    screen: ScreenInfo
    battery_pct: int = Field(..., ge=0, le=100)
    last_action_result: LastActionResult

    @field_validator("device_id")
    @classmethod
    def _validate_device_id_not_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("device_id must not be blank")
        return value


class TapAction(ProtocolBaseModel):
    type: Literal["TAP"] = "TAP"
    pos: NormalizedPoint
    hold_ms: int | None = Field(default=None, gt=0)
    jitter_px: float | None = Field(default=None, ge=0.0, allow_inf_nan=False)


class BezierDragAction(ProtocolBaseModel):
    type: Literal["BEZIER_DRAG"] = "BEZIER_DRAG"
    start: NormalizedPoint
    end: NormalizedPoint
    pickup_hold_ms: int | None = Field(default=None, gt=0)
    duration_ms: int | None = Field(default=None, gt=0)
    hover_hold_ms: int | None = Field(default=None, gt=0)
    curvature: float | None = Field(default=None, ge=-1.0, le=1.0, allow_inf_nan=False)


class WaitAction(ProtocolBaseModel):
    type: Literal["WAIT"] = "WAIT"
    duration_ms: int = Field(..., gt=0)


class GlobalAction(ProtocolBaseModel):
    type: Literal["GLOBAL_ACTION"] = "GLOBAL_ACTION"
    key: GlobalActionKey


class SleepAction(ProtocolBaseModel):
    type: Literal["SLEEP"] = "SLEEP"
    duration_ms: int = Field(..., gt=0)
    reason: str | None = None


AgentAction = Annotated[
    Union[TapAction, BezierDragAction, WaitAction, GlobalAction, SleepAction],
    Field(discriminator="type"),
]


class CaptureOptions(ProtocolBaseModel):
    webp_quality: int = Field(default=70, ge=1, le=100)
    max_side_px: int = Field(default=720, gt=0)
    roi: NormalizedRoi | None = None

    @field_validator("roi")
    @classmethod
    def _validate_roi_bounds(cls, value: NormalizedRoi | None) -> NormalizedRoi | None:
        if value is not None:
            x1, y1, x2, y2 = value
            if not (x1 < x2 and y1 < y2):
                raise ValueError("roi must satisfy x1 < x2 and y1 < y2")
        return value


class TickResponse(ProtocolBaseModel):
    protocol_version: Literal["1.0"] = PROTOCOL_VERSION
    action_id: str = Field(..., min_length=1)
    state_label: str = Field(..., min_length=1)
    actions: list[AgentAction]
    next_tick_delay_ms: int = Field(..., ge=0)
    capture_options: CaptureOptions = Field(default_factory=CaptureOptions)

    @field_validator("action_id", "state_label")
    @classmethod
    def _validate_non_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("field must not be blank")
        return value
