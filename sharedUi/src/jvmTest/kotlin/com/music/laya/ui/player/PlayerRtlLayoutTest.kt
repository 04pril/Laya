package com.music.laya.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.music.laya.data.settings.MixBlend
import com.music.laya.sharedui.resources.*
import com.music.laya.ui.theme.LayaTheme
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class PlayerRtlLayoutTest {
    private var previousHost: PlayerHost? = null

    @BeforeTest
    fun installHost() {
        previousHost = runCatching { PlayerPlatform.host }.getOrNull()
        val settings = Proxy.newProxyInstance(
            PlayerSettingsSource::class.java.classLoader, arrayOf(PlayerSettingsSource::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getSmartMixBlend" -> MutableStateFlow<MixBlend?>(null)
                "getReduceAnimation" -> MutableStateFlow(true)
                else -> MutableStateFlow(false)
            }
        } as PlayerSettingsSource
        val host = Proxy.newProxyInstance(PlayerHost::class.java.classLoader, arrayOf(PlayerHost::class.java)) { _, method, _ ->
            when (method.name) {
                "getSettings" -> settings
                "getParty" -> MutableStateFlow(PartyUi())
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as PlayerHost
        PlayerPlatform.install(host)
    }

    @AfterTest
    fun restoreHost() {
        previousHost?.let(PlayerPlatform::install)
    }

    private val directions = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)

    private fun render(width: Int, height: Int, direction: LayoutDirection, content: @Composable () -> Unit): ImageComposeScene {
        val scene = ImageComposeScene(width, height, Density(1f)) {
            LayaTheme(darkTheme = true) {
                CompositionLocalProvider(LocalLayoutDirection provides direction, content = content)
            }
        }
        repeat(3) { scene.render(it * 100_000_000L).close() }
        return scene
    }

    private fun ImageComposeScene.nodes(): List<SemanticsNode> {
        fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)
        return semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }
    }

    private fun ImageComposeScene.described(label: String): Rect = nodes().first {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    }.boundsInRoot

    private fun ImageComposeScene.texted(text: String): Rect = nodes().first { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    }.boundsInRoot

    /**
     * The sleeve as the player lays it out: a full-width, zero-high node placing the artwork at its
     * rect, the card's tile inside it placed the same way, and the card's slot beside it, offset
     * from the start edge.
     */
    private data class Sleeve(val sleeve: Rect, val tile: Rect, val slot: Rect)

    private fun sleeveIn(direction: LayoutDirection, boxWidth: Int, start: Int, top: Int, side: Int): Sleeve {
        val rect = Rect(Offset(start.toFloat(), top.toFloat()), Size(side.toFloat(), side.toFloat()))
            .fromStart(boxWidth.toFloat(), direction)
        var sleeve = Rect.Zero
        var tile = Rect.Zero
        var slot = Rect.Zero
        render(boxWidth, 800, direction) {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.layout { measurable, constraints ->
                        val placeable = measurable.measure(Constraints.fixed(side, side))
                        sleeveLayout(constraints) { placeable.place(rect.left.roundToInt(), rect.top.roundToInt()) }
                    },
                ) {
                    Box(Modifier.fillMaxSize().onGloballyPositioned { sleeve = it.boundsInRoot() })
                    Box(
                        Modifier
                            .layout { measurable, constraints ->
                                val placeable = measurable.measure(Constraints.fixed(side, side))
                                sleeveLayout(constraints) { placeable.place(0, 0) }
                            }
                            .onGloballyPositioned { tile = it.boundsInRoot() },
                    )
                }
                Box(
                    Modifier
                        .offset { IntOffset(start, top) }
                        .size(side.dp)
                        .onGloballyPositioned { slot = it.boundsInRoot() },
                )
            }
        }.close()
        return Sleeve(sleeve, tile, slot)
    }

    @Test fun artworkSitsOnScreenOverItsSlotInBothDirections() {
        val width = 390
        // Expanded and centred, then collapsed to the header's thumbnail at the start edge.
        for ((start, top, side) in listOf(Triple(25, 60, 340), Triple(0, 0, 48))) {
            val ltr = sleeveIn(LayoutDirection.Ltr, width, start, top, side)
            val expected = Rect(start.toFloat(), top.toFloat(), (start + side).toFloat(), (top + side).toFloat())
            assertEquals(expected, ltr.sleeve)
            assertEquals(expected, ltr.tile)
            assertEquals(expected, ltr.slot)

            val rtl = sleeveIn(LayoutDirection.Rtl, width, start, top, side)
            val mirrored = Rect(
                (width - start - side).toFloat(), top.toFloat(), (width - start).toFloat(), (top + side).toFloat(),
            )
            assertEquals(mirrored, rtl.sleeve, "RTL sleeve must stay on screen, where its slot is")
            assertEquals(mirrored, rtl.tile)
            assertEquals(mirrored, rtl.slot)
        }
    }

    @Test fun rectFromStartLeavesLtrAndCentredRectsAlone() {
        val card = Rect(25f, 60f, 365f, 400f)
        assertEquals(card, card.fromStart(390f, LayoutDirection.Ltr))
        assertEquals(card, card.fromStart(390f, LayoutDirection.Rtl))
        val thumb = Rect(0f, 0f, 48f, 48f)
        assertEquals(thumb, thumb.fromStart(390f, LayoutDirection.Ltr))
        assertEquals(Rect(342f, 0f, 390f, 48f), thumb.fromStart(390f, LayoutDirection.Rtl))
    }

    @Test fun transportRunsLeftToRightInBothDirections() {
        val bounds = directions.associateWith { direction ->
            lateinit var labels: List<String>
            val scene = render(360, 200, direction) {
                labels = listOf(
                    stringResource(Res.string.widget_previous),
                    stringResource(Res.string.play),
                    stringResource(Res.string.widget_next),
                )
                Box(Modifier.fillMaxWidth()) {
                    TransportRow(false, false, true, true, {}, {}, {}, portraitPhone = true)
                }
            }
            try {
                labels.map { scene.described(it) }
            } finally {
                scene.close()
            }
        }
        for ((direction, row) in bounds) {
            val (previous, play, next) = row
            assertTrue(previous.center.x < play.center.x && play.center.x < next.center.x, "$direction: $row")
        }
        assertEquals(bounds.getValue(LayoutDirection.Ltr), bounds.getValue(LayoutDirection.Rtl))
    }

    @Test fun seekBarTimesRunLeftToRightInBothDirections() {
        // 40% of three minutes: 1:12 gone, 1:48 to go.
        val bounds = directions.associateWith { direction ->
            val scene = render(360, 120, direction) {
                Box(Modifier.fillMaxWidth()) {
                    PlayerScrubber({ 0.4f }, 180_000, false, false, null, {}, {})
                }
            }
            try {
                scene.texted("1:12") to scene.texted("-1:48")
            } finally {
                scene.close()
            }
        }
        for ((direction, times) in bounds) {
            val (elapsed, remaining) = times
            assertTrue(elapsed.right < remaining.left, "$direction: elapsed $elapsed, remaining $remaining")
            assertEquals(0f, elapsed.left, absoluteTolerance = 1f)
            assertEquals(360f, remaining.right, absoluteTolerance = 1f)
        }
        assertEquals(bounds.getValue(LayoutDirection.Ltr), bounds.getValue(LayoutDirection.Rtl))
    }

    @Test fun swipingTowardsTheStartEdgeSkipsForward() {
        val threshold = 72f
        // LTR, as it always was: left is next, right is previous, inside the threshold nothing.
        assertEquals(ArtworkSwipe.Next, artworkSwipe(-100f, threshold, LayoutDirection.Ltr))
        assertEquals(ArtworkSwipe.Next, artworkSwipe(-threshold, threshold, LayoutDirection.Ltr))
        assertEquals(ArtworkSwipe.Previous, artworkSwipe(100f, threshold, LayoutDirection.Ltr))
        assertEquals(ArtworkSwipe.Previous, artworkSwipe(threshold, threshold, LayoutDirection.Ltr))
        assertNull(artworkSwipe(-71f, threshold, LayoutDirection.Ltr))
        assertNull(artworkSwipe(71f, threshold, LayoutDirection.Ltr))
        // RTL: right is next, left is previous.
        assertEquals(ArtworkSwipe.Next, artworkSwipe(100f, threshold, LayoutDirection.Rtl))
        assertEquals(ArtworkSwipe.Next, artworkSwipe(threshold, threshold, LayoutDirection.Rtl))
        assertEquals(ArtworkSwipe.Previous, artworkSwipe(-100f, threshold, LayoutDirection.Rtl))
        assertEquals(ArtworkSwipe.Previous, artworkSwipe(-threshold, threshold, LayoutDirection.Rtl))
        assertNull(artworkSwipe(71f, threshold, LayoutDirection.Rtl))
        assertNull(artworkSwipe(-71f, threshold, LayoutDirection.Rtl))

        assertEquals(-1f, artworkNextDirection(LayoutDirection.Ltr))
        assertEquals(1f, artworkNextDirection(LayoutDirection.Rtl))
    }

    @Test fun skippedSleeveLeavesTheWayTheFingerWentAndTheNeighbourComesFromTheOtherSide() {
        val distance = 1_000f
        for (direction in directions) {
            for (next in listOf(true, false)) {
                // A drag that skips this way, and the throw it gets.
                val drag = (if (next) 1f else -1f) * artworkNextDirection(direction) * 100f
                assertEquals(if (next) ArtworkSwipe.Next else ArtworkSwipe.Previous, artworkSwipe(drag, 72f, direction))
                val exit = artworkSkipExit(next, distance, direction)
                assertEquals(distance, kotlin.math.abs(exit))
                assertEquals(kotlin.math.sign(drag), kotlin.math.sign(exit), "$direction next=$next")
            }
        }
        // LTR unchanged: next leaves to the left and the new cover comes in from the right.
        assertEquals(-distance, artworkSkipExit(true, distance, LayoutDirection.Ltr))
        assertEquals(distance, artworkSkipExit(false, distance, LayoutDirection.Ltr))
        // RTL: next leaves to the right, the new cover comes in from the left.
        assertEquals(distance, artworkSkipExit(true, distance, LayoutDirection.Rtl))
        assertEquals(-distance, artworkSkipExit(false, distance, LayoutDirection.Rtl))
    }
}
