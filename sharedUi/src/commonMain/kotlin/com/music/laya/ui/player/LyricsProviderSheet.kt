package com.music.laya.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.sharedui.resources.*
import com.music.laya.data.lyrics.Alsong
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.data.lyrics.SavedLyricsStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.music.laya.ui.LyricsProviderState
import com.music.laya.ui.haptics.Haptic
import com.music.laya.ui.haptics.rememberHaptics
import dev.chrisbanes.haze.HazeState

/**
 * Manual provider chooser for the lyrics half-player.
 *
 * It deliberately uses [PlayerDrawer], [ROW_SHAPE], and the same row geometry
 * as [AudioOutputSheet], so it behaves like another player destination rather
 * than a settings dialog. A row that the automatic lookup already completed is
 * entirely local: hits switch immediately and misses cannot be requested twice.
 */
@Composable
internal fun LyricsProviderSheet(
    hazeState: HazeState,
    currentSource: LyricsSource?,
    states: Map<LyricsSource, LyricsProviderState>,
    onSelect: (LyricsSource) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /** Pre-filled into the manual search, normally the track's own credits. */
    searchTitle: String = "",
    searchArtist: String = "",
    /**
     * Re-runs the lookup under a typed title and artist — for a cover, a
     * mislabelled upload, or a catalogue (ALSong in particular) that spells the
     * artist differently. Null hides the form.
     */
    onSearch: ((title: String, artist: String) -> Unit)? = null,
    /**
     * Shows ALSong's matches for the typed search as a list and applies the one tapped —
     * for when the automatic choice is the wrong edit. Null hides the list.
     */
    onPickAlsong: ((Alsong.Candidate) -> Unit)? = null,
    /** The ALSong lyric currently shown, ticked in the list. */
    pickedAlsongId: String? = null,
    /**
     * The track the search is for (its video id). What was typed for it is kept and put back
     * the next time the sheet opens, rather than the credits it started from.
     */
    searchKey: String? = null,
    /** What the downloaded track has saved, marked on its row. */
    savedLyricsStatus: SavedLyricsStatus = SavedLyricsStatus(),
    /** The lyrics on screen are the very snapshot saved with the download. */
    displayedMatchesSaved: Boolean = false,
    /** Saves the lyrics now shown into the download; null hides the action. */
    onSaveCurrentLyrics: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val typed = remember(searchKey) { searchKey?.let(LyricsSearchMemory::typed) }
    val startTitle = typed?.first ?: searchTitle
    val startArtist = typed?.second ?: searchArtist
    // null = not searched yet; the list survives until the sheet closes or the track changes.
    var alsongResults by remember(searchKey) { mutableStateOf<List<Alsong.Candidate>?>(null) }
    var alsongSearching by remember(searchKey) { mutableStateOf(false) }
    var alsongJob by remember(searchKey) { mutableStateOf<Job?>(null) }
    val activeSearchKey by rememberUpdatedState(searchKey)
    DisposableEffect(searchKey) {
        onDispose { alsongJob?.cancel() }
    }
    fun searchAlsong(title: String, artist: String) {
        alsongJob?.cancel()
        val key = searchKey
        alsongSearching = true
        alsongJob = scope.launch {
            val found = Alsong.candidates(title, artist)
            if (!isActive || key != activeSearchKey) return@launch
            alsongResults = found
            alsongSearching = false
        }
    }
    // The track's own credits are listed as soon as the sheet opens; a typed search replaces them.
    LaunchedEffect(searchKey, startTitle, startArtist) {
        if (onPickAlsong != null && startTitle.isNotBlank()) searchAlsong(startTitle, startArtist)
    }
    val savedOrder by PlayerSettings.lyricsSourceOrder.collectAsStateWithLifecycle()
    val sources = remember(savedOrder) { LyricsSource.ordered(savedOrder) }
    var requestedSource by remember(searchKey) { mutableStateOf<LyricsSource?>(null) }
    LaunchedEffect(currentSource, requestedSource) {
        if (requestedSource != null && currentSource == requestedSource) onDismiss()
    }

    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(Res.string.choose_lyrics_provider),
        onDismiss = onDismiss,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (savedLyricsStatus.hasSavedLyrics && savedLyricsStatus.savedSource == null) {
                SavedEmbeddedLyricsRow(current = currentSource == null)
            }
            sources.forEach { source ->
                LyricsProviderRow(
                    source = source,
                    state = states[source] ?: LyricsProviderState.NOT_FETCHED,
                    current = source == currentSource,
                    isSavedRow = savedLyricsStatus.hasSavedLyrics && savedLyricsStatus.savedSource == source,
                    displayedMatchesSaved = displayedMatchesSaved,
                    onSave = onSaveCurrentLyrics?.takeIf { savedLyricsStatus.isDownloaded },
                    onClick = {
                        val wasFound = states[source] == LyricsProviderState.FOUND
                        requestedSource = source
                        onSelect(source)
                        if (wasFound) onDismiss()
                    },
                )
            }
            if (onSearch != null || onPickAlsong != null) {
                LyricsSearchForm(
                    searchKey = searchKey,
                    initialTitle = startTitle,
                    initialArtist = startArtist,
                    onSearch = { title, artist ->
                        searchKey?.let { LyricsSearchMemory.keep(it, title, artist) }
                        onSearch?.invoke(title, artist)
                        if (onPickAlsong != null) searchAlsong(title, artist)
                    },
                )
            }
            if (onPickAlsong != null && (alsongSearching || alsongResults != null)) {
                AlsongResults(
                    results = alsongResults.orEmpty(),
                    searching = alsongSearching,
                    pickedId = pickedAlsongId,
                    savedId = savedLyricsStatus.savedAlsongId.takeIf {
                        savedLyricsStatus.hasSavedLyrics && savedLyricsStatus.savedSource == LyricsSource.ALSONG
                    },
                    onPick = onPickAlsong,
                )
            }
        }
    }
}

