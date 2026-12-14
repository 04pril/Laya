package com.music.laya.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.data.LosslessMissReason
import com.music.laya.data.LosslessOutcomes
import com.music.laya.data.NerdStats
import com.music.laya.data.model.Song
import com.music.laya.sharedui.resources.*
import dev.chrisbanes.haze.HazeState
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * What the source name in the quality badge row opens: which source is
 * playing [song], whether it is lossless, and if not, why — the lookup's
 * headline reason and each lossless service's own answer — with the track log
 * a tap away for a report.
 */
@Composable
internal fun AudioSourceSheet(hazeState: HazeState, song: Song, onDismiss: () -> Unit) {
    val nerdStats by NerdStats.current.collectAsStateWithLifecycle()
    val showReasons by PlayerSettings.showLosslessReason.collectAsStateWithLifecycle()
    val outcomes by LosslessOutcomes.all.collectAsStateWithLifecycle()
    val outcome = outcomes[song.videoId]
    val active = nerdStats.forPlayingSong(song)
    val lossless = active?.mimeType?.takeIf { it.isNotBlank() }?.let(NerdStats::isLosslessMime)
    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(Res.string.playback_info),
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            InfoRow(
                name = stringResource(Res.string.audio_source),
                value = active?.sourceName ?: stringResource(Res.string.audio_source_unknown),
            )
            InfoRow(
                name = stringResource(Res.string.audio_source_lossless),
                value = stringResource(when (lossless) {
                    true -> Res.string.audio_source_lossless_yes
                    false -> Res.string.audio_source_lossless_no
                    null -> Res.string.audio_source_unknown
                }),
            )
            if (showReasons && outcome == null) {
                Note(stringResource(Res.string.audio_source_no_outcome))
            } else if (showReasons && outcome != null) {
                if (lossless != true) {
                    val reason = if (outcome.swapWindowMissed) Res.string.lossless_reason_swap_window_missed
                        else outcome.headline?.label
                    reason?.let {
                        InfoRow(name = stringResource(Res.string.audio_source_reason), value = stringResource(it))
                    }
                }
                if (outcome.providers.isNotEmpty()) {
                    Note(stringResource(Res.string.audio_source_providers))
                    outcome.providers.forEach { provider ->
                        InfoRow(
                            name = provider.provider,
                            value = stringResource(provider.reason?.label ?: Res.string.lossless_provider_delivered),
                        )
                    }
                }
            }
            Spacer(Modifier.size(4.dp))
            CopyLogRow {
                PlayerPlatform.host.copyTrackLog(song)
                onDismiss()
            }
        }
    }
}

/** A [LosslessMissReason] in the player's words. */
internal val LosslessMissReason.label: StringResource
    get() = when (this) {
        LosslessMissReason.RATE_LIMITED -> Res.string.lossless_reason_rate_limited
        LosslessMissReason.VERIFY_REQUIRED -> Res.string.lossless_reason_verify_required
        LosslessMissReason.NOT_FOUND -> Res.string.lossless_reason_not_found
        LosslessMissReason.TOO_LONG -> Res.string.lossless_reason_too_long
        LosslessMissReason.TIMEOUT -> Res.string.lossless_reason_timeout
        LosslessMissReason.SWAP_FAILED -> Res.string.lossless_reason_swap_failed
        LosslessMissReason.PROVIDER_DOWN -> Res.string.lossless_reason_provider_down
        LosslessMissReason.LOOKUP_FAILED -> Res.string.lossless_reason_lookup_failed
        LosslessMissReason.DISABLED -> Res.string.lossless_reason_disabled
    }

/** A name and its value, drawn as the drawer's other rows are. */
@Composable
private fun InfoRow(name: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = 0.05f))
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White.copy(alpha = 0.85f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.6f),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
    )
}

@Composable
private fun CopyLogRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = 0.10f))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.ContentCopy,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(Res.string.copy_track_log),
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
        )
    }
}
