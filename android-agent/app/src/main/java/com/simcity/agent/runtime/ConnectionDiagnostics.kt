package com.simcity.agent.runtime

import com.simcity.agent.protocol.HealthResponse
import com.simcity.agent.protocol.StatusResponse
import java.net.URI
import java.net.URISyntaxException

enum class ConnectionIndicatorState(val label: String) {
    UNCHECKED("未检测"),
    CONNECTED("连接正常"),
    AUTH_FAILED("鉴权失败"),
    NETWORK_ERROR("网络异常"),
}

data class ParsedServerTarget(
    val isValid: Boolean,
    val hostDisplay: String,
    val normalizedBaseUrl: String?,
    val consoleUrl: String?,
    val errorMessage: String? = null,
)

sealed class HealthProbeOutcome {
    data class Reachable(val response: HealthResponse, val rttMs: Long) : HealthProbeOutcome()
    data class HttpFailure(val httpCode: Int, val message: String, val rttMs: Long) : HealthProbeOutcome()
    data class NetworkFailure(val message: String, val rttMs: Long) : HealthProbeOutcome()
}

sealed class StatusProbeOutcome {
    data class Ok(val response: StatusResponse, val rttMs: Long) : StatusProbeOutcome()
    data class AuthFailed(val httpCode: Int, val message: String, val rttMs: Long) : StatusProbeOutcome()
    data class HttpFailure(val httpCode: Int, val message: String, val rttMs: Long) : StatusProbeOutcome()
    data class NetworkFailure(val message: String, val rttMs: Long) : StatusProbeOutcome()
}

data class ConnectionCheckReport(
    val indicator: ConnectionIndicatorState,
    val healthRttMs: Long? = null,
    val statusRttMs: Long? = null,
    val httpCode: Int? = null,
    val enabledTemplatesCount: Int? = null,
    val debugSaveFramesEnabled: Boolean? = null,
    val savedFramesCount: Int? = null,
    val summary: String,
    val detail: String,
    val checkedAtMs: Long = 0L,
)

/**
 * Pure JVM URL parser and API token masker for the MainActivity connection status card.
 */
object ConnectionFormatting {

    fun parseServerTarget(rawUrl: String): ParsedServerTarget {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ParsedServerTarget(
                isValid = false,
                hostDisplay = "未配置",
                normalizedBaseUrl = null,
                consoleUrl = null,
                errorMessage = "未填写后端 URL",
            )
        }

        val normalized = trimmed.trimEnd('/')
        val uri = try {
            URI(normalized)
        } catch (_: URISyntaxException) {
            return ParsedServerTarget(
                isValid = false,
                hostDisplay = "URL 格式非法",
                normalizedBaseUrl = null,
                consoleUrl = null,
                errorMessage = "URL 语法非法，请检查空格或端口格式",
            )
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return ParsedServerTarget(
                isValid = false,
                hostDisplay = "URL 协议非法",
                normalizedBaseUrl = null,
                consoleUrl = null,
                errorMessage = "必须以 http:// 或 https:// 开头",
            )
        }

        val host = uri.host
        if (host.isNullOrBlank()) {
            return ParsedServerTarget(
                isValid = false,
                hostDisplay = "URL 缺少主机名",
                normalizedBaseUrl = null,
                consoleUrl = null,
                errorMessage = "URL 缺少有效域名或 IP，或端口号非法",
            )
        }

        val port = uri.port
        if (port != -1 && port !in 1..65535) {
            return ParsedServerTarget(
                isValid = false,
                hostDisplay = "URL 端口非法",
                normalizedBaseUrl = null,
                consoleUrl = null,
                errorMessage = "端口必须在 1..65535 范围内",
            )
        }

        val hostDisplay = if (port != -1) "$host:$port" else host
        return ParsedServerTarget(
            isValid = true,
            hostDisplay = hostDisplay,
            normalizedBaseUrl = normalized,
            consoleUrl = "$normalized/console",
            errorMessage = null,
        )
    }

    /**
     * Formats an API Bearer token for safe UI display without leaking secrets:
     * - empty -> "未配置"
     * - > 8 chars -> first 4 + "****" + last 4
     * - 5..8 chars -> first 2 + "****" + last 2
     * - 1..4 chars -> "****"
     */
    fun maskToken(rawToken: String): String {
        val trimmed = rawToken.trim()
        return when {
            trimmed.isEmpty() -> "未配置"
            trimmed.length > 8 -> "${trimmed.take(4)}****${trimmed.takeLast(4)}"
            trimmed.length >= 5 -> "${trimmed.take(2)}****${trimmed.takeLast(2)}"
            else -> "****"
        }
    }
}

