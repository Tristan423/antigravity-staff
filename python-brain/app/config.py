"""Environment-backed configuration using Pydantic Settings."""

from __future__ import annotations

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    api_token: str = Field(default="", description="Bearer token protecting all /v1/* endpoints")
    db_path: str = Field(
        default="./data/simcity_brain.sqlite3",
        description="SQLite database file path or ':memory:'",
    )
    host: str = Field(default="0.0.0.0")
    port: int = Field(default=8000, ge=1, le=65535)
    log_level: str = Field(default="INFO")
    templates_dir: str = Field(default="./assets/templates")

    default_next_tick_delay_ms: int = Field(default=1200, ge=0)
    max_sleep_ms: int = Field(default=300_000, gt=0)
    unknown_deadlock_threshold: int = Field(default=3, ge=1)
    daily_bonus_interval_sec: int = Field(default=86_400, gt=0)
    default_production_duration_sec: int = Field(default=180, gt=0)

    # Optional OpenAI-compatible VLM fallback settings (disabled unless both URL and key are set).
    vlm_api_base_url: str = Field(default="")
    vlm_api_key: str = Field(default="")
    vlm_model: str = Field(default="gpt-4o-mini")
    vlm_timeout_sec: float = Field(default=10.0, gt=0.0)
    vlm_min_interval_sec: float = Field(default=60.0, ge=0.0)

    # Optional debug frame capture for UI template cropping (disabled when dir is empty).
    debug_save_frames_dir: str = Field(default="")
    debug_save_frames_max: int = Field(default=50, ge=0)
