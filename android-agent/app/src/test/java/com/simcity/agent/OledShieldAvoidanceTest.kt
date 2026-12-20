package com.simcity.agent

import com.simcity.agent.overlay.OledAvoidanceCoordinator
import com.simcity.agent.overlay.UnifiedOverlayAvoidanceCoordinator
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

    @Test
    fun unifiedAvoidanceHidesBothOledAndStatusHudBeforeCaptureAndRestoresBoth() = runBlocking {
        val events = mutableListOf<String>()

        val frame = UnifiedOverlayAvoidanceCoordinator.runWithAvoidance(
            isOledVisible = { true },
            isHudVisible = { true },
            setOledVisible = { visible -> events.add(if (visible) "OLED:VISIBLE" else "OLED:GONE") },
            setHudVisible = { visible -> events.add(if (visible) "HUD:VISIBLE" else "HUD:GONE") },
            waitMillis = { ms -> events.add("DELAY:$ms") },
            captureBlock = {
                events.add("CAPTURE")
                "clean_webp"
            },
        )

        assertEquals("clean_webp", frame)
        assertEquals(
            listOf("OLED:GONE", "HUD:GONE", "DELAY:60", "CAPTURE", "OLED:VISIBLE", "HUD:VISIBLE"),
            events,
        )
    }

    @Test
    fun unifiedAvoidanceRestoresBothOverlaysInFinallyWhenCaptureThrows() = runBlocking {
        val events = mutableListOf<String>()
        var caught = false

        try {
            UnifiedOverlayAvoidanceCoordinator.runWithAvoidance(
                isOledVisible = { true },
                isHudVisible = { true },
                setOledVisible = { visible -> events.add(if (visible) "OLED:VISIBLE" else "OLED:GONE") },
                setHudVisible = { visible -> events.add(if (visible) "HUD:VISIBLE" else "HUD:GONE") },
                waitMillis = { ms -> events.add("DELAY:$ms") },
                captureBlock = {
                    events.add("CAPTURE_BOOM")
                    throw RuntimeException("simulated ImageReader failure")
                },
            )
        } catch (_: RuntimeException) {
            caught = true
        }

        assertTrue(caught)
        assertEquals(
            listOf("OLED:GONE", "HUD:GONE", "DELAY:60", "CAPTURE_BOOM", "OLED:VISIBLE", "HUD:VISIBLE"),
            events,
        )
    }

    @Test
    fun unifiedAvoidanceHandlesHudOnlyAndBothOffWithoutUnnecessaryDelay() = runBlocking {
        val hudOnlyEvents = mutableListOf<String>()
        UnifiedOverlayAvoidanceCoordinator.runWithAvoidance(
            isOledVisible = { false },
            isHudVisible = { true },
            setOledVisible = { visible -> hudOnlyEvents.add("OLED:$visible") },
            setHudVisible = { visible -> hudOnlyEvents.add(if (visible) "HUD:VISIBLE" else "HUD:GONE") },
            waitMillis = { ms -> hudOnlyEvents.add("DELAY:$ms") },
            captureBlock = { hudOnlyEvents.add("CAPTURE") },
        )
        assertEquals(
            listOf("HUD:GONE", "DELAY:60", "CAPTURE", "HUD:VISIBLE"),
            hudOnlyEvents,
        )

        val bothOffEvents = mutableListOf<String>()
        UnifiedOverlayAvoidanceCoordinator.runWithAvoidance(
            isOledVisible = { false },
            isHudVisible = { false },
            setOledVisible = { bothOffEvents.add("OLED") },
            setHudVisible = { bothOffEvents.add("HUD") },
            waitMillis = { ms -> bothOffEvents.add("DELAY:$ms") },
            captureBlock = { bothOffEvents.add("CAPTURE") },
        )
        assertEquals(listOf("CAPTURE"), bothOffEvents)
    }
}
