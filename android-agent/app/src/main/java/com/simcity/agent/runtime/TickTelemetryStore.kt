package com.simcity.agent.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

enum class TickSource(val shortTag: String) {
    REMOTE_LOOP("循环"),
    SINGLE_SHOT("单次"),
}

data class TickHistoryRecord(
    val seqId: Long,
    val timestampMs: Long,
    val source: TickSource,
    val captureWidth: Int,
    val captureHeight: Int,
    val frameBytesSize: Int,
    val httpCode: Int?,
    val rttMs: Long,
    val stateLabel: String,
    val nextWaitMs: Long?,
    val succeeded: Boolean,
    val summaryNote: String = "",
)

data class LatestFramePreview(
    val webpBytes: ByteArray,
    val captureWidth: Int,
    val captureHeight: Int,
    val physWidth: Int,
    val physHeight: Int,
    val rotationDegrees: Int,
    val capturedAtMs: Long,
    val seqId: Long,
    val source: TickSource,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LatestFramePreview) return false
        return seqId == other.seqId &&
            capturedAtMs == other.capturedAtMs &&
            captureWidth == other.captureWidth &&
            captureHeight == other.captureHeight &&
            webpBytes.contentEquals(other.webpBytes)
    }

    override fun hashCode(): Int {
        var result = webpBytes.contentHashCode()
        result = 31 * result + captureWidth
        result = 31 * result + captureHeight
        result = 31 * result + capturedAtMs.hashCode()
        result = 31 * result + seqId.hashCode()
        return result
    }
}

/**
 * Pure JVM bounded newest-first history buffer (default cap: 20 records).
 */
class TickHistoryBuffer(val maxSize: Int = DEFAULT_MAX_RECORDS) {
    private val items = ArrayDeque<TickHistoryRecord>()

    init {
        require(maxSize > 0) { "maxSize must be positive" }
    }

    fun add(record: TickHistoryRecord): List<TickHistoryRecord> {
        items.addFirst(record)
        while (items.size > maxSize) {
            items.removeLast()
        }
        return items.toList()
    }

    fun snapshot(): List<TickHistoryRecord> = items.toList()

    fun clear() {
        items.clear()
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 20
    }
}

/**
 * Pure JVM formatting utilities for StatusHudOverlay pills, foreground notifications,
 * MainActivity history rows, and latest-frame preview captions.
 */
object TickSummaryFormatter {

    fun orientationTag(width: Int, height: Int): String = when {
        width <= 0 || height <= 0 -> "无帧"
        width >= height -> "横屏"
        else -> "竖屏"
    }

    fun formatKbRounded(bytes: Int): String {
        if (bytes <= 0) return "0KB"
        val kb = (bytes / 1024.0).roundToInt().coerceAtLeast(1)
        return "${kb}KB"
    }

    fun formatKbDecimal(bytes: Int): String {
        if (bytes <= 0) return "0.0 KB"
        return String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    }

    fun formatShortWait(waitMs: Long?): String {
        if (waitMs == null) return "单次"
        if (waitMs <= 0L) return "0s"
        if (waitMs < 1000L) return "${waitMs}ms"
        val sec = (waitMs / 1000.0).roundToInt().coerceAtLeast(1)
        return "${sec}s"
    }

    fun formatHudReceipt(record: TickHistoryRecord): String {
        if (record.httpCode == 401 || record.httpCode == 403) {
            return "${record.httpCode} 鉴权失败"
        }
        val resText = if (record.captureWidth > 0 && record.captureHeight > 0) {
            "${record.captureWidth}x${record.captureHeight} ${formatKbRounded(record.frameBytesSize)}"
        } else {
            "无帧"
        }
        val tail = when {
            record.source == TickSource.SINGLE_SHOT && record.succeeded -> "单次完成"
            record.nextWaitMs != null && record.succeeded -> "下次 ${formatShortWait(record.nextWaitMs)}"
            record.nextWaitMs != null -> "${formatShortWait(record.nextWaitMs)}重试"
            else -> record.stateLabel
        }
        return if (record.succeeded) {
            "OK #${record.seqId} | $resText | ${record.rttMs}ms | $tail"
        } else {
            val codeTag = record.httpCode?.let { "HTTP $it" } ?: "网络异常"
            "ERR #${record.seqId} ($codeTag) | $tail"
        }
    }

    fun formatNotificationSummary(record: TickHistoryRecord): String {
        val orientation = orientationTag(record.captureWidth, record.captureHeight)
        val resPart = if (record.captureWidth > 0 && record.captureHeight > 0) {
            "${record.captureWidth}x${record.captureHeight}($orientation) ${formatKbRounded(record.frameBytesSize)}"
        } else {
            "无帧"
        }
        val httpPart = record.httpCode?.let { "HTTP $it" } ?: "NET_ERR"
        val waitPart = if (record.source == TickSource.SINGLE_SHOT) {
            record.stateLabel
        } else {
            "下次 ${formatShortWait(record.nextWaitMs)}"
        }
        val prefix = if (record.source == TickSource.SINGLE_SHOT) "单次 " else ""
        return "$prefix#${record.seqId} $httpPart | $resPart | ${record.rttMs}ms | $waitPart"
    }

    fun formatHistoryLine(record: TickHistoryRecord): String {
        val timeText = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(record.timestampMs))
        val orientation = orientationTag(record.captureWidth, record.captureHeight)
        val resPart = if (record.captureWidth > 0 && record.captureHeight > 0) {
            "${record.captureWidth}x${record.captureHeight} $orientation ${formatKbRounded(record.frameBytesSize)}"
        } else {
            "无帧"
        }
        val statusTag = when {
            record.succeeded -> "OK(${record.httpCode ?: 200})"
            record.httpCode != null -> "ERR(${record.httpCode})"
            else -> "NET_ERR"
        }
        val waitPart = if (record.source == TickSource.SINGLE_SHOT) {
            "单次"
        } else {
            "下次 ${formatShortWait(record.nextWaitMs)}"
        }
        return "[$timeText][${record.source.shortTag}] #${record.seqId} $statusTag | $resPart | ${record.rttMs}ms | ${record.stateLabel} | $waitPart"
    }

    fun formatPreviewCaption(preview: LatestFramePreview): String {
        val timeText = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(preview.capturedAtMs))
        val orientation = orientationTag(preview.captureWidth, preview.captureHeight)
        val kb = formatKbDecimal(preview.webpBytes.size)
        return "最新帧 [${preview.source.shortTag} #${preview.seqId}]：${preview.captureWidth}x${preview.captureHeight}（$orientation）| $kb | $timeText"
    }
}

/**
 * Shared in-memory store holding the latest 20 structured tick records and latest captured frame.
 */
object TickTelemetryStore {
    private val lock = Any()
    private val buffer = TickHistoryBuffer(TickHistoryBuffer.DEFAULT_MAX_RECORDS)

    private val _history = MutableStateFlow<List<TickHistoryRecord>>(emptyList())
    val historyFlow: StateFlow<List<TickHistoryRecord>> = _history.asStateFlow()

    private val _latestFrame = MutableStateFlow<LatestFramePreview?>(null)
    val latestFrameFlow: StateFlow<LatestFramePreview?> = _latestFrame.asStateFlow()

    fun recordTick(record: TickHistoryRecord) {
        val updated = synchronized(lock) {
            buffer.add(record)
        }
        _history.value = updated
    }

    fun updateLatestFrame(preview: LatestFramePreview) {
        _latestFrame.value = preview
    }
}