@Composable
private fun SavedEmbeddedLyricsRow(current: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = if (current) 0.10f else 0.05f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = if (current) 0.16f else 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.DownloadDone,
                contentDescription = null,
                tint = Color.White.copy(alpha = if (current) 1f else 0.75f),
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(Res.string.lyrics_saved_embedded_title),
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = Color.White.copy(alpha = if (current) 1f else 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(
                    if (current) Res.string.lyrics_provider_current_saved else Res.string.lyrics_saved_badge,
                ),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = if (current) 0.7f else 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (current) {
            Spacer(Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = Color(0xFF4ADE80),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun LyricsProviderRow(
    source: LyricsSource,
    state: LyricsProviderState,
    current: Boolean,
    isSavedRow: Boolean,
    displayedMatchesSaved: Boolean,
    onSave: (() -> Unit)?,
    onClick: () -> Unit,
) {
    val haptics = rememberHaptics()
    val currentMatchesSaved = current && displayedMatchesSaved
    // A running automatic request can still be selected: it is marked as the
    // requested source and applied when that same in-flight call completes.
    // The saved snapshot stays selectable even after a manual search missed.
    val enabled = !current && (state != LyricsProviderState.NOT_FOUND || isSavedRow)
    val status = when {
        currentMatchesSaved -> stringResource(Res.string.lyrics_provider_current_saved)
        current -> stringResource(Res.string.lyrics_provider_current)
        isSavedRow -> stringResource(Res.string.lyrics_provider_saved)
        state == LyricsProviderState.FOUND -> stringResource(Res.string.lyrics_provider_found)
        state == LyricsProviderState.NOT_FOUND -> stringResource(Res.string.lyrics_provider_not_found)
        state == LyricsProviderState.FETCHING -> stringResource(Res.string.lyrics_provider_fetching)
        else -> stringResource(Res.string.lyrics_provider_not_fetched)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = if (current) 0.10f else 0.05f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
            ) {
                haptics.play(Haptic.Select)
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = if (current) 0.16f else 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            when {
                state == LyricsProviderState.FETCHING -> CircularProgressIndicator(
                    color = Color.White.copy(alpha = 0.8f),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp),
                )
                current || state == LyricsProviderState.FOUND -> Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = if (current) 1f else 0.75f),
                    modifier = Modifier.size(21.dp),
                )
                state == LyricsProviderState.NOT_FOUND -> Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.4f),
                    modifier = Modifier.size(20.dp),
                )
                else -> Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = source.label,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = Color.White.copy(alpha = if (current) 1f else 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = status,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = if (current) 0.7f else 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (currentMatchesSaved || (!current && isSavedRow)) {
            Spacer(Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Rounded.DownloadDone,
                contentDescription = stringResource(Res.string.lyrics_saved_badge),
                tint = Color(0xFF4ADE80),
                modifier = Modifier.size(20.dp),
            )
        } else if (current && onSave != null) {
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable {
                        haptics.play(Haptic.Select)
                        onSave()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = stringResource(Res.string.lyrics_save_to_download),
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun LyricsSearchForm(
    searchKey: String?,
    initialTitle: String,
    initialArtist: String,
    onSearch: (title: String, artist: String) -> Unit,
) {
    var title by remember(searchKey, initialTitle) { mutableStateOf(initialTitle) }
    var artist by remember(searchKey, initialArtist) { mutableStateOf(initialArtist) }
    val submit = { if (title.isNotBlank()) onSearch(title.trim(), artist.trim()) }
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White.copy(alpha = 0.9f),
        focusedBorderColor = Color.White.copy(alpha = 0.6f),
        unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
        focusedLabelColor = Color.White.copy(alpha = 0.8f),
        unfocusedLabelColor = Color.White.copy(alpha = 0.5f),
        cursorColor = Color.White,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = 0.05f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(Res.string.lyrics_search_hint),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White.copy(alpha = 0.6f),
        )
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text(stringResource(Res.string.lyrics_search_title)) },
            singleLine = true,
            colors = colors,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = artist,
            onValueChange = { artist = it },
            label = { Text(stringResource(Res.string.lyrics_search_artist)) },
            singleLine = true,
            colors = colors,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = submit, enabled = title.isNotBlank()) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(Res.string.lyrics_search_action), color = Color.White)
            }
        }
    }
}

