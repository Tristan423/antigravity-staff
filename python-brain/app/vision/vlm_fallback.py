"""Injectable VLM fallback interface and OpenAI-compatible multimodal adapter."""

from __future__ import annotations

import base64
import json
import logging
import threading
import time
from collections.abc import Callable
from typing import Protocol

import httpx
from pydantic import TypeAdapter, ValidationError

from app.config import Settings
from app.schemas import AgentAction, TickMeta

logger = logging.getLogger(__name__)

_ACTIONS_ADAPTER: TypeAdapter[list[AgentAction]] = TypeAdapter(list[AgentAction])
_MAX_VLM_ACTIONS = 3

_SYSTEM_PROMPT = (
    "You are a safety-first UI recovery assistant for SimCity BuildIt automation. "
    "Return ONLY a JSON object with key 'actions' containing 0 to 3 Protocol v1 atomic actions "
    "(TAP with normalized [x, y] in [0.0, 1.0], GLOBAL_ACTION with key BACK or HOME, WAIT, or SLEEP). "
    "Never click purchase buttons or SimCash prompts. If uncertain, return {\"actions\": []}."
)


class VlmFallbackProvider(Protocol):
    """Hook invoked by StateMachine when a device hits >= 3 consecutive UNKNOWN frames."""

    def suggest_recovery(
        self,
        meta: TickMeta,
        frame_bytes: bytes | None,
    ) -> list[AgentAction] | None:
        ...


class NoopVlmFallback:
    """Safe default stub making zero outbound requests so deterministic recovery runs."""

    def suggest_recovery(
        self,
        meta: TickMeta,
        frame_bytes: bytes | None,
    ) -> list[AgentAction] | None:
        return None


class OpenAICompatibleVlmFallback:
    """
    Lightweight OpenAI-compatible /chat/completions multimodal fallback adapter.

    Features:
    - Configurable timeout and per-device cooldown rate limiting.
    - Strict Protocol v1 Pydantic validation of returned actions.
    - Fail-safe degradation: returns None on timeout, HTTP errors, rate-limit hit, or malformed JSON.
    """

    def __init__(
        self,
        base_url: str,
        api_key: str,
        model: str = "gpt-4o-mini",
        timeout_sec: float = 10.0,
        min_interval_sec: float = 60.0,
        http_client: httpx.Client | None = None,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._base_url = base_url.strip().rstrip("/")
        self._api_key = api_key.strip()
        self._model = model.strip() or "gpt-4o-mini"
        self._timeout_sec = timeout_sec
        self._min_interval_sec = min_interval_sec
        self._http_client = http_client
        self._clock = clock
        self._rate_lock = threading.Lock()
        self._last_call_by_device: dict[str, float] = {}

    def suggest_recovery(
        self,
        meta: TickMeta,
        frame_bytes: bytes | None,
    ) -> list[AgentAction] | None:
        if not self._base_url or not self._api_key:
            return None

        if not self._try_acquire_rate_limit(meta.device_id):
            logger.debug("VLM fallback rate-limited for device=%s", meta.device_id)
            return None

        payload = self._build_payload(meta, frame_bytes)
        endpoint = f"{self._base_url}/chat/completions"
        headers = {
            "Authorization": f"Bearer {self._api_key}",
            "Content-Type": "application/json",
        }

        try:
            response = self._post_json(endpoint, headers, payload)
        except Exception as exc:
            logger.warning("VLM fallback request failed (%s): %s", type(exc).__name__, exc)
            return None

        if response.status_code < 200 or response.status_code >= 300:
            logger.warning("VLM fallback HTTP %s", response.status_code)
            return None

        return self._parse_response_actions(response)

    def _try_acquire_rate_limit(self, device_id: str) -> bool:
        now = self._clock()
        with self._rate_lock:
            last_ts = self._last_call_by_device.get(device_id)
            if last_ts is not None and (now - last_ts) < self._min_interval_sec:
                return False
            self._last_call_by_device[device_id] = now
            return True

    def _post_json(
        self,
        url: str,
        headers: dict[str, str],
        payload: dict,
    ) -> httpx.Response:
        if self._http_client is not None:
            return self._http_client.post(
                url,
                headers=headers,
                json=payload,
                timeout=self._timeout_sec,
            )
        with httpx.Client(timeout=self._timeout_sec) as client:
            return client.post(url, headers=headers, json=payload)

    def _build_payload(self, meta: TickMeta, frame_bytes: bytes | None) -> dict:
        user_content: list[dict] = [
            {
                "type": "text",
                "text": (
                    f"device_id={meta.device_id}, seq_id={meta.seq_id}, "
                    f"screen={meta.screen.capture_w}x{meta.screen.capture_h}, "
                    f"rotation={meta.screen.rotation}. Suggest safe recovery actions JSON."
                ),
            }
        ]
        if frame_bytes:
            encoded = base64.b64encode(frame_bytes).decode("ascii")
            user_content.append(
                {
                    "type": "image_url",
                    "image_url": {"url": f"data:image/webp;base64,{encoded}"},
                }
            )

        return {
            "model": self._model,
            "temperature": 0.0,
            "max_tokens": 256,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": _SYSTEM_PROMPT},
                {"role": "user", "content": user_content},
            ],
        }

    @staticmethod
    def _parse_response_actions(response: httpx.Response) -> list[AgentAction] | None:
        try:
            body = response.json()
            content = body["choices"][0]["message"]["content"]
            if not isinstance(content, str):
                return None
            cleaned = _strip_markdown_fences(content)
            parsed = json.loads(cleaned)
            raw_actions = parsed.get("actions") if isinstance(parsed, dict) else None
            if not isinstance(raw_actions, list) or not raw_actions:
                return None
            actions = _ACTIONS_ADAPTER.validate_python(raw_actions[:_MAX_VLM_ACTIONS])
            return actions or None
        except (KeyError, IndexError, TypeError, ValueError, ValidationError) as exc:
            logger.warning("VLM fallback response parse/validation failed: %s", exc)
            return None


def _strip_markdown_fences(text: str) -> str:
    stripped = text.strip()
    if stripped.startswith("```"):
        lines = stripped.splitlines()
        if lines and lines[0].startswith("```"):
            lines = lines[1:]
        if lines and lines[-1].strip() == "```":
            lines = lines[:-1]
        return "\n".join(lines).strip()
    return stripped


def build_vlm_fallback(
    settings: Settings,
    http_client: httpx.Client | None = None,
) -> VlmFallbackProvider:
    """
    Factory selecting OpenAICompatibleVlmFallback only when both VLM_API_BASE_URL and
    VLM_API_KEY are explicitly configured; otherwise returns safe NoopVlmFallback.
    """
    if not settings.vlm_api_key.strip() or not settings.vlm_api_base_url.strip():
        return NoopVlmFallback()
    return OpenAICompatibleVlmFallback(
        base_url=settings.vlm_api_base_url,
        api_key=settings.vlm_api_key,
        model=settings.vlm_model,
        timeout_sec=settings.vlm_timeout_sec,
        min_interval_sec=settings.vlm_min_interval_sec,
        http_client=http_client,
    )
