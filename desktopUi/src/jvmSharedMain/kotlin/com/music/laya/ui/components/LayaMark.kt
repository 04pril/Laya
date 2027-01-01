package com.music.laya.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.data.settings.AppSettings
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

// ic_logo's two pieces, in its own viewport (219.55 x 281.52, drawn offset by ORIGIN).
private val BigPiece = PathParser().parsePathString(
    "M 155.07 285.59 L 308.62 159.01 A 33 33 0 0 1 350.60 209.93 L 315.88 238.56 A 19.3 19.3 0 0 0 324.31 272.36 " +
        "A 33.5 33.5 0 0 1 338.95 331.00 L 278.76 380.61 A 33.5 33.5 0 0 1 236.14 328.91 L 284.75 288.84 " +
        "A 9.5 9.5 0 0 0 272.67 274.18 L 197.05 336.51 A 33 33 0 0 1 155.07 285.59 Z",
).toPath()
private val SmallPiece = PathParser().parsePathString(
    "M 155.92 173.43 L 227.68 114.27 A 33 33 0 0 1 269.66 165.20 L 197.90 224.35 A 33 33 0 0 1 155.92 173.43 Z",
).toPath()
private const val VIEW_W = 219.55f
private const val VIEW_H = 281.52f
private val ORIGIN = Offset(143.06f, 106.74f)

/** How far (viewport units) a piece rises at the top of its bob, and when pulled all the way. */
private const val LIFT = 26f
private const val BOB_SECONDS = 0.9f
private const val RAMP_SECONDS = 0.3f
private val BobRate = 2f * PI.toFloat() / BOB_SECONDS
private val BigPhase = PI.toFloat()
private const val SHINE_SECONDS = 1.4f
private const val CLOSING_SHINE_MS = 480
private const val SHINE_HALF_WIDTH = 72f
private const val SHINE_GAP = 8f
private val ShineDirection = Offset(0.6f, -0.8f)
private val ShineOrigin = ORIGIN + Offset(0f, VIEW_H)
private val ShineTravel = VIEW_W * ShineDirection.x - (VIEW_H + LIFT) * ShineDirection.y +
    2f * (SHINE_HALF_WIDTH + SHINE_GAP)
private val SettleSpring = spring<Float>(dampingRatio = 0.70f, stiffness = 260f)

/**
 * Laya's logo, doubling as Home's pull-to-refresh indicator: the small piece lifts and a light
 * sweeps across as the feed is pulled, the two pieces rise and fall in turn while the refresh
 * runs, and they spring back to rest with one last gleam. Still under Reduce animation.
 */
