package com.music.laya.ui.player

internal enum class QualitySwapDecision { ALLOW, NOT_SAME_RECORDING, TOO_CLOSE_TO_END }

/**
 * Decides whether a better source stream can replace the current track copy.
 * Before audio has sounded and before the engine reports a duration, reliable
 * track metadata can confirm the recording so lossless starts directly from 0s;
 * once playing, the engine's duration and minimum remaining time gate apply.
 */
internal fun evaluateQualitySwap(
    candidateDurationSec: Int?,
    playingDurationMs: Long,
    positionMs: Long,
    minRemainingMs: Long,
    hasSounded: Boolean,
    reliableMetadataDurationSec: Int?,
    sameRecording: (candidateSec: Int?, referenceSec: Int?) -> Boolean,
): QualitySwapDecision {
    val referenceSec = when {
        playingDurationMs > 0 -> (playingDurationMs / 1000).toInt()
        !hasSounded -> reliableMetadataDurationSec?.takeIf { it > 0 }
        else -> null
    }
    if (!sameRecording(candidateDurationSec, referenceSec)) {
        return QualitySwapDecision.NOT_SAME_RECORDING
    }
    if (hasSounded) {
        if (playingDurationMs - positionMs < minRemainingMs) {
            return QualitySwapDecision.TOO_CLOSE_TO_END
        }
    } else if (positionMs > 0) {
        val effectiveDurationMs = if (playingDurationMs > 0) playingDurationMs else (referenceSec ?: 0) * 1000L
        if (effectiveDurationMs - positionMs < minRemainingMs) {
            return QualitySwapDecision.TOO_CLOSE_TO_END
        }
    }
    return QualitySwapDecision.ALLOW
}
