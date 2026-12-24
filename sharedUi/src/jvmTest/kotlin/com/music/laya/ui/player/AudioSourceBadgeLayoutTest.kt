package com.music.laya.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.music.laya.data.LosslessMissReason
import com.music.laya.data.LosslessOutcomes
import com.music.laya.data.NerdStats
import com.music.laya.data.model.Song
import com.music.laya.data.settings.AudioQuality
import com.music.laya.data.settings.MixBlend
import com.music.laya.data.sources.StreamFormat
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.audio_source_lossless_no
import com.music.laya.sharedui.resources.audio_source_no_outcome
import com.music.laya.sharedui.resources.audio_source_unknown
import com.music.laya.sharedui.resources.copy_track_log
import com.music.laya.sharedui.resources.hi_res_lossless
import com.music.laya.sharedui.resources.lossless_provider_delivered
import com.music.laya.sharedui.resources.lossless_reason_not_found
import com.music.laya.sharedui.resources.lossless_reason_rate_limited
import com.music.laya.sharedui.resources.lossless_reason_swap_window_missed
import com.music.laya.sharedui.resources.player_time_show_remaining
import com.music.laya.sharedui.resources.player_time_show_total
import com.music.laya.ui.theme.LayaTheme
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #103: the audio source in the quality badge row, and the sheet it opens. */
@OptIn(ExperimentalComposeUiApi::class)
class AudioSourceBadgeLayoutTest {
    private val song = Song("preview", "Snowman", "Sia", null)
    private val showSource = MutableStateFlow(false)
    private val showReason = MutableStateFlow(false)
    private val showTotal = MutableStateFlow(false)
    private val copied = mutableListOf<Song>()

    @BeforeTest fun installHost() {
        val settings = Proxy.newProxyInstance(PlayerSettingsSource::class.java.classLoader, arrayOf(PlayerSettingsSource::class.java)) { _, method, args ->
            when (method.name) {
                "getShowAudioSource" -> showSource
                "getShowLosslessReason" -> showReason
                "getShowTotalDuration" -> showTotal
                "setShowTotalDuration" -> { showTotal.value = args[0] as Boolean; Unit }
                "getAudioQualityWifi", "getAudioQualityCellular" -> MutableStateFlow(AudioQuality.LOSSLESS)
                "getMeteredConnection" -> MutableStateFlow<Boolean?>(false)
                "getSmartMixBlend" -> MutableStateFlow<MixBlend?>(null)
                "getLyricsOffsetMs" -> MutableStateFlow(0)
                else -> MutableStateFlow(false)
            }
        } as PlayerSettingsSource
        val host = Proxy.newProxyInstance(PlayerHost::class.java.classLoader, arrayOf(PlayerHost::class.java)) { _, method, args ->
            when (method.name) {
                "getSettings" -> settings
                "getParty" -> MutableStateFlow(PartyUi())
                "getOutputFormat" -> MutableStateFlow(OutputFormatUi())
                "copyTrackLog" -> { copied += args[0] as Song; Unit }
                else -> null
            }
        } as PlayerHost
        PlayerPlatform.install(host)
        setPlayingSource("Qobuz")
    }

    private fun setPlayingSource(source: String, mediaId: String = song.videoId) {
        NerdStats.current.value = NerdStats.Snapshot(
            mimeType = "audio/flac",
            bitrateKbps = null,
            sampleRateHz = 96_000,
            channels = 2,
            bitDepth = 24,
            sourceName = source,
            mediaId = mediaId,
        )
    }

    @AfterTest fun reset() {
        NerdStats.forgetLastSession()
        LosslessOutcomes.clear(song.videoId)
    }

