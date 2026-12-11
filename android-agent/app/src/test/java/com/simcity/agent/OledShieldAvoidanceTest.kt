package com.simcity.agent

import com.simcity.agent.overlay.OledAvoidanceCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OledShieldAvoidanceTest {

    @Test
    fun captureAvoidanceHidesWaits60msCapturesAndRestoresVisible() = runBlocking {
        val events = mutableListOf<String>()

        val result = OledAvoidanceCoordinator.runWithAvoidance(
            isShieldAttached = { true },
            setShieldVisible = { visible -> events.add(if (visible) "VISIBLE" else "GONE") },
            waitMillis = { ms -> events.add("DELAY:$ms") },
            captureBlock = {
                events.add("CAPTURE")
                "webp_frame"
            },
        )

        assertEquals("webp_frame", result)
        assertEquals(
            listOf("GONE", "DELAY:60", "CAPTURE", "VISIBLE"),
            events,
        )
    }

    @Test
    fun captureAvoidanceAlwaysRestoresVisibleEvenWhenCaptureThrows() = runBlocking {
        val events = mutableListOf<String>()
        var caught = false

        try {
            OledAvoidanceCoordinator.runWithAvoidance(
                isShieldAttached = { true },
                setShieldVisible = { visible -> events.add(if (visible) "VISIBLE" else "GONE") },
                waitMillis = { ms -> events.add("DELAY:$ms") },
                captureBlock = {
                    events.add("CAPTURE_FAIL")
                    throw IllegalStateException("simulated capture failure")
                },
            )
        } catch (_: IllegalStateException) {
            caught = true
        }

        assertTrue(caught)
        assertEquals(
            listOf("GONE", "DELAY:60", "CAPTURE_FAIL", "VISIBLE"),
            events,
        )
    }

    @Test
    fun captureAvoidanceSkipsDelayWhenShieldDisabled() = runBlocking {
        val events = mutableListOf<String>()

        val result = OledAvoidanceCoordinator.runWithAvoidance(
            isShieldAttached = { false },
            setShieldVisible = { visible -> events.add(if (visible) "VISIBLE" else "GONE") },
            waitMillis = { ms -> events.add("DELAY:$ms") },
            captureBlock = {
                events.add("CAPTURE")
                42
            },
        )

        assertEquals(42, result)
        assertEquals(listOf("CAPTURE"), events)
    }
}