@Composable
fun LayaMark(
    refreshing: Boolean,
    pullFraction: () -> Float,
    height: Dp,
    color: Color,
    shineColor: Color,
    modifier: Modifier = Modifier,
    /** Draws the logo in the app icon's gradient (bottom-left to top-right) instead of [color]. */
    gradient: List<Color>? = null,
) {
    val reduced by AppSettings.reduceAnimation.collectAsStateWithLifecycle()
    val clock = remember { mutableFloatStateOf(0f) }
    var bouncing by remember { mutableStateOf(false) }
    var settling by remember { mutableStateOf(false) }
    val smallRise = remember { Animatable(0f) }
    val bigRise = remember { Animatable(0f) }
    val gleam = remember { Animatable(-1f) }

    LaunchedEffect(refreshing, reduced) {
        when {
            reduced -> {
                bouncing = false
                settling = false
                gleam.snapTo(-1f)
            }
            refreshing -> {
                gleam.snapTo(-1f)
                clock.floatValue = 0f
                bouncing = true
                settling = false
                val start = withFrameNanos { it }
                while (true) clock.floatValue = (withFrameNanos { it } - start) / 1_000_000_000f
            }
            bouncing -> {
                val seconds = clock.floatValue
                val sweep = shinePhase(seconds)
                val start = if (sweep >= 1f - SHINE_GAP / (2f * ShineTravel)) 0f else sweep
                smallRise.snapTo(bob(seconds, 0f))
                bigRise.snapTo(bob(seconds, BigPhase))
                gleam.snapTo(start)
                settling = true
                bouncing = false
                launch {
                    val remaining = 1f - start
                    val duration = (remaining * CLOSING_SHINE_MS).roundToInt()
                    val entrySlope = duration / (remaining * SHINE_SECONDS * 1_000f)
                    val easing = CubicBezierEasing(1f / 3f, entrySlope / 3f, 2f / 3f, 1f)
                    gleam.animateTo(1f, tween(duration, easing = easing))
                    gleam.snapTo(-1f)
                }
                coroutineScope {
                    launch { smallRise.animateTo(0f, SettleSpring, initialVelocity = bobVelocity(seconds, 0f)) }
                    launch { bigRise.animateTo(0f, SettleSpring, initialVelocity = bobVelocity(seconds, BigPhase)) }
                }
                settling = false
            }
        }
    }

    Canvas(modifier.height(height).aspectRatio(VIEW_W / VIEW_H)) {
        val pull = if (reduced || bouncing || settling) 0f else pullFraction().coerceIn(0f, 1f)
        // Rise of each piece, in viewport units (up is positive).
        val (small, big) = when {
            reduced -> 0f to 0f
            bouncing -> bob(clock.floatValue, 0f) to bob(clock.floatValue, BigPhase)
            settling -> smallRise.value to bigRise.value
            else -> LIFT * (pull * 1.6f).coerceIn(0f, 1f) to LIFT * 0.4f * (pull * 1.6f - 0.6f).coerceIn(0f, 1f)
        }
        val sweep = when {
            reduced -> -1f
            bouncing -> shinePhase(clock.floatValue)
            gleam.value >= 0f -> gleam.value
            pull > 0f -> pull
            else -> -1f
        }
        val dim = if (reduced && refreshing) 0.6f else 1f
        val fill: Brush = if (gradient != null) {
            Brush.linearGradient(
                gradient.map { it.copy(alpha = it.alpha * dim) },
                start = Offset(ORIGIN.x, ORIGIN.y + VIEW_H),
                end = Offset(ORIGIN.x + VIEW_W, ORIGIN.y),
            )
        } else {
            SolidColor(color.copy(alpha = color.alpha * dim))
        }
        withTransform({
            scale(size.width / VIEW_W, size.height / VIEW_H, Offset.Zero)
            translate(-ORIGIN.x, -ORIGIN.y)
        }) {
            for ((path, rise) in listOf(SmallPiece to small, BigPiece to big)) {
                translate(top = -rise) {
                    drawPath(path, fill)
                    if (sweep in 0f..1f) {
                        // Keep the shine in logo coordinates while each piece moves through it.
                        val center = ShineOrigin + ShineDirection * (sweep * ShineTravel - SHINE_HALF_WIDTH - SHINE_GAP) +
                            Offset(0f, rise)
                        val halfBand = ShineDirection * SHINE_HALF_WIDTH
                        drawPath(path, Brush.linearGradient(
                            0f to Color.Transparent,
                            0.5f to shineColor,
                            1f to Color.Transparent,
                            start = center - halfBand,
                            end = center + halfBand,
                        ))
                    }
                }
            }
        }
    }
}

/** A piece's rise mid-refresh: the two alternate, easing in over the first moment. */
private fun bob(seconds: Float, phase: Float): Float =
    LIFT * bobWave(seconds * BobRate + phase) * bobRamp((seconds / RAMP_SECONDS).coerceIn(0f, 1f))

private fun bobVelocity(seconds: Float, phase: Float): Float {
    val angle = seconds * BobRate + phase
    val u = (seconds / RAMP_SECONDS).coerceIn(0f, 1f)
    val rampVelocity = 6f * u * (1f - u) / RAMP_SECONDS
    return LIFT * (0.5f * BobRate * cos(angle) * bobRamp(u) + bobWave(angle) * rampVelocity)
}

private fun bobWave(angle: Float): Float = 0.5f + 0.5f * sin(angle)

private fun bobRamp(u: Float): Float = u * u * (3f - 2f * u)

private fun shinePhase(seconds: Float): Float = (seconds / SHINE_SECONDS) % 1f
