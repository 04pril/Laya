package com.music.laya.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.music.laya.data.home.DialEntry
import com.music.laya.data.model.ShelfItem
import com.music.laya.data.model.UiState
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.artists
import com.music.laya.sharedui.resources.home_speed_dial
import com.music.laya.ui.theme.LayaTheme
import org.jetbrains.compose.resources.stringResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class HomeDialLayoutTest {
    private val dials = HomeDials(
        speedDial = List(12) { DialEntry(ShelfItem("S$it", "", null, "v$it", null)) },
        artists = List(12) { DialEntry(ShelfItem("A$it", "", null, null, "UC$it")) },
        luckyPool = emptyList(),
        historyCovers = emptyList(),
    )
    private val inputs = HomeDialInputs(emptyList(), null, {}, UiState.Loading, null, null)

    private class Rendered(val bounds: (String) -> Rect, val keys: List<Any>)

    private fun render(width: Int): Rendered {
        val listState = LazyListState()
        var speedTitle by mutableStateOf("")
        var artistTitle by mutableStateOf("")
        val scene = ImageComposeScene(width, 2000, Density(1f)) {
            LayaTheme(darkTheme = true) {
                speedTitle = stringResource(Res.string.home_speed_dial)
                artistTitle = stringResource(Res.string.artists)
                LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), state = listState) {
                    homeDialItems(
                        inputs, dials, loading = false, onOpen = {}, onMore = null, maxGridHeight = null,
                        onScrollToFeed = {}, withArtists = true, sideBySide = dialsSideBySide(width.dp),
                    )
                }
            }
        }
        try {
            repeat(4) { scene.render((it + 1) * 100_000_000L).close() }
            fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)
            val semantics = scene.semanticsOwners.flatMap { nodes(it.rootSemanticsNode) }
            val labels = mapOf("speed" to speedTitle, "artists" to artistTitle)
            val byLabel = mutableMapOf<String, Rect>()
            for (node in semantics) {
                val names = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                names.forEach { byLabel.getOrPut(it) { node.boundsInRoot } }
            }
            val found = { label: String -> byLabel[labels[label] ?: label] ?: error("Missing $label at $width") }
            return Rendered(found, listState.layoutInfo.visibleItemsInfo.map { it.key })
        } finally {
            scene.close()
        }
    }

    /** A tile's cell: the tile reaches 2dp past it on every side. */
    private fun cell(r: Rendered, label: String) = r.bounds(label).deflate(2f)

    @Test
    fun narrowDialsStackAndStartAtTheHeadingGutter() {
        for (width in listOf(390, 834)) {
            val r = render(width)
            assertEquals(listOf<Any>(SPEED_DIAL_KEY, ARTIST_DIAL_KEY), r.keys)
            assertEquals(16f, cell(r, "S0").left, 1f, "Speed Dial must start at the gutter, not centred, at $width")
            assertEquals(16f, cell(r, "A0").left, 1f, "Artists must start at the gutter, not centred, at $width")
            assertTrue(r.bounds("artists").top >= cell(r, "S11").bottom, "Artists follows the Speed Dial at $width")
        }
        // A phone keeps a third of the width per tile.
        assertEquals((390f - 16f * 2 - 8f * 2) / 3f, cell(render(390), "S0").width, 1f)
    }

    @Test
    fun wideDialsSitSideBySideUnderTheirHeadings() {
        assertFalse(dialsSideBySide(1032.dp), "An upright 13-inch iPad stacks the dials")
        val width = 1194
        val r = render(width)
        assertEquals(listOf<Any>(SPEED_DIAL_KEY), r.keys)
        val half = width / 2f
        assertEquals(r.bounds("speed").top, r.bounds("artists").top, 1f)
        // Tiles keep their 160dp cap side by side, so the dial is no taller than a lone one.
        val grid = 16f + 160f * 3 + 8f * 2
        assertEquals(160f, cell(r, "S0").width, 1f)
        assertEquals(16f, cell(r, "S0").left, 1f)
        assertEquals(grid, cell(r, "S2").right, 1f)
        assertEquals(half + 16f, cell(r, "A0").left, 1f)
        assertEquals(half + grid, cell(r, "A2").right, 1f)
        assertEquals(cell(r, "S0").top, cell(r, "A0").top, 1f)
        assertTrue(r.bounds("artists").left >= half && r.bounds("artists").bottom <= cell(r, "A0").top)
    }
}
