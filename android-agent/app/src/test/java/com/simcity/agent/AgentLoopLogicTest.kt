package com.simcity.agent

import com.simcity.agent.protocol.AgentAction
import com.simcity.agent.runtime.ApiClient
import com.simcity.agent.runtime.LoopSchedulingMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class AgentLoopLogicTest {

    @Test
    fun backoffProgressionMatchesSpecSection45() {
        val expectedBases = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L)
        expectedBases.forEachIndexed { idx, base ->
            val attempt = idx + 1
            val exact = LoopSchedulingMath.computeBackoffDelayMs(
                failureAttempt = attempt,
                random = Random(0L),
                maxJitterMs = 0L,
            )
            assertEquals(base, exact)

            val withJitter = LoopSchedulingMath.computeBackoffDelayMs(
                failureAttempt = attempt,
                random = Random(42L),
                maxJitterMs = 1_000L,
            )
            assertTrue(withJitter in base..(base + 1_000L))
        }
    }

    @Test
    fun sleepDelayTakesMaxOfNextTickAndSleepAction() {
        assertEquals(
            1200L,
            LoopSchedulingMath.computeSleepDelayMs(
                nextTickDelayMs = 1200,
                actions = listOf(AgentAction.Wait(durationMs = 350)),
            ),
        )
        assertEquals(
            60_000L,
            LoopSchedulingMath.computeSleepDelayMs(
                nextTickDelayMs = 1200,
                actions = listOf(AgentAction.Sleep(durationMs = 60_000, reason = "COOLDOWN")),
            ),
        )
        assertEquals(
            90_000L,
            LoopSchedulingMath.computeSleepDelayMs(
                nextTickDelayMs = 90_000,
                actions = listOf(AgentAction.Sleep(durationMs = 60_000)),
            ),
        )
    }

    @Test
    fun apiClientEndpointUrlNormalization() {
        assertEquals(
            "https://brain.example.com/v1/agent/tick",
            ApiClient.buildEndpointUrl("https://brain.example.com/", "/v1/agent/tick"),
        )
        assertEquals(
            "http://192.168.1.10:8000/v1/agent/tick",
            ApiClient.buildEndpointUrl("  http://192.168.1.10:8000  ", "v1/agent/tick"),
        )
        assertNull(ApiClient.buildEndpointUrl("not-a-url", "/v1/agent/tick"))
        assertNull(ApiClient.buildEndpointUrl("   ", "/v1/agent/tick"))
    }

    @Test
    fun batteryNormalizationClampsToProtocolBounds() {
        assertEquals(100, LoopSchedulingMath.normalizeBatteryPct(-1))
        assertEquals(0, LoopSchedulingMath.normalizeBatteryPct(0))
        assertEquals(82, LoopSchedulingMath.normalizeBatteryPct(82))
        assertEquals(100, LoopSchedulingMath.normalizeBatteryPct(120))
    }
}
