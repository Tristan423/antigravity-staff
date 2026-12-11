package com.simcity.agent.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.simcity.agent.protocol.ActionExecutionStatus
import com.simcity.agent.protocol.AgentAction
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Random
import kotlin.coroutines.resume

data class Point2D(
    val x: Float,
    val y: Float,
)

data class ScreenBounds(
    val width: Int,
    val height: Int,
) {
    init {
        require(width > 0 && height > 0) {
            "ScreenBounds must be positive, got ${width}x${height}"
        }
    }
}

data class TapPlan(
    val target: Point2D,
    val holdMs: Long,
)

data class BezierDragPlan(
    val stage1Start: Point2D,
    val stage1End: Point2D,
    val pickupHoldMs: Long,
    val stage2Start: Point2D,
    val control1: Point2D,
    val control2: Point2D,
    val stage2End: Point2D,
    val dragDurationMs: Long,
    val stage3Start: Point2D,
    val stage3End: Point2D,
    val hoverHoldMs: Long,
    val curvature: Float,
)

data class GestureExecutionResult(
    val status: ActionExecutionStatus,
    val elapsedMs: Long,
    val errorCode: String? = null,
)

/**
 * Pure JVM math for normalized-to-pixel coordinate mapping, [0.005, 0.995] clamping,
 * Gaussian TAP micro-perturbation, and 3-stage cubic Bezier drag planning (SPEC Section 3.3).
 */
object BezierGestureMath {
    const val MIN_NORM = 0.005f
    const val MAX_NORM = 0.995f
    const val MAX_TAP_SIGMA_PX = 3.0f
    const val DEFAULT_TAP_SIGMA_PX = 1.5f
    const val TAP_HOLD_MIN_MS = 40L
    const val TAP_HOLD_MAX_MS = 90L

    const val PICKUP_HOLD_MIN_MS = 55L
    const val PICKUP_HOLD_MAX_MS = 85L
    const val DRAG_DURATION_MIN_MS = 420L
    const val DRAG_DURATION_MAX_MS = 560L
    const val HOVER_HOLD_MIN_MS = 90L
    const val HOVER_HOLD_MAX_MS = 140L
    const val DEFAULT_CURVATURE = 0.12f
    const val MICRO_SHIFT_PX = 0.5f

    fun clampNormalized(value: Float): Float {
        require(value.isFinite()) { "Normalized coordinate must be finite, got $value" }
        return value.coerceIn(MIN_NORM, MAX_NORM)
    }

    fun mapNormalizedToPixels(
        nx: Float,
        ny: Float,
        bounds: ScreenBounds,
    ): Point2D {
        val clampedX = clampNormalized(nx)
        val clampedY = clampNormalized(ny)
        return Point2D(
            x = clampedX * bounds.width.toFloat(),
            y = clampedY * bounds.height.toFloat(),
        )
    }

    fun buildTapPlan(
        action: AgentAction.Tap,
        bounds: ScreenBounds,
        random: Random = Random(),
    ): TapPlan {
        val base = mapNormalizedToPixels(action.pos[0], action.pos[1], bounds)
        val sigma = (action.jitterPx ?: DEFAULT_TAP_SIGMA_PX).coerceIn(0.0f, MAX_TAP_SIGMA_PX)
        val minX = MIN_NORM * bounds.width.toFloat()
        val maxX = MAX_NORM * bounds.width.toFloat()
        val minY = MIN_NORM * bounds.height.toFloat()
        val maxY = MAX_NORM * bounds.height.toFloat()

        val jitteredX = if (sigma > 0.0f) {
            (base.x + (random.nextGaussian() * sigma).toFloat()).coerceIn(minX, maxX)
        } else {
            base.x
        }
        val jitteredY = if (sigma > 0.0f) {
            (base.y + (random.nextGaussian() * sigma).toFloat()).coerceIn(minY, maxY)
        } else {
            base.y
        }

        val holdMs = action.holdMs?.toLong()?.coerceAtLeast(1L)
            ?: randomLongInclusive(random, TAP_HOLD_MIN_MS, TAP_HOLD_MAX_MS)

        return TapPlan(
            target = Point2D(jitteredX, jitteredY),
            holdMs = holdMs,
        )
    }

