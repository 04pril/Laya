package com.music.laya.ui.player

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.music.laya.data.settings.MixBlend
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.autoplay_empty_description
import com.music.laya.sharedui.resources.autoplay_on
import com.music.laya.sharedui.resources.autoplay_paused_by_repeat
import com.music.laya.sharedui.resources.autoplay_paused_by_repeat_description
import com.music.laya.ui.theme.LayaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class AutoplayPausedUiTest {
    private var previousHost: PlayerHost? = null

    @BeforeTest
    fun installHost() {
        previousHost = runCatching { PlayerPlatform.host }.getOrNull()
        val settings = Proxy.newProxyInstance(
            PlayerSettingsSource::class.java.classLoader,
            arrayOf(PlayerSettingsSource::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getSmartMixBlend" -> MutableStateFlow<MixBlend?>(null)
                "getLyricsOffsetMs" -> MutableStateFlow(0)
                else -> MutableStateFlow(false)
            }
        } as PlayerSettingsSource
        val host = Proxy.newProxyInstance(
            PlayerHost::class.java.classLoader,
            arrayOf(PlayerHost::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getSettings" -> settings
                "getParty" -> MutableStateFlow(PartyUi())
                "getOutputFormat" -> MutableStateFlow(OutputFormatUi())
                "getHasNativeOutputGlyph", "getProminentOutputCaption" -> false
                "rememberAudioOutputs" -> emptyList<AudioOutputDevice>()
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as PlayerHost
        PlayerPlatform.install(host)
    }

    @AfterTest
    fun restoreHost() {
        previousHost?.let(PlayerPlatform::install)
    }

    @Test
    fun playerActionRowAnnouncesAutoplayPausedWhileRepeatIsActive() {
        lateinit var pausedLabel: String
        lateinit var onLabel: String
        val pausedScene = ImageComposeScene(400, 120, Density(1f)) {
            LayaTheme(darkTheme = true) {
                pausedLabel = stringResource(Res.string.autoplay_paused_by_repeat)
                onLabel = stringResource(Res.string.autoplay_on)
                PlayerActionRow(
                    lyricsOpen = false,
                    queueOpen = true,
                    shuffleEnabled = false,
                    repeatMode = RepeatModes.ALL,
                    autoplayEnabled = true,
                    autoplayPausedByRepeat = true,
                    onToggleLyrics = {},
                    onToggleQueue = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onToggleAutoplay = {},
                    onOpenOutput = {},
                    onListenTogether = {},
                    onOpenListenTogetherMembers = {},
                )
            }
        }
        try {
            pausedScene.render()
            val descriptions = pausedScene.semanticsDescriptions()
            assertTrue(pausedLabel in descriptions, "Expected paused AutoPlay label in $descriptions")
            assertFalse(onLabel in descriptions, "Paused AutoPlay must not claim to be active in $descriptions")
        } finally {
            pausedScene.close()
        }

        val activeScene = ImageComposeScene(400, 120, Density(1f)) {
            LayaTheme(darkTheme = true) {
                PlayerActionRow(
                    lyricsOpen = false,
                    queueOpen = true,
                    shuffleEnabled = false,
                    repeatMode = RepeatModes.OFF,
                    autoplayEnabled = true,
                    autoplayPausedByRepeat = false,
                    onToggleLyrics = {},
                    onToggleQueue = {},
                    onToggleShuffle = {},
                    onCycleRepeat = {},
                    onToggleAutoplay = {},
                    onOpenOutput = {},
                    onListenTogether = {},
                    onOpenListenTogetherMembers = {},
                )
            }
        }
        try {
            activeScene.render()
            val descriptions = activeScene.semanticsDescriptions()
            assertTrue(onLabel in descriptions, "Expected active AutoPlay label in $descriptions")
            assertFalse(pausedLabel in descriptions)
        } finally {
            activeScene.close()
        }
    }

    @Test
    fun autoplayHeadingDisplaysPausedSubtitleWhileRepeatIsActive() {
        lateinit var pausedSubtitle: String
        lateinit var emptySubtitle: String
        val pausedScene = ImageComposeScene(400, 140, Density(1f)) {
            LayaTheme(darkTheme = true) {
                pausedSubtitle = stringResource(Res.string.autoplay_paused_by_repeat_description)
                emptySubtitle = stringResource(Res.string.autoplay_empty_description)
                AutoplayHeading(hasTracks = false, pausedByRepeat = true)
            }
        }
        try {
            pausedScene.render()
            val texts = pausedScene.semanticsTexts()
            assertTrue(pausedSubtitle in texts, "Expected paused subtitle in $texts")
            assertFalse(emptySubtitle in texts)
        } finally {
            pausedScene.close()
        }

        val normalScene = ImageComposeScene(400, 140, Density(1f)) {
            LayaTheme(darkTheme = true) {
                AutoplayHeading(hasTracks = false, pausedByRepeat = false)
            }
        }
        try {
            normalScene.render()
            val texts = normalScene.semanticsTexts()
            assertTrue(emptySubtitle in texts, "Expected normal empty subtitle in $texts")
            assertFalse(pausedSubtitle in texts)
        } finally {
            normalScene.close()
        }
    }

    @Test
    fun tabletPlayerActionRowAnnouncesAutoplayPausedWhileRepeatIsActive() {
        lateinit var pausedLabel: String
        lateinit var onLabel: String
        val pausedScene = ImageComposeScene(600, 120, Density(1f)) {
            LayaTheme(darkTheme = true) {
                pausedLabel = stringResource(Res.string.autoplay_paused_by_repeat)
                onLabel = stringResource(Res.string.autoplay_on)
                TabletPlayerActionRow(
                    lyricsOpen = false,
                    queueOpen = false,
                    autoplayEnabled = true,
                    accountName = null,
                    onToggleLyrics = {},
                    onToggleQueue = {},
                    onToggleAutoplay = {},
                    onOpenOutput = {},
                    onListenTogether = {},
                    onOpenMembers = {},
                    autoplayPausedByRepeat = true,
                )
            }
        }
        try {
            pausedScene.render()
            val descriptions = pausedScene.semanticsDescriptions()
            assertTrue(pausedLabel in descriptions, "Expected paused AutoPlay label in $descriptions")
            assertFalse(onLabel in descriptions)
        } finally {
            pausedScene.close()
        }

        val activeScene = ImageComposeScene(600, 120, Density(1f)) {
            LayaTheme(darkTheme = true) {
                TabletPlayerActionRow(
                    lyricsOpen = false,
                    queueOpen = false,
                    autoplayEnabled = true,
                    accountName = null,
                    onToggleLyrics = {},
                    onToggleQueue = {},
                    onToggleAutoplay = {},
                    onOpenOutput = {},
                    onListenTogether = {},
                    onOpenMembers = {},
                    autoplayPausedByRepeat = false,
                )
            }
        }
        try {
            activeScene.render()
            val descriptions = activeScene.semanticsDescriptions()
            assertTrue(onLabel in descriptions, "Expected active AutoPlay label in $descriptions")
            assertFalse(pausedLabel in descriptions)
        } finally {
            activeScene.close()
        }
    }

    private fun ImageComposeScene.semanticsDescriptions(): Set<String> =
        collectNodes().flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }.toSet()

    private fun ImageComposeScene.semanticsTexts(): Set<String> =
        collectNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { s -> s.text } }.toSet()

    private fun ImageComposeScene.collectNodes(): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return out
    }
}
