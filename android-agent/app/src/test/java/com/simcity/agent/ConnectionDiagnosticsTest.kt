package com.simcity.agent

import com.simcity.agent.protocol.HealthResponse
import com.simcity.agent.protocol.ProtocolJson
import com.simcity.agent.protocol.StatusResponse
import com.simcity.agent.runtime.ConnectionDiagnosticsRunner
import com.simcity.agent.runtime.ConnectionFormatting
import com.simcity.agent.runtime.ConnectionIndicatorState
import com.simcity.agent.runtime.HealthProbeOutcome
import com.simcity.agent.runtime.StatusProbeOutcome
import com.simcity.agent.runtime.TickHistoryBuffer
import com.simcity.agent.runtime.TickHistoryRecord
import com.simcity.agent.runtime.TickSource
import com.simcity.agent.runtime.TickSummaryFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionDiagnosticsTest {

    @Test
    fun parseServerTargetExtractsHostPortAndConsoleUrl() {
        val withPort = ConnectionFormatting.parseServerTarget("  https://brain.example.com:8443/  ")
        assertTrue(withPort.isValid)
        assertEquals("brain.example.com:8443", withPort.hostDisplay)
        assertEquals("https://brain.example.com:8443", withPort.normalizedBaseUrl)
        assertEquals("https://brain.example.com:8443/console", withPort.consoleUrl)
        assertNull(withPort.errorMessage)

        val defaultPort = ConnectionFormatting.parseServerTarget("https://brain.example.com")
        assertTrue(defaultPort.isValid)
        assertEquals("brain.example.com", defaultPort.hostDisplay)
        assertEquals("https://brain.example.com/console", defaultPort.consoleUrl)

        val lanHttp = ConnectionFormatting.parseServerTarget("http://192.168.1.25:8000/")
        assertTrue(lanHttp.isValid)
        assertEquals("192.168.1.25:8000", lanHttp.hostDisplay)

        val invalidSamples = listOf(
            "",
            "   ",
            "not-a-url",
            "ftp://brain.example.com:8443",
            "https://",
            "https://bad host:8443",
            "https://brain.example.com:99999",
        )
        for (bad in invalidSamples) {
            val parsed = ConnectionFormatting.parseServerTarget(bad)
            assertFalse("Expected invalid URL for '$bad'", parsed.isValid)
            assertNull(parsed.normalizedBaseUrl)
            assertNull(parsed.consoleUrl)
        }
    }

    @Test
    fun maskTokenHandlesEmptyShortMediumAndFullTokens() {
        assertEquals("未配置", ConnectionFormatting.maskToken(""))
        assertEquals("未配置", ConnectionFormatting.maskToken("   "))
        assertEquals("****", ConnectionFormatting.maskToken("a"))
        assertEquals("****", ConnectionFormatting.maskToken("abcd"))
        assertEquals("12****56", ConnectionFormatting.maskToken("123456"))
        assertEquals("12****78", ConnectionFormatting.maskToken("12345678"))
        assertEquals("abcd****wxyz", ConnectionFormatting.maskToken("  abcdef123456wxyz  "))
    }

    @Test
    fun connectionCheckDistinguishesHealthFailure401AndFullOk() = runBlocking {
        // 1. /health network/TLS failure -> NETWORK_ERROR and short-circuits before /v1/status.
        var statusProbeCalled = false
        val healthFailReport = ConnectionDiagnosticsRunner.runCheck(
            baseUrl = "https://brain.example.com:8443",
            apiToken = "valid-secret-token",
            probeHealth = {
                HealthProbeOutcome.NetworkFailure(
                    message = "SSLHandshakeException: cert expired",
                    rttMs = 120L,
                )
            },
            probeStatus = { _, _ ->
                statusProbeCalled = true
                error("should not be called when /health fails")
            },
            nowMs = { 1765440000100L },
        )
        assertFalse(statusProbeCalled)
        assertEquals(ConnectionIndicatorState.NETWORK_ERROR, healthFailReport.indicator)
        assertEquals(120L, healthFailReport.healthRttMs)
        assertTrue(healthFailReport.detail.contains("SSLHandshakeException"))

        // 2. /health OK + /v1/status HTTP 401 -> AUTH_FAILED.
        val authFailReport = ConnectionDiagnosticsRunner.runCheck(
            baseUrl = "https://brain.example.com:8443",
            apiToken = "wrong-token",
            probeHealth = {
                HealthProbeOutcome.Reachable(
                    response = HealthResponse(status = "ok"),
                    rttMs = 45L,
                )
            },
            probeStatus = { _, _ ->
                StatusProbeOutcome.AuthFailed(
                    httpCode = 401,
                    message = "Invalid Bearer token",
                    rttMs = 30L,
                )
            },
            nowMs = { 1765440000200L },
        )
        assertEquals(ConnectionIndicatorState.AUTH_FAILED, authFailReport.indicator)
        assertEquals(401, authFailReport.httpCode)
        assertEquals(45L, authFailReport.healthRttMs)
        assertEquals(30L, authFailReport.statusRttMs)

        // 3. /health OK + /v1/status HTTP 200 -> CONNECTED with template count and saved frames status.
        val okReport = ConnectionDiagnosticsRunner.runCheck(
            baseUrl = "https://brain.example.com:8443/",
            apiToken = "real-secret-token",
            probeHealth = {
                HealthProbeOutcome.Reachable(
                    response = HealthResponse(status = "ok"),
                    rttMs = 38L,
                )
            },
            probeStatus = { _, _ ->
                StatusProbeOutcome.Ok(
                    response = StatusResponse(
                        status = "ok",
                        enabledTemplatesCount = 4,
                        debugSaveFramesEnabled = true,
                        savedFramesCount = 12,
                        serverTimeMs = 1765440000300L,
                    ),
                    rttMs = 26L,
                )
            },
            nowMs = { 1765440000300L },
        )
        assertEquals(ConnectionIndicatorState.CONNECTED, okReport.indicator)
        assertEquals(200, okReport.httpCode)
        assertEquals(4, okReport.enabledTemplatesCount)
        assertEquals(true, okReport.debugSaveFramesEnabled)
        assertEquals(12, okReport.savedFramesCount)
        assertTrue(okReport.detail.contains("4"))
        assertTrue(okReport.detail.contains("12 张"))
    }

    @Test
    fun statusResponseDeserializesPythonBrainWireJson() {
        val wireJson = """
            {
              "status": "ok",
              "protocol_version": "1.0",
              "enabled_templates_count": 3,
              "debug_save_frames_enabled": true,
              "saved_frames_count": 17,
              "server_time_ms": 1765440000999
            }
        """.trimIndent()
        val parsed = ProtocolJson.decodeFromString(StatusResponse.serializer(), wireJson)
        assertEquals("ok", parsed.status)
        assertEquals("1.0", parsed.protocolVersion)
        assertEquals(3, parsed.enabledTemplatesCount)
        assertTrue(parsed.debugSaveFramesEnabled)
        assertEquals(17, parsed.savedFramesCount)
        assertEquals(1765440000999L, parsed.serverTimeMs)
    }

    @Test
    fun tickHistoryBufferCapsAtTwentyNewestFirstAndFormatsReceipts() {
        val buffer = TickHistoryBuffer(maxSize = 20)
        for (i in 1L..25L) {
            buffer.add(
                TickHistoryRecord(
                    seqId = i,
                    timestampMs = 1765440000000L + i * 1000L,
                    source = TickSource.REMOTE_LOOP,
                    captureWidth = 720,
                    captureHeight = 324,
                    frameBytesSize = 60_416,
                    httpCode = 200,
                    rttMs = 185L,
                    stateLabel = "UNKNOWN",
                    nextWaitMs = 5_000L,
                    succeeded = true,
                ),
            )
        }
        val snapshot = buffer.snapshot()
        assertEquals(20, snapshot.size)
        assertEquals(25L, snapshot.first().seqId)
        assertEquals(6L, snapshot.last().seqId)

        val okRecord = snapshot.last()
        assertEquals("OK #6 | 720x324 59KB | 185ms | 下次 5s", TickSummaryFormatter.formatHudReceipt(okRecord))
        val notif = TickSummaryFormatter.formatNotificationSummary(okRecord)
        assertTrue(notif.contains("#6"))
        assertTrue(notif.contains("HTTP 200"))
        assertTrue(notif.contains("720x324(横屏)"))
        assertTrue(notif.contains("59KB"))
        assertTrue(notif.contains("185ms"))

        val authFail = okRecord.copy(httpCode = 401, succeeded = false, stateLabel = "AUTH_ERROR")
        assertEquals("401 鉴权失败", TickSummaryFormatter.formatHudReceipt(authFail))
        assertEquals("竖屏", TickSummaryFormatter.orientationTag(324, 720))
    }
}