    private class Frame(
        val bounds: Map<String, Rect>,
        /** Every text on screen, unmerged, with where it was drawn. */
        val texts: List<Pair<String, Rect>>,
    ) {
        fun textBounds(text: String): Rect? = texts.firstOrNull { it.first == text }?.second
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    /** The portrait controls at an iPhone 15's width: scrubber with the badge, transport, volume. */
    private fun renderControls(
        width: Int = 1179,
        playhead: Float = 0.17f,
        fontScale: Float = 1f,
        durationMs: Long = 225_000,
        direction: LayoutDirection = LayoutDirection.Ltr,
        opened: () -> Unit = {},
        onScrub: (Float) -> Unit = {},
        touch: (Frame) -> List<Offset> = { emptyList() },
        whileOpen: (List<SemanticsNode>) -> Unit = {},
    ): Frame {
        val bounds = mutableMapOf<String, Rect>()
        val scene = ImageComposeScene(width, 1000, Density(3f, fontScale)) {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
            LayaTheme(darkTheme = true) {
                hiResLossless = stringResource(Res.string.hi_res_lossless)
                showTotalLabel = stringResource(Res.string.player_time_show_total)
                showRemainingLabel = stringResource(Res.string.player_time_show_remaining)
                Box(Modifier.fillMaxSize().background(Color(0xff1b232b)).padding(horizontal = 28.dp)) {
                    Box(
                        Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(bottom = 40.dp)
                            .onGloballyPositioned { bounds["controls"] = it.boundsInRoot() },
                    ) {
                        PortraitPlaybackControls(
                            gap = 20.dp,
                            scrubber = {
                                Box(Modifier.onGloballyPositioned { bounds["scrubber"] = it.boundsInRoot() }) {
                                    PlayerScrubber({ playhead }, durationMs, false, false, null, onScrub, {}) { elapsed, remaining ->
                                        PlaybackQualityLabel(
                                            song = song,
                                            isLoading = false,
                                            elapsed = elapsed,
                                            remaining = remaining,
                                            modifier = Modifier.align(Alignment.Center).padding(horizontal = 8.dp),
                                            onOpenSource = opened,
                                        )
                                    }
                                }
                            },
                            transport = {
                                Box(Modifier.onGloballyPositioned { bounds["transport"] = it.boundsInRoot() }) {
                                    TransportRow(
                                        isPlaying = true,
                                        isLoading = false,
                                        previousEnabled = true,
                                        nextEnabled = true,
                                        onPrevious = {},
                                        onPlayPause = {},
                                        onNext = {},
                                    )
                                }
                            },
                            volume = {
                                Box(Modifier.onGloballyPositioned { bounds["volume"] = it.boundsInRoot() }) {
                                    VolumeRow({ 0.6f }, {}, {})
                                }
                            },
                        )
                    }
                }
            }
            }
        }
        return capture(scene, bounds, whileOpen, touch)
    }