@Composable
private fun AlsongResults(
    results: List<Alsong.Candidate>,
    searching: Boolean,
    pickedId: String?,
    savedId: String?,
    onPick: (Alsong.Candidate) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.lyrics_alsong_results),
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = 0.7f),
            modifier = Modifier.weight(1f),
        )
        if (searching) {
            CircularProgressIndicator(
                color = Color.White.copy(alpha = 0.8f),
                strokeWidth = 2.dp,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    if (!searching && results.isEmpty()) {
        Text(
            text = stringResource(Res.string.lyrics_alsong_none),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.5f),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
    results.forEach { candidate ->
        AlsongResultRow(
            candidate,
            picked = candidate.id == pickedId,
            saved = savedId != null && candidate.id == savedId,
            onClick = { onPick(candidate) },
        )
    }
}

@Composable
private fun AlsongResultRow(candidate: Alsong.Candidate, picked: Boolean, saved: Boolean, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ROW_SHAPE)
            .background(Color.White.copy(alpha = if (picked) 0.16f else 0.05f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                haptics.play(Haptic.Select)
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "ID: ${candidate.id}",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.45f),
            )
            Text(
                text = candidate.title.ifBlank { "—" },
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOf(candidate.artist, candidate.album).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotEmpty()) {
                Text(
                    text = sub,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.6f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (saved) {
            Spacer(Modifier.width(10.dp))
            Icon(
                imageVector = Icons.Rounded.DownloadDone,
                contentDescription = stringResource(Res.string.lyrics_saved_badge),
                tint = Color(0xFF4ADE80),
                modifier = Modifier.size(20.dp),
            )
        }
        if (picked) {
            Spacer(Modifier.width(if (saved) 6.dp else 10.dp))
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = Color(0xFF4ADE80),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * The title and artist last typed into the lyrics search for each track, this launch.
 * Closing the sheet after picking a lyric used to throw the edit away, so reopening it
 * meant correcting the same name again.
 */
internal object LyricsSearchMemory {
    private const val TRACKS = 200
    private val typed = LinkedHashMap<String, Pair<String, String>>()

    // Only the sheet touches this, on the main thread.
    fun typed(key: String): Pair<String, String>? = typed[key]

    fun keep(key: String, title: String, artist: String) {
        typed.remove(key)
        typed[key] = title to artist
        while (typed.size > TRACKS) typed.remove(typed.keys.first())
    }
}