/**
 * Pure JVM two-step connection diagnostics runner:
 * Step 1: GET /health (verifies DNS, TLS certificate, port reachability, and RTT)
 * Step 2: GET /v1/status with Bearer token (distinguishes 401/403 auth failure vs full OK)
 */
object ConnectionDiagnosticsRunner {

    suspend fun runCheck(
        baseUrl: String,
        apiToken: String,
        probeHealth: suspend (String) -> HealthProbeOutcome,
        probeStatus: suspend (String, String) -> StatusProbeOutcome,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): ConnectionCheckReport {
        val target = ConnectionFormatting.parseServerTarget(baseUrl)
        val normalizedUrl = target.normalizedBaseUrl
        if (!target.isValid || normalizedUrl == null) {
            return ConnectionCheckReport(
                indicator = ConnectionIndicatorState.NETWORK_ERROR,
                summary = "URL 非法",
                detail = target.errorMessage ?: "请填写合法的 http:// 或 https:// 后端地址",
                checkedAtMs = nowMs(),
            )
        }

        val healthResult = probeHealth(normalizedUrl)
        val healthRttMs = when (healthResult) {
            is HealthProbeOutcome.Reachable -> healthResult.rttMs
            is HealthProbeOutcome.HttpFailure -> {
                return ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.NETWORK_ERROR,
                    healthRttMs = healthResult.rttMs,
                    httpCode = healthResult.httpCode,
                    summary = "健康检查异常 (HTTP ${healthResult.httpCode})",
                    detail = "GET /health 返回 HTTP ${healthResult.httpCode} (${healthResult.rttMs}ms): ${healthResult.message}",
                    checkedAtMs = nowMs(),
                )
            }
            is HealthProbeOutcome.NetworkFailure -> {
                return ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.NETWORK_ERROR,
                    healthRttMs = healthResult.rttMs,
                    summary = "网络/证书不可达",
                    detail = "GET /health 失败 (${healthResult.rttMs}ms): ${healthResult.message}",
                    checkedAtMs = nowMs(),
                )
            }
        }

        val statusResult = probeStatus(normalizedUrl, apiToken.trim())
        return when (statusResult) {
            is StatusProbeOutcome.Ok -> {
                val payload = statusResult.response
                val saveDesc = if (payload.debugSaveFramesEnabled) {
                    "开启 (${payload.savedFramesCount} 张)"
                } else {
                    "关闭 (0 张)"
                }
                ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.CONNECTED,
                    healthRttMs = healthRttMs,
                    statusRttMs = statusResult.rttMs,
                    httpCode = 200,
                    enabledTemplatesCount = payload.enabledTemplatesCount,
                    debugSaveFramesEnabled = payload.debugSaveFramesEnabled,
                    savedFramesCount = payload.savedFramesCount,
                    summary = "全链路正常 (/health ${healthRttMs}ms)",
                    detail = "已启用模板: ${payload.enabledTemplatesCount} | 样张落盘: $saveDesc | /v1/status ${statusResult.rttMs}ms",
                    checkedAtMs = nowMs(),
                )
            }
            is StatusProbeOutcome.AuthFailed -> {
                ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.AUTH_FAILED,
                    healthRttMs = healthRttMs,
                    statusRttMs = statusResult.rttMs,
                    httpCode = statusResult.httpCode,
                    summary = "Token 鉴权失败 (HTTP ${statusResult.httpCode})",
                    detail = "/health 可达 (${healthRttMs}ms)，但 /v1/status 返回 HTTP ${statusResult.httpCode}，请核对 API Token",
                    checkedAtMs = nowMs(),
                )
            }
            is StatusProbeOutcome.HttpFailure -> {
                ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.NETWORK_ERROR,
                    healthRttMs = healthRttMs,
                    statusRttMs = statusResult.rttMs,
                    httpCode = statusResult.httpCode,
                    summary = "状态接口异常 (HTTP ${statusResult.httpCode})",
                    detail = "/health 可达 (${healthRttMs}ms)，但 /v1/status 返回 HTTP ${statusResult.httpCode}（请确认服务端已更新并放行 /v1/status）",
                    checkedAtMs = nowMs(),
                )
            }
            is StatusProbeOutcome.NetworkFailure -> {
                ConnectionCheckReport(
                    indicator = ConnectionIndicatorState.NETWORK_ERROR,
                    healthRttMs = healthRttMs,
                    statusRttMs = statusResult.rttMs,
                    summary = "网络/证书异常",
                    detail = "/health 可达 (${healthRttMs}ms)，但 /v1/status 请求中断: ${statusResult.message}",
                    checkedAtMs = nowMs(),
                )
            }
        }
    }
}