    /**
     * Settles [scene] and hands [whileOpen] its merged nodes before closing it.
     * Where [touch] traces a path on the settled frame, a finger goes down at
     * its first point, moves through the rest and lifts at the last, and the
     * frame after it is the one returned.
     */
    private fun capture(
        scene: ImageComposeScene,
        bounds: Map<String, Rect>,
        whileOpen: (List<SemanticsNode>) -> Unit,
        touch: (Frame) -> List<Offset> = { emptyList() },
    ): Frame {
        try {
            var time = 0L
            fun settle(): Frame {
                repeat(6) { time += 100_000_000L; scene.render(time).close() }
                val unmerged = scene.semanticsOwners.flatMap { nodes(it.unmergedRootSemanticsNode) }
                val texts = unmerged.flatMap { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to node.boundsInRoot }
                }
                return Frame(bounds.toMap(), texts)
            }
            var frame = settle()
            val path = touch(frame)
            if (path.isNotEmpty()) {
                scene.sendPointerEvent(PointerEventType.Press, path.first(), type = PointerType.Touch)
                path.drop(1).forEach { scene.sendPointerEvent(PointerEventType.Move, it, type = PointerType.Touch) }
                scene.sendPointerEvent(PointerEventType.Release, path.last(), type = PointerType.Touch)
                frame = settle()
            }
            whileOpen(scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) })
            return frame
        } finally {
            scene.close()
        }
    }

    private fun Frame.timestamps(): Pair<Rect, Rect> {
        val times = texts.filter { Regex("^-?\\d+:\\d\\d$").matches(it.first) }
        assertEquals(2, times.size, "Both timestamps under the scrubber: $times")
        val (elapsed, remaining) = times.sortedBy { it.second.left }
        return elapsed.second to remaining.second
    }

    /** The middle of the scrubber, as the two timestamps at its ends mark it. */
    private fun Frame.axis(): Float = timestamps().let { (first, last) -> (first.left + last.right) / 2 }

    /**
     * The badge's glyph and gap ahead of its words, read off a frame where the
     * badge is drawn alone and so centred whole on [axis].
     */
    private fun Frame.badgeLead(): Float {
        val words = assertNotNull(textBounds(hiResLossless))
        val axis = axis()
        return 2 * maxOf(words.right - axis, axis - words.left) - words.width
    }

    private fun sourceButton(merged: List<SemanticsNode>) = merged.firstOrNull { node ->
        node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { "Qobuz" in it || "Unified" in it }
    }

    /** The quality badge's own words, as the catalogue has them in this locale. */
    private var hiResLossless = ""
    private var showTotalLabel = ""
    private var showRemainingLabel = ""

    /** The right-hand time's merged node, a button labelled with what a tap will show. */
    private fun endTimeButton(merged: List<SemanticsNode>, label: String): SemanticsNode? = merged.firstOrNull { node ->
        node.config.getOrNull(SemanticsActions.OnClick)?.label == label &&
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { Regex("^-?\\d+:\\d\\d$").matches(it.text) }
    }

    @Test fun tappingTheRightTimeSwapsRemainingForTheTrackLengthAndBack() {
        val sourceName = "Unified Lossless Add-on With A Very Long Display Name"
        setPlayingSource(sourceName)
        val lead = renderControls().badgeLead()
        showSource.value = true
        fun Frame.end() = texts.filter { Regex("^-?\\d+:\\d\\d$").matches(it.first) }.maxBy { it.second.left }.first
        // ThinSlider's touch target: activeHeight + 22.dp, at the test's density of 3.
        fun Frame.sliderBottom() = bounds.getValue("scrubber").top + (12 + 22) * 3f
        val onEnd = { frame: Frame ->
            val end = frame.timestamps().second
            assertTrue(end.top < frame.sliderBottom() && frame.sliderBottom() < end.bottom, "The time runs up into the slider's touch target: $end")
            listOf(Offset(end.center.x, (frame.sliderBottom() + end.bottom) / 2))
        }

        val remaining = renderControls { merged ->
            assertNotNull(endTimeButton(merged, showTotalLabel), "The remaining time offers the total: ${merged.map { it.config }}")
        }
        assertTrue(remaining.end().startsWith("-"), "Untouched, the right time counts down: ${remaining.end()}")

        val pressOverTime = { frame: Frame ->
            val end = frame.timestamps().second
            listOf(Offset(end.center.x, (end.top + frame.sliderBottom()) / 2))
        }
        val dragFromTime = { frame: Frame ->
            val start = pressOverTime(frame).single()
            listOf(start, start - Offset(60f, 0f), start - Offset(240f, 0f))
        }
        for ((name, gesture) in listOf(
            "a press on the bar above the time" to { frame: Frame ->
                val end = frame.timestamps().second
                listOf(Offset(end.center.x, (frame.bounds.getValue("scrubber").top + end.top) / 2))
            },
            "a press where the time meets the slider" to pressOverTime,
            "a drag started where the time meets the slider" to dragFromTime,
        )) {
            val scrubs = mutableListOf<Float>()
            renderControls(onScrub = { scrubs += it }, touch = gesture)
            assertTrue(scrubs.isNotEmpty(), "$name seeks")
            assertFalse(showTotal.value, "$name leaves the time as it was")
            if (gesture === dragFromTime) assertTrue(scrubs.last() < scrubs.first(), "$name follows the finger: $scrubs")
        }

        val total = renderControls(touch = onEnd) { merged ->
            assertNotNull(endTimeButton(merged, showRemainingLabel), "The total offers the remaining time back")
        }
        assertTrue(showTotal.value, "The choice is stored")
        // 225 s.
        assertEquals("3:45", total.end())
        assertEquals("3:45", renderControls(playhead = 0.6f).end(), "A fresh player keeps showing the length")

        val back = renderControls(touch = onEnd)
        assertFalse(showTotal.value)
        assertEquals(remaining.end(), back.end())

        for ((name, frame) in listOf("total" to total, "back" to back)) {
            assertEquals(remaining.bounds, frame.bounds, "$name: the scrubber, transport and volume rows keep their size and place")
            assertEquals(remaining.timestamps().first, frame.timestamps().first, "$name: the elapsed time stays put")
            val (before, after) = remaining.timestamps().second to frame.timestamps().second
            assertEquals(before.right, after.right, 0.5f, "$name: the right time keeps its edge")
            assertEquals(before.top to before.bottom, after.top to after.bottom, "$name: and its line")
        }

        val badge = assertNotNull(total.textBounds(hiResLossless))
        val source = assertNotNull(total.textBounds(sourceName), "The source is drawn: ${total.texts}")
        val (elapsed, end) = total.timestamps()
        assertTrue(badge.left - lead > elapsed.right, "The badge clears the elapsed time: $badge")
        assertTrue(source.left >= badge.right && source.right < end.left, "The source stays short of the total: $source")
        assertEquals(total.axis(), (badge.left - lead + source.right) / 2, 1.5f, "Badge and source stay centred together")
    }

    @Test fun sourceNameLeavesTheControlsWhereTheyWere() {
        val off = renderControls()
        showSource.value = true
        NerdStats.recordSource(song.videoId, "YouTube")
        val on = renderControls { merged ->
            assertNull(sourceButton(merged), "With reasons off the name is plain text")
        }
        showReason.value = true
        setPlayingSource("Unified Lossless Add-on With A Very Long Display Name")
        var opened = 0
        val reason = renderControls(opened = { opened++ }) { merged ->
            val button = assertNotNull(sourceButton(merged), "With reasons on the name is a button")
            button.config[SemanticsActions.OnClick].action!!.invoke()
        }
        assertEquals(1, opened)

        assertNull(off.textBounds("Qobuz"), "Off draws no source")
        val alone = assertNotNull(off.textBounds(hiResLossless), "The quality badge is drawn: ${off.texts}")
        val lead = off.badgeLead()
        for ((name, frame) in listOf("source" to on, "reason" to reason)) {
            assertEquals(off.bounds, frame.bounds, "$name: the scrubber, transport and volume rows keep their size and place")
            assertEquals(off.timestamps(), frame.timestamps(), "$name: the timestamps stay put")
        }

        for ((frame, text) in listOf(on to "Qobuz", reason to "Unified Lossless Add-on With A Very Long Display Name")) {
            val badge = assertNotNull(frame.textBounds(hiResLossless))
            val source = assertNotNull(frame.textBounds(text), "The source is drawn: ${frame.texts}")
            val (elapsed, remaining) = frame.timestamps()
            assertEquals(alone.top, badge.top, "$text: the badge stays on its line")
            assertTrue(source.left >= badge.right && source.right < remaining.left, "$text sits right of the badge, short of the time: $source")
            assertTrue(badge.left - lead > elapsed.right, "$text: the badge clears the elapsed time: $badge")
            assertEquals(frame.axis(), (badge.left - lead + source.right) / 2, 1.5f, "$text and the badge are centred together")
            assertEquals(remaining.center.y, source.center.y, 1.5f, "$text sits on the timestamps' line")
        }
    }

    @Test fun aShortenedSourceHoldsStillAsTheTimeTicks() {
        val sourceName = "Unified Lossless Add-on With A Very Long Display Name"
        showSource.value = true
        setPlayingSource(sourceName)
        // 225 s: "0:34 / -3:11", then "0:45 / -3:00" — the same digit count, different figures.
        val frames = listOf(34f, 45f).map { renderControls(playhead = it / 225f) }
        val (first, second) = frames
        assertTrue(first.timestamps().second.width != second.timestamps().second.width, "The figures differ in width: ${frames.map { it.timestamps() }}")
        assertEquals(first.textBounds(hiResLossless), second.textBounds(hiResLossless), "The badge holds still")
        assertEquals(first.textBounds(sourceName), second.textBounds(sourceName), "The shortened name holds still")
    }

    @Test fun theBadgeDoesNotIdentifyAStreamUntilTheCurrentTrackIsMeasured() {
        showSource.value = true
        NerdStats.recordSource(song.videoId, "YouTube")
        setPlayingSource("Tidal", mediaId = "previous-track")
        val frame = renderControls()
        assertNull(frame.textBounds("YouTube"), "A previous lookup cannot identify the stream that is playing")
        assertNull(frame.textBounds("Tidal"), "A snapshot from a previous track cannot identify the current stream")
    }

    @Test fun aLongRemainingTimeDoesNotOverlapTheSourceInARightToLeftPlayer() {
        val longRecording = 130 * 60_000L
        val sourceName = "Unified Lossless Add-on With A Very Long Display Name"
        setPlayingSource(sourceName)
        fun render(width: Int, sourceEnabled: Boolean): Frame {
            showSource.value = sourceEnabled
            showReason.value = sourceEnabled
            return renderControls(width = width, fontScale = 1.35f, durationMs = longRecording, direction = LayoutDirection.Rtl)
        }
        val off = render(1290, false)
        val on = render(1290, true)
        val badge = assertNotNull(on.textBounds(hiResLossless))
        val remaining = on.texts.single { it.first.matches(Regex("^-\\d{3}:\\d\\d$")) }.second
        val source = assertNotNull(on.textBounds(sourceName))
        assertEquals(off.bounds, on.bounds)
        // The scrubber runs left to right in every language, and the badge row on its line with it.
        assertTrue(source.left >= badge.right && source.right < remaining.left, "$badge | $source | $remaining")
        assertEquals(on.axis(), (badge.left - off.badgeLead() + source.right) / 2, 1.5f, "Still centred together")

        val narrowOff = render(1080, false)
        val narrowOn = render(1080, true)
        assertEquals(narrowOff.bounds, narrowOn.bounds)
        assertEquals(narrowOff.textBounds(hiResLossless), narrowOn.textBounds(hiResLossless))
        assertNull(narrowOn.textBounds(sourceName)?.takeIf { it.width > 0 }, "No inline name if it can't fit beside the timestamp")
    }

    @Test fun sheetSaysWhenNothingWasRecordedAndListsEachServiceWhenSomethingWas() {
        showSource.value = true
        showReason.value = true
        NerdStats.current.value = NerdStats.Snapshot(
            mimeType = "audio/aac", bitrateKbps = 128, sampleRateHz = 44_100, channels = 2,
            sourceName = "Local Storage", mediaId = song.videoId,
        )
        NerdStats.recordSource(song.videoId, "YouTube")
        var strings = emptyMap<String, String>()
        fun renderSheet(whileOpen: (List<SemanticsNode>) -> Unit = {}): Frame {
            val scene = ImageComposeScene(1179, 2556, Density(3f)) {
                LayaTheme(darkTheme = true) {
                    strings = mapOf(
                        "none" to stringResource(Res.string.audio_source_no_outcome),
                        "rate" to stringResource(Res.string.lossless_reason_rate_limited),
                        "missing" to stringResource(Res.string.lossless_reason_not_found),
                        "delivered" to stringResource(Res.string.lossless_provider_delivered),
                        "copy" to stringResource(Res.string.copy_track_log),
                        "unknown" to stringResource(Res.string.audio_source_unknown),
                        "no" to stringResource(Res.string.audio_source_lossless_no),
                        "swapWindow" to stringResource(Res.string.lossless_reason_swap_window_missed),
                    )
                    AudioSourceSheet(HazeState(), song, onDismiss = {})
                }
            }
            return capture(scene, emptyMap(), whileOpen)
        }

        val empty = renderSheet()
        assertNotNull(empty.textBounds(strings.getValue("none")), "No outcome says so: ${empty.texts}")
        assertNotNull(empty.textBounds("Local Storage"), "The playing file takes precedence over the old network source")

        LosslessOutcomes.recordProvider(song.videoId, "Tidal", LosslessMissReason.RATE_LIMITED)
        LosslessOutcomes.recordProvider(song.videoId, "Qobuz", LosslessMissReason.NOT_FOUND)
        val recorded = renderSheet { merged ->
            val copy = merged.firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == strings.getValue("copy") } &&
                    node.config.getOrNull(SemanticsActions.OnClick) != null
            }
            assertNotNull(copy, "Copy track log is a button: ${merged.map { it.config }}")
                .config[SemanticsActions.OnClick].action!!.invoke()
        }
        assertEquals(listOf(song), copied)
        assertNull(recorded.textBounds(strings.getValue("none")))
        assertNotNull(recorded.textBounds("Tidal"))
        assertNotNull(recorded.textBounds(strings.getValue("rate")))
        // The headline (the last service's answer) and Qobuz's own row.
        assertEquals(2, recorded.texts.count { it.first == strings.getValue("missing") }, "${recorded.texts}")
        assertNull(recorded.textBounds(strings.getValue("delivered")))

        NerdStats.current.value = null
        val beforeFormat = renderSheet()
        assertNotNull(beforeFormat.textBounds(strings.getValue("unknown")))
        assertNull(beforeFormat.textBounds(strings.getValue("no")))
        assertEquals(2, beforeFormat.texts.count { it.first == strings.getValue("missing") })

        LosslessOutcomes.recordSwapWindowMissed(song.videoId, StreamFormat(codec = "flac"))
        val tooLateToSwap = renderSheet()
        assertNotNull(tooLateToSwap.textBounds(strings.getValue("swapWindow")))

        showReason.value = false
        val sourceOnly = renderSheet()
        assertNull(sourceOnly.textBounds("Tidal"))
        assertNull(sourceOnly.textBounds(strings.getValue("missing")))
    }
}