    fun buildBezierDragPlan(
        action: AgentAction.BezierDrag,
        bounds: ScreenBounds,
        random: Random = Random(),
    ): BezierDragPlan {
        val startPx = mapNormalizedToPixels(action.start[0], action.start[1], bounds)
        val endPx = mapNormalizedToPixels(action.end[0], action.end[1], bounds)
        val maxX = bounds.width.toFloat()
        val maxY = bounds.height.toFloat()

        // Stage 1: moveTo(x0, y0) -> lineTo(x0 + 0.5f, y0) to prevent zero-length Path drops on some ROMs.
        val stage1EndX = if (startPx.x + MICRO_SHIFT_PX <= maxX) {
            startPx.x + MICRO_SHIFT_PX
        } else {
            (startPx.x - MICRO_SHIFT_PX).coerceAtLeast(0.0f)
        }
        val stage1End = Point2D(stage1EndX, startPx.y)

        // Stage 2: strictly continues from Stage 1 end to endPx with control points offset along chord normal.
        val dx = endPx.x - stage1End.x
        val dy = endPx.y - stage1End.y
        val curvature = (action.curvature ?: DEFAULT_CURVATURE).coerceIn(-1.0f, 1.0f)
        // Perpendicular normal (-dy / L, dx / L) * (L * curvature) == (-dy * curvature, dx * curvature).
        val normalOffsetX = -dy * curvature
        val normalOffsetY = dx * curvature

        val control1 = Point2D(
            x = (stage1End.x + dx * (1.0f / 3.0f) + normalOffsetX).coerceIn(0.0f, maxX),
            y = (stage1End.y + dy * (1.0f / 3.0f) + normalOffsetY).coerceIn(0.0f, maxY),
        )
        val control2 = Point2D(
            x = (stage1End.x + dx * (2.0f / 3.0f) + normalOffsetX).coerceIn(0.0f, maxX),
            y = (stage1End.y + dy * (2.0f / 3.0f) + normalOffsetY).coerceIn(0.0f, maxY),
        )

        // Stage 3: hover release at end point: moveTo(x3, y3) -> lineTo(x3 - 0.5f, y3).
        val stage3EndX = if (endPx.x - MICRO_SHIFT_PX >= 0.0f) {
            endPx.x - MICRO_SHIFT_PX
        } else {
            (endPx.x + MICRO_SHIFT_PX).coerceAtMost(maxX)
        }
        val stage3End = Point2D(stage3EndX, endPx.y)

        val pickupHoldMs = action.pickupHoldMs?.toLong()?.coerceAtLeast(1L)
            ?: randomLongInclusive(random, PICKUP_HOLD_MIN_MS, PICKUP_HOLD_MAX_MS)
        val dragDurationMs = action.durationMs?.toLong()?.coerceAtLeast(1L)
            ?: randomLongInclusive(random, DRAG_DURATION_MIN_MS, DRAG_DURATION_MAX_MS)
        val hoverHoldMs = action.hoverHoldMs?.toLong()?.coerceAtLeast(1L)
            ?: randomLongInclusive(random, HOVER_HOLD_MIN_MS, HOVER_HOLD_MAX_MS)

        return BezierDragPlan(
            stage1Start = startPx,
            stage1End = stage1End,
            pickupHoldMs = pickupHoldMs,
            stage2Start = stage1End,
            control1 = control1,
            control2 = control2,
            stage2End = endPx,
            dragDurationMs = dragDurationMs,
            stage3Start = endPx,
            stage3End = stage3End,
            hoverHoldMs = hoverHoldMs,
            curvature = curvature,
        )
    }

    /**
     * Evaluates a cubic Bezier curve at parameter t in [0, 1] for pure JVM math verification.
     */
    fun evaluateCubicBezier(
        p0: Point2D,
        c1: Point2D,
        c2: Point2D,
        p3: Point2D,
        t: Float,
    ): Point2D {
        require(t in 0.0f..1.0f) { "Bezier parameter t must be in [0, 1], got $t" }
        val u = 1.0f - t
        val u2 = u * u
        val u3 = u2 * u
        val t2 = t * t
        val t3 = t2 * t
        val x = u3 * p0.x + 3.0f * u2 * t * c1.x + 3.0f * u * t2 * c2.x + t3 * p3.x
        val y = u3 * p0.y + 3.0f * u2 * t * c1.y + 3.0f * u * t2 * c2.y + t3 * p3.y
        return Point2D(x, y)
    }

    private fun randomLongInclusive(random: Random, min: Long, max: Long): Long {
        require(max >= min) { "Invalid range [$min, $max]" }
        val span = (max - min + 1L).toInt()
        return min + random.nextInt(span).toLong()
    }
}

