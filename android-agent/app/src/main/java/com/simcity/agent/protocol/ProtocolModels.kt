package com.simcity.agent.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val PROTOCOL_VERSION = "1.0"

private val VALID_ROTATIONS = setOf(0, 90, 180, 270)

/**
 * Shared kotlinx.serialization JSON configuration for Protocol v1.
 * Keeps defaults emitted on the wire and aligns the polymorphic action discriminator on "type".
 */
val ProtocolJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    classDiscriminator = "type"
}

private fun requireNormalizedPoint(point: List<Float>, fieldName: String) {
    require(point.size == 2) { "$fieldName must contain exactly 2 normalized coordinates [nx, ny]" }
    require(point.all { it.isFinite() && it in 0.0f..1.0f }) {
        "$fieldName coordinates must be finite values in [0.0, 1.0]"
    }
}

@Serializable
data class HealthResponse(
    val status: String = "ok",
    @SerialName("protocol_version") val protocolVersion: String = PROTOCOL_VERSION,
) {
    init {
        require(status.isNotBlank()) { "status must not be blank" }
        require(protocolVersion == PROTOCOL_VERSION) {
            "Unsupported protocol_version: $protocolVersion"
        }
    }
}

@Serializable
data class StatusResponse(
    val status: String = "ok",
    @SerialName("protocol_version") val protocolVersion: String = PROTOCOL_VERSION,
    @SerialName("enabled_templates_count") val enabledTemplatesCount: Int = 0,
    @SerialName("debug_save_frames_enabled") val debugSaveFramesEnabled: Boolean = false,
    @SerialName("saved_frames_count") val savedFramesCount: Int = 0,
    @SerialName("server_time_ms") val serverTimeMs: Long = 0L,
) {
    init {
        require(status.isNotBlank()) { "status must not be blank" }
        require(protocolVersion == PROTOCOL_VERSION) {
            "Unsupported protocol_version: $protocolVersion"
        }
        require(enabledTemplatesCount >= 0) { "enabled_templates_count must be non-negative" }
        require(savedFramesCount >= 0) { "saved_frames_count must be non-negative" }
        require(serverTimeMs >= 0L) { "server_time_ms must be non-negative" }
    }
}

@Serializable
enum class ActionExecutionStatus {
    OK,
    CANCELLED,
    PERMISSION_LOST,
    EXECUTION_ERROR,
    NONE,
}

@Serializable
enum class GlobalActionKey {
    BACK,
    HOME,
}

@Serializable
data class ScreenInfo(
    @SerialName("phys_w") val physW: Int,
    @SerialName("phys_h") val physH: Int,
    @SerialName("capture_w") val captureW: Int,
    @SerialName("capture_h") val captureH: Int,
    val rotation: Int,
) {
    init {
        require(physW > 0 && physH > 0) { "Physical screen dimensions must be positive" }
        require(captureW > 0 && captureH > 0) { "Capture dimensions must be positive" }
        require(rotation in VALID_ROTATIONS) {
            "rotation must be one of $VALID_ROTATIONS, got $rotation"
        }
    }
}

@Serializable
data class LastActionResult(
    @SerialName("action_id") val actionId: String? = null,
    val status: ActionExecutionStatus = ActionExecutionStatus.NONE,
    @SerialName("executed_count") val executedCount: Int = 0,
    @SerialName("elapsed_ms") val elapsedMs: Long = 0L,
    @SerialName("error_code") val errorCode: String? = null,
) {
    init {
        require(executedCount >= 0) { "executed_count must be non-negative" }
        require(elapsedMs >= 0L) { "elapsed_ms must be non-negative" }
    }
}

@Serializable
data class TickMeta(
    @SerialName("protocol_version") val protocolVersion: String = PROTOCOL_VERSION,
    @SerialName("device_id") val deviceId: String,
    @SerialName("seq_id") val seqId: Long,
    @SerialName("timestamp_ms") val timestampMs: Long,
    val screen: ScreenInfo,
    @SerialName("battery_pct") val batteryPct: Int,
    @SerialName("last_action_result") val lastActionResult: LastActionResult,
) {
    init {
        require(protocolVersion == PROTOCOL_VERSION) {
            "Unsupported protocol_version: $protocolVersion"
        }
        require(deviceId.isNotBlank()) { "device_id must not be blank" }
        require(seqId >= 0L) { "seq_id must be non-negative" }
        require(timestampMs >= 0L) { "timestamp_ms must be non-negative" }
        require(batteryPct in 0..100) { "battery_pct must be in 0..100" }
    }
}

