package com.simcity.agent

import com.simcity.agent.capture.CaptureMath
import com.simcity.agent.gesture.BezierGestureMath
import com.simcity.agent.gesture.ScreenBounds
import com.simcity.agent.protocol.AgentAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.hypot

class BezierGestureMathTest {

    private val portraitBounds = ScreenBounds(width = 1080, height = 2400)
    private val landscapeBounds = ScreenBounds(width = 2400, height = 1080)

    @Test
    fun mapNormalizedToPixelsMapsInteriorCoordinatesInPortraitAndLandscape() {
        val portraitPoint = BezierGestureMath.mapNormalizedToPixels(0.5f, 0.25f, portraitBounds)
        assertEquals(540.0f, portraitPoint.x, 1e-3f)
        assertEquals(600.0f, portraitPoint.y, 1e-3f)

        val landscapePoint = BezierGestureMath.mapNormalizedToPixels(0.22f, 0.78f, landscapeBounds)
        assertEquals(528.0f, landscapePoint.x, 1e-3f)
        assertEquals(842.4f, landscapePoint.y, 1e-2f)
    }

    @Test
    fun mapNormalizedToPixelsClampsBoundaryAndOutOfRangeValues() {
        val low = BezierGestureMath.mapNormalizedToPixels(-0.5f, 0.0f, portraitBounds)
        assertEquals(0.005f * 1080f, low.x, 1e-3f)
        assertEquals(0.005f * 2400f, low.y, 1e-3f)

        val nearLow = BezierGestureMath.mapNormalizedToPixels(0.0049f, 0.001f, portraitBounds)
        assertEquals(0.005f * 1080f, nearLow.x, 1e-3f)
        assertEquals(0.005f * 2400f, nearLow.y, 1e-3f)

        val high = BezierGestureMath.mapNormalizedToPixels(1.0f, 1.5f, portraitBounds)
        assertEquals(0.995f * 1080f, high.x, 1e-3f)
        assertEquals(0.995f * 2400f, high.y, 1e-3f)

        val nearHigh = BezierGestureMath.mapNormalizedToPixels(0.9951f, 0.999f, portraitBounds)
        assertEquals(0.995f * 1080f, nearHigh.x, 1e-3f)
        assertEquals(0.995f * 2400f, nearHigh.y, 1e-3f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun clampNormalizedRejectsNaN() {
        BezierGestureMath.clampNormalized(Float.NaN)
    }

    @Test(expected = IllegalArgumentException::class)
    fun clampNormalizedRejectsInfinity() {
        BezierGestureMath.clampNormalized(Float.POSITIVE_INFINITY)
    }

    @Test
    fun buildTapPlanRespectsSigmaCapBoundsAndHoldRange() {
        val exactTap = BezierGestureMath.buildTapPlan(
            action = AgentAction.Tap(pos = listOf(0.5f, 0.5f), holdMs = 60, jitterPx = 0.0f),
            bounds = portraitBounds,
            random = Random(7L),
        )
        assertEquals(540.0f, exactTap.target.x, 1e-3f)
        assertEquals(1200.0f, exactTap.target.y, 1e-3f)
        assertEquals(60L, exactTap.holdMs)

        val seeded = Random(42L)
        val minX = BezierGestureMath.MIN_NORM * portraitBounds.width
        val maxX = BezierGestureMath.MAX_NORM * portraitBounds.width
        val minY = BezierGestureMath.MIN_NORM * portraitBounds.height
        val maxY = BezierGestureMath.MAX_NORM * portraitBounds.height

        var maxObservedDelta = 0.0f
        repeat(200) {
            val edgeTap = BezierGestureMath.buildTapPlan(
                action = AgentAction.Tap(pos = listOf(0.0f, 1.0f), jitterPx = 50.0f),
                bounds = portraitBounds,
                random = seeded,
            )
            assertTrue(edgeTap.target.x in minX..maxX)
            assertTrue(edgeTap.target.y in minY..maxY)
            assertTrue(
                edgeTap.holdMs in BezierGestureMath.TAP_HOLD_MIN_MS..BezierGestureMath.TAP_HOLD_MAX_MS,
            )

            val centerTap = BezierGestureMath.buildTapPlan(
                action = AgentAction.Tap(pos = listOf(0.5f, 0.5f), jitterPx = 50.0f),
                bounds = portraitBounds,
                random = seeded,
            )
            val dist = hypot(
                (centerTap.target.x - 540.0f).toDouble(),
                (centerTap.target.y - 1200.0f).toDouble(),
            ).toFloat()
            if (dist > maxObservedDelta) {
                maxObservedDelta = dist
            }
        }
        // Even with requested jitterPx=50, sigma is capped at 3px, so 200 samples stay well under 25px.
        assertTrue("Expected sigma <= 3px cap, got max delta $maxObservedDelta", maxObservedDelta < 25.0f)
    }

    @Test
    fun buildBezierDragPlanConnectsAllThreeStagesContinuouslyWithSpecDurations() {
        val seeded = Random(1234L)
        repeat(100) {
            val plan = BezierGestureMath.buildBezierDragPlan(
                action = AgentAction.BezierDrag(
                    start = listOf(0.22f, 0.78f),
                    end = listOf(0.51f, 0.42f),
                ),
                bounds = landscapeBounds,
                random = seeded,
            )

            assertEquals(plan.stage1Start.x + BezierGestureMath.MICRO_SHIFT_PX, plan.stage1End.x, 1e-4f)
            assertEquals(plan.stage1Start.y, plan.stage1End.y, 1e-4f)
            assertEquals(plan.stage1End, plan.stage2Start)
            assertEquals(plan.stage2End, plan.stage3Start)
            assertEquals(plan.stage3Start.x - BezierGestureMath.MICRO_SHIFT_PX, plan.stage3End.x, 1e-4f)
            assertEquals(plan.stage3Start.y, plan.stage3End.y, 1e-4f)

            assertTrue(
                plan.pickupHoldMs in BezierGestureMath.PICKUP_HOLD_MIN_MS..BezierGestureMath.PICKUP_HOLD_MAX_MS,
            )
            assertTrue(
                plan.dragDurationMs in BezierGestureMath.DRAG_DURATION_MIN_MS..BezierGestureMath.DRAG_DURATION_MAX_MS,
            )
            assertTrue(
                plan.hoverHoldMs in BezierGestureMath.HOVER_HOLD_MIN_MS..BezierGestureMath.HOVER_HOLD_MAX_MS,
            )
        }
    }

    @Test
    fun buildBezierDragPlanZeroCurvaturePlacesControlPointsCollinearly() {
        val plan = BezierGestureMath.buildBezierDragPlan(
            action = AgentAction.BezierDrag(
                start = listOf(0.20f, 0.80f),
                end = listOf(0.80f, 0.20f),
                pickupHoldMs = 70,
                durationMs = 480,
                hoverHoldMs = 110,
                curvature = 0.0f,
            ),
            bounds = portraitBounds,
        )

        val dx = plan.stage2End.x - plan.stage2Start.x
        val dy = plan.stage2End.y - plan.stage2Start.y
        assertEquals(plan.stage2Start.x + dx / 3.0f, plan.control1.x, 1e-3f)
        assertEquals(plan.stage2Start.y + dy / 3.0f, plan.control1.y, 1e-3f)
        assertEquals(plan.stage2Start.x + dx * (2.0f / 3.0f), plan.control2.x, 1e-3f)
        assertEquals(plan.stage2Start.y + dy * (2.0f / 3.0f), plan.control2.y, 1e-3f)

        val mid = BezierGestureMath.evaluateCubicBezier(
            plan.stage2Start,
            plan.control1,
            plan.control2,
            plan.stage2End,
            0.5f,
        )
        assertEquals((plan.stage2Start.x + plan.stage2End.x) / 2.0f, mid.x, 1e-2f)
        assertEquals((plan.stage2Start.y + plan.stage2End.y) / 2.0f, mid.y, 1e-2f)
    }

    @Test
    fun buildBezierDragPlanOffsetsControlPointsPerpendicularToChordByCurvature() {
        val posPlan = BezierGestureMath.buildBezierDragPlan(
            action = AgentAction.BezierDrag(
                start = listOf(0.50f, 0.78f),
                end = listOf(0.50f, 0.32f),
                curvature = 0.12f,
            ),
            bounds = portraitBounds,
        )
        val negPlan = BezierGestureMath.buildBezierDragPlan(
            action = AgentAction.BezierDrag(
                start = listOf(0.50f, 0.78f),
                end = listOf(0.50f, 0.32f),
                curvature = -0.12f,
            ),
            bounds = portraitBounds,
        )

        val dx = posPlan.stage2End.x - posPlan.stage2Start.x
        val dy = posPlan.stage2End.y - posPlan.stage2Start.y
        val chordLength = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // Verify control1 offset from 1/3 chord point is orthogonal to chord and has length = 0.12 * chordLength.
        val base1X = posPlan.stage2Start.x + dx / 3.0f
        val base1Y = posPlan.stage2Start.y + dy / 3.0f
        val off1X = posPlan.control1.x - base1X
        val off1Y = posPlan.control1.y - base1Y

        val dotProduct = off1X * dx + off1Y * dy
        assertEquals(0.0f, dotProduct, 1e-1f)
        assertEquals(chordLength * 0.12f, hypot(off1X.toDouble(), off1Y.toDouble()).toFloat(), 1e-2f)

        // Positive and negative curvature bow symmetrically to opposite sides of the chord.
        assertEquals(base1X - off1X, negPlan.control1.x, 1e-2f)
        assertEquals(base1Y - off1Y, negPlan.control1.y, 1e-2f)

        // Cubic Bezier starts strictly at stage2Start and ends strictly at stage2End.
        val b0 = BezierGestureMath.evaluateCubicBezier(
            posPlan.stage2Start,
            posPlan.control1,
            posPlan.control2,
            posPlan.stage2End,
            0.0f,
        )
        val b1 = BezierGestureMath.evaluateCubicBezier(
            posPlan.stage2Start,
            posPlan.control1,
            posPlan.control2,
            posPlan.stage2End,
            1.0f,
        )
        assertEquals(posPlan.stage2Start.x, b0.x, 1e-4f)
        assertEquals(posPlan.stage2Start.y, b0.y, 1e-4f)
        assertEquals(posPlan.stage2End.x, b1.x, 1e-4f)
        assertEquals(posPlan.stage2End.y, b1.y, 1e-4f)

        // At t=0.5, symmetric normal control points yield midpoint deviation of 0.75 * curvature * chordLength.
        val mid = BezierGestureMath.evaluateCubicBezier(
            posPlan.stage2Start,
            posPlan.control1,
            posPlan.control2,
            posPlan.stage2End,
            0.5f,
        )
        val chordMidX = (posPlan.stage2Start.x + posPlan.stage2End.x) / 2.0f
        val chordMidY = (posPlan.stage2Start.y + posPlan.stage2End.y) / 2.0f
        val midDeviation = hypot(
            (mid.x - chordMidX).toDouble(),
            (mid.y - chordMidY).toDouble(),
        ).toFloat()
        assertEquals(0.75f * 0.12f * chordLength, midDeviation, 1e-1f)
    }

    @Test
    fun buildBezierDragPlanClampsControlPointsInsidePhysicalScreenNearEdges() {
        val plan = BezierGestureMath.buildBezierDragPlan(
            action = AgentAction.BezierDrag(
                start = listOf(0.99f, 0.90f),
                end = listOf(0.99f, 0.10f),
                curvature = 0.85f,
            ),
            bounds = portraitBounds,
        )

        assertTrue(plan.control1.x in 0.0f..portraitBounds.width.toFloat())
        assertTrue(plan.control1.y in 0.0f..portraitBounds.height.toFloat())
        assertTrue(plan.control2.x in 0.0f..portraitBounds.width.toFloat())
        assertTrue(plan.control2.y in 0.0f..portraitBounds.height.toFloat())
    }

    @Test
    fun captureMathScalesLongSideTo720PreservingAspectRatioWithoutUpscaling() {
        assertEquals(324 to 720, CaptureMath.computeScaledCaptureSize(1080, 2400, 720))
        assertEquals(720 to 324, CaptureMath.computeScaledCaptureSize(2400, 1080, 720))
        assertEquals(480 to 640, CaptureMath.computeScaledCaptureSize(480, 640, 720))
        val (w, h) = CaptureMath.computeScaledCaptureSize(1440, 3120, 720)
        assertEquals(720, h)
        assertTrue(w % 2 == 0)
        assertTrue(abs(w.toFloat() / h.toFloat() - 1440f / 3120f) < 0.01f)
    }

    @Test
    fun captureMathComputesRowStridePaddedWidth() {
        assertEquals(324, CaptureMath.computePaddedWidth(width = 324, pixelStride = 4, rowStride = 1296))
        assertEquals(336, CaptureMath.computePaddedWidth(width = 324, pixelStride = 4, rowStride = 1344))
    }
}