/**
 * Dispatches TAP and 3-stage continueStroke BEZIER_DRAG gestures through [AccessibilityService].
 */
class BezierGestureExecutor(
    private val service: AccessibilityService,
    private val random: Random = Random(),
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    suspend fun executeTap(
        action: AgentAction.Tap,
        bounds: ScreenBounds,
    ): GestureExecutionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val plan = BezierGestureMath.buildTapPlan(action, bounds, random)
        val path = Path().apply {
            moveTo(plan.target.x, plan.target.y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, plan.holdMs, false)
        return dispatchChainedStrokes(listOf(stroke), startedAt)
    }

    suspend fun executeBezierDrag(
        action: AgentAction.BezierDrag,
        bounds: ScreenBounds,
    ): GestureExecutionResult {
        val startedAt = SystemClock.elapsedRealtime()
        val plan = BezierGestureMath.buildBezierDragPlan(action, bounds, random)

        // Stage 1: Pickup hold with 0.5px micro-shift, willContinue = true.
        val stage1Path = Path().apply {
            moveTo(plan.stage1Start.x, plan.stage1Start.y)
            lineTo(plan.stage1End.x, plan.stage1End.y)
        }
        val stroke1 = GestureDescription.StrokeDescription(
            stage1Path,
            0L,
            plan.pickupHoldMs,
            true,
        )

        // Stage 2: Cubic Bezier move strictly connected from Stage 1 end, willContinue = true.
        val stage2Path = Path().apply {
            moveTo(plan.stage2Start.x, plan.stage2Start.y)
            cubicTo(
                plan.control1.x,
                plan.control1.y,
                plan.control2.x,
                plan.control2.y,
                plan.stage2End.x,
                plan.stage2End.y,
            )
        }
        val stroke2 = stroke1.continueStroke(
            stage2Path,
            0L,
            plan.dragDurationMs,
            true,
        )

        // Stage 3: Hover hold at drop point with -0.5px micro-shift, willContinue = false.
        val stage3Path = Path().apply {
            moveTo(plan.stage3Start.x, plan.stage3Start.y)
            lineTo(plan.stage3End.x, plan.stage3End.y)
        }
        val stroke3 = stroke2.continueStroke(
            stage3Path,
            0L,
            plan.hoverHoldMs,
            false,
        )

        return dispatchChainedStrokes(listOf(stroke1, stroke2, stroke3), startedAt)
    }

    private suspend fun dispatchChainedStrokes(
        strokes: List<GestureDescription.StrokeDescription>,
        startedAtMs: Long,
    ): GestureExecutionResult = suspendCancellableCoroutine { cont ->
        fun dispatchAt(index: Int) {
            if (!cont.isActive) return
            val gesture = GestureDescription.Builder()
                .addStroke(strokes[index])
                .build()
            val accepted = try {
                service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (!cont.isActive) return
                            if (index + 1 < strokes.size) {
                                dispatchAt(index + 1)
                            } else {
                                cont.resume(
                                    GestureExecutionResult(
                                        status = ActionExecutionStatus.OK,
                                        elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs)
                                            .coerceAtLeast(0L),
                                    ),
                                )
                            }
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (!cont.isActive) return
                            cont.resume(
                                GestureExecutionResult(
                                    status = ActionExecutionStatus.CANCELLED,
                                    elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs)
                                        .coerceAtLeast(0L),
                                    errorCode = "GESTURE_STAGE_${index + 1}_CANCELLED",
                                ),
                            )
                        }
                    },
                    mainHandler,
                )
            } catch (t: Throwable) {
                if (cont.isActive) {
                    cont.resume(
                        GestureExecutionResult(
                            status = ActionExecutionStatus.EXECUTION_ERROR,
                            elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs)
                                .coerceAtLeast(0L),
                            errorCode = "DISPATCH_EXCEPTION_${t.javaClass.simpleName}",
                        ),
                    )
                }
                return
            }

            if (!accepted && cont.isActive) {
                cont.resume(
                    GestureExecutionResult(
                        status = ActionExecutionStatus.CANCELLED,
                        elapsedMs = (SystemClock.elapsedRealtime() - startedAtMs)
                            .coerceAtLeast(0L),
                        errorCode = "DISPATCH_STAGE_${index + 1}_REJECTED",
                    ),
                )
            }
        }

        mainHandler.post {
            dispatchAt(0)
        }
    }
}