@Serializable
sealed class AgentAction {
    @Serializable
    @SerialName("TAP")
    data class Tap(
        val pos: List<Float>,
        @SerialName("hold_ms") val holdMs: Int? = null,
        @SerialName("jitter_px") val jitterPx: Float? = null,
    ) : AgentAction() {
        init {
            requireNormalizedPoint(pos, "pos")
            if (holdMs != null) {
                require(holdMs > 0) { "hold_ms must be positive" }
            }
            if (jitterPx != null) {
                require(jitterPx.isFinite() && jitterPx >= 0.0f) {
                    "jitter_px must be a non-negative finite float"
                }
            }
        }
    }

    @Serializable
    @SerialName("BEZIER_DRAG")
    data class BezierDrag(
        val start: List<Float>,
        val end: List<Float>,
        @SerialName("pickup_hold_ms") val pickupHoldMs: Int? = null,
        @SerialName("duration_ms") val durationMs: Int? = null,
        @SerialName("hover_hold_ms") val hoverHoldMs: Int? = null,
        val curvature: Float? = null,
    ) : AgentAction() {
        init {
            requireNormalizedPoint(start, "start")
            requireNormalizedPoint(end, "end")
            if (pickupHoldMs != null) {
                require(pickupHoldMs > 0) { "pickup_hold_ms must be positive" }
            }
            if (durationMs != null) {
                require(durationMs > 0) { "duration_ms must be positive" }
            }
            if (hoverHoldMs != null) {
                require(hoverHoldMs > 0) { "hover_hold_ms must be positive" }
            }
            if (curvature != null) {
                require(curvature.isFinite() && curvature in -1.0f..1.0f) {
                    "curvature must be finite and within [-1.0, 1.0]"
                }
            }
        }
    }

    @Serializable
    @SerialName("WAIT")
    data class Wait(
        @SerialName("duration_ms") val durationMs: Int,
    ) : AgentAction() {
        init {
            require(durationMs > 0) { "duration_ms must be positive" }
        }
    }

    @Serializable
    @SerialName("GLOBAL_ACTION")
    data class GlobalAction(
        val key: GlobalActionKey,
    ) : AgentAction()

    @Serializable
    @SerialName("SLEEP")
    data class Sleep(
        @SerialName("duration_ms") val durationMs: Int,
        val reason: String? = null,
    ) : AgentAction() {
        init {
            require(durationMs > 0) { "duration_ms must be positive" }
        }
    }
}

@Serializable
data class CaptureOptions(
    @SerialName("webp_quality") val webpQuality: Int = 70,
    @SerialName("max_side_px") val maxSidePx: Int = 720,
    val roi: List<Float>? = null,
) {
    init {
        require(webpQuality in 1..100) { "webp_quality must be in 1..100" }
        require(maxSidePx > 0) { "max_side_px must be positive" }
        if (roi != null) {
            require(roi.size == 4) { "roi must contain 4 normalized coordinates [x1, y1, x2, y2]" }
            require(roi.all { it.isFinite() && it in 0.0f..1.0f }) {
                "roi coordinates must be finite values in [0.0, 1.0]"
            }
            require(roi[0] < roi[2] && roi[1] < roi[3]) {
                "roi must satisfy x1 < x2 and y1 < y2"
            }
        }
    }
}

@Serializable
data class TickResponse(
    @SerialName("protocol_version") val protocolVersion: String = PROTOCOL_VERSION,
    @SerialName("action_id") val actionId: String,
    @SerialName("state_label") val stateLabel: String,
    val actions: List<AgentAction>,
    @SerialName("next_tick_delay_ms") val nextTickDelayMs: Int,
    @SerialName("capture_options") val captureOptions: CaptureOptions = CaptureOptions(),
) {
    init {
        require(protocolVersion == PROTOCOL_VERSION) {
            "Unsupported protocol_version: $protocolVersion"
        }
        require(actionId.isNotBlank()) { "action_id must not be blank" }
        require(stateLabel.isNotBlank()) { "state_label must not be blank" }
        require(nextTickDelayMs >= 0) { "next_tick_delay_ms must be non-negative" }
    }
}
