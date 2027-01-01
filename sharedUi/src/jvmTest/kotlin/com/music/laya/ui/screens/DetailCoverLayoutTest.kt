package com.music.laya.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.Uri
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import com.music.laya.data.model.BrowseType
import com.music.laya.data.model.DetailPage
import com.music.laya.data.model.Song
import com.music.laya.data.model.UiState
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.download_all
import com.music.laya.sharedui.resources.play
import com.music.laya.sharedui.resources.shuffle
import com.music.laya.ui.AppUi
import com.music.laya.ui.AppUiHost
import com.music.laya.ui.player.OutputFormatUi
import com.music.laya.ui.player.PartyUi
import com.music.laya.ui.player.PlayerHost
import com.music.laya.ui.player.PlayerPlatform
import com.music.laya.ui.player.PlayerSettingsSource
import com.music.laya.ui.theme.LayaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import kotlin.math.min
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The album / playlist header as drawn: a cover runs edge to edge on an upright phone and
 * stays framed everywhere else, and a page without one keeps the framed placeholder.
 * Renders land in `build/detail-cover-proof/`.
 */
@OptIn(ExperimentalComposeUiApi::class, DelicateCoilApi::class)
class DetailCoverLayoutTest {
    private var expandedPhone = false
    private var iPad = false

    @BeforeTest fun install() {
        val settings = Proxy.newProxyInstance(
            PlayerSettingsSource::class.java.classLoader, arrayOf(PlayerSettingsSource::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getLyricsOffsetMs" -> MutableStateFlow(0)
                "getSmartMixBlend" -> MutableStateFlow<com.music.laya.data.settings.MixBlend?>(null)
                else -> MutableStateFlow(false)
            }
        } as PlayerSettingsSource
        val host = Proxy.newProxyInstance(PlayerHost::class.java.classLoader, arrayOf(PlayerHost::class.java)) { _, method, _ ->
            when {
                method.name == "getSettings" -> settings
                method.name == "getParty" -> MutableStateFlow(PartyUi())
                method.name == "getOutputFormat" -> MutableStateFlow(OutputFormatUi())
                method.name == "isExpandedPhone" || method.name == "getIsExpandedPhone" -> expandedPhone
                method.name == "isIPad" || method.name == "getIsIPad" -> iPad
                method.returnType == java.lang.Boolean.TYPE -> false
                method.returnType == java.lang.Float.TYPE -> 0f
                method.returnType == java.lang.Integer.TYPE -> 0
                method.returnType == java.lang.Long.TYPE -> 0L
                else -> null
            }
        } as PlayerHost
        PlayerPlatform.install(host)
        AppUi.install(
            Proxy.newProxyInstance(AppUiHost::class.java.classLoader, arrayOf(AppUiHost::class.java)) { _, method, _ ->
                when (method.name) {
                    "downloadedIds" -> emptySet<String>()
                    "getPinnedPlaylists" -> MutableStateFlow(emptyList<String>())
                    "getSwipeToPlayNext" -> MutableStateFlow(false)
                    else -> null
                }
            } as AppUiHost,
        )
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(PlatformContext.INSTANCE)
                .components { add(CoverFetcher.Factory()) }
                .build(),
        )
    }

    @AfterTest fun resetImages() = SingletonImageLoader.reset()

    @Test fun onlyAnUprightPhoneRunsTheCoverEdgeToEdge() {
        assertTrue(releaseCoverBleeds(393.dp, 852.dp, expandedPhone = false, iPad = false))
        assertTrue(releaseCoverBleeds(360.dp, 640.dp, expandedPhone = false, iPad = false))
        assertTrue(releaseCoverBleeds(599.dp, 1000.dp, expandedPhone = false, iPad = false))
        // A tablet upright or on its side, and a phone on its side.
        assertFalse(releaseCoverBleeds(600.dp, 1000.dp, expandedPhone = false, iPad = false))
        assertFalse(releaseCoverBleeds(834.dp, 1194.dp, expandedPhone = false, iPad = false))
        assertFalse(releaseCoverBleeds(1194.dp, 834.dp, expandedPhone = false, iPad = false))
        assertFalse(releaseCoverBleeds(852.dp, 393.dp, expandedPhone = false, iPad = false))
        // An iPad in a phone-narrow Slide Over window, and an iPhone Duo folded.
        assertFalse(releaseCoverBleeds(320.dp, 694.dp, expandedPhone = false, iPad = true))
        assertFalse(releaseCoverBleeds(393.dp, 852.dp, expandedPhone = true, iPad = false))
    }

    @Test fun phoneCoverRunsUnderTheBarsAndFadesWithoutMovingAnythingElse() {
        // Each cover under the theme whose status glyphs it works against: light glyphs on the
        // dark theme over a pale sleeve, dark glyphs on the light theme over a dark one.
        for ((name, url, dark) in listOf(
            Triple("phone-light-cover", COVER_LIGHT, true),
            Triple("phone-dark-cover", COVER_DARK, false),
        )) {
            RenderedPage(PHONE_W, PHONE_H, dark, album(url)).use { page ->
                val first = page.frame()
                val art = assertNotNull(first.cover, "$name: cover drawn on the first frame")
                val settled = page.settle { page.coverLoaded(it, url) && page.veilSettled(it, url) }
                page.save(name)
                val cover = assertNotNull(settled.cover)
                assertEquals(art, cover, "$name: the cover doesn't move once its picture arrives")

                val artHeight = min(PHONE_W / 0.95f, PHONE_H * 0.6f) * SCALE
                assertEquals(0f, cover.left, 1f, name)
                assertEquals(0f, cover.top, 1f, "$name: up under the status and top bars")
                assertEquals(page.width.toFloat(), cover.right, 1f, name)
                assertEquals(artHeight, cover.height, 2f, name)
                assertTrue(page.coverLoaded(settled, url), "$name: ${page.sample(cover)}")

                // The band under the status glyphs pulled away from them: darker under the dark
                // theme's light glyphs, lighter under the light theme's dark ones.
                val band = page.luminance(page.width / 2, 2)
                val body = page.sample(cover)
                if (dark) assertTrue(body - band >= 0.3f, "$name: band $band over cover $body")
                else assertTrue(band - body >= 0.15f, "$name: band $band over cover $body")

                val title = settled.text(TITLE)
                assertTrue(title.top >= cover.top + cover.height * 0.85f, "$name: title on the faded foot, $title in $cover")
                assertTrue(title.top >= TOP_BAR * SCALE, "$name: title clear of the top bar")
                settled.assertReachable(page, name)
            }
        }
    }

    @Test fun noCoverAndEveryNonPhoneLayoutKeepTheFrame() {
        val cases = listOf(
            Triple("phone-no-cover", PHONE_W to PHONE_H, null),
            Triple("tablet-light-cover", TABLET_W to TABLET_H, COVER_LIGHT),
            Triple("tablet-dark-cover", TABLET_W to TABLET_H, COVER_DARK),
            Triple("tablet-no-cover", TABLET_W to TABLET_H, null),
            Triple("phone-landscape-light-cover", PHONE_H to PHONE_W, COVER_LIGHT),
        )
        for ((name, size, coverUrl) in cases) {
            val (w, h) = size
            RenderedPage(w, h, dark = true, initial = album(coverUrl)).use { page ->
                val settled = page.settle { coverUrl == null || page.coverLoaded(it, coverUrl) }
                page.save(name)
                val cover = assertNotNull(settled.cover, name)
                val sleeve = min(w * 0.76f, h * 0.5f) * SCALE
                assertEquals(sleeve, cover.width, 2f, "$name: framed at its usual size")
                assertEquals(cover.left, page.width - cover.right, 2f, "$name: centred")
                assertTrue(cover.left > 0f, name)
                assertEquals(TOP_BAR * SCALE, cover.top, 2f, "$name: below the top bar")
                if (h > w) settled.assertReachable(page, name)
            }
        }
    }

    @Test fun duoAndIpadKeepTheFrameAtPhoneSize() {
        for ((name, duo, pad) in listOf(Triple("duo-folded", true, false), Triple("ipad-slide-over", false, true))) {
            expandedPhone = duo
            iPad = pad
            RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(COVER_LIGHT)).use { page ->
                val cover = assertNotNull(page.settle { page.coverLoaded(it, COVER_LIGHT) }.cover)
                assertTrue(cover.left > 0f && cover.top >= TOP_BAR * SCALE - 2f, "$name: $cover")
            }
        }
    }

    @Test fun aCoverThatArrivesLateOrChangesNeverJumpsOrBlanks() {
        // Settled framed with no cover: one turning up afterwards goes into the frame.
        RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(null)).use { page ->
            val framed = assertNotNull(page.settle { true }.cover)
            page.page = album(COVER_LIGHT)
            val later = page.settle { page.coverLoaded(it, COVER_LIGHT) }
            assertEquals(framed, later.cover)
            assertTrue(page.coverLoaded(later, COVER_LIGHT))
        }
        // Still loading with no cover, a playlist opened from a link or an album opened by name: already
        // at the full-bleed height, so nothing moves when the cover comes, and no placeholder meanwhile.
        for ((title, id) in listOf("" to PLAYLIST_ID, TITLE to ALBUM_ID)) {
            RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(null, loading = true, title, id)).use { page ->
                val loading = page.settle { true }
                page.save("phone-loading-no-cover")
                val band = assertNotNull(loading.cover)
                assertEquals(0f, band.left, 1f)
                assertEquals(0f, band.top, 1f)
                assertEquals(page.width.toFloat(), band.right, 1f)
                assertEquals(null, loading.placeholder)
                page.page = album(COVER_LIGHT, id = id)
                val loaded = page.settle { page.coverLoaded(it, COVER_LIGHT) }
                page.save("phone-loaded-cover")
                assertEquals(band, loaded.cover)
                if (title == TITLE) assertEquals(loading.text(TITLE), loaded.text(TITLE), "the title stays where it was")
            }
        }
        // Opened from a card with no picture, as the liked songs are: framed from the first frame,
        // whether the response brings a cover or not.
        for (cover in listOf(null, COVER_LIGHT)) {
            RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(null, loading = true, id = PLAYLIST_ID)).use { page ->
                val loading = page.settle { true }
                assertTrue(assertNotNull(loading.cover).left > 0f, "framed while loading: ${loading.cover}")
                page.page = album(cover, id = PLAYLIST_ID)
                val loaded = page.settle { cover == null || page.coverLoaded(it, cover) }
                assertEquals(loading.cover, loaded.cover, "$cover")
                assertEquals(loading.text(TITLE), loaded.text(TITLE), "$cover: the title stays where it was")
            }
        }
        // The card's cover handed over to the page's own: the old picture stays until the new
        // one has drawn, and nothing moves.
        RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(COVER_LIGHT)).use { page ->
            val before = page.settle { page.coverLoaded(it, COVER_LIGHT) }
            page.page = album(COVER_DARK)
            var shot = page.frame()
            val deadline = System.nanoTime() + SETTLE_NANOS
            while (!page.coverLoaded(shot, COVER_DARK) && System.nanoTime() < deadline) {
                assertTrue(page.coverLoaded(shot, COVER_LIGHT), "never the bare backdrop: ${page.sample(assertNotNull(shot.cover))}")
                assertEquals(before.cover, shot.cover)
                Thread.sleep(16)
                shot = page.frame()
            }
            assertTrue(page.coverLoaded(shot, COVER_DARK))
            assertEquals(before.cover, shot.cover)
        }
    }

    @Test fun theStatusVeilLastsExactlyAsLongAsTheCoverUnderTheGlyphs() {
        // At rest and a top bar's height up the cover is still solid under the glyphs; through
        // its fading foot the veil goes with it, and once the page colour is there it is gone.
        assertEquals(1f, coverShowing(0f, artTop = 0f, artHeight = 800f), 0.001f)
        assertEquals(1f, coverShowing(0f, artTop = -128f, artHeight = 800f), 0.001f)
        assertEquals(0.7f, coverShowing(0f, artTop = -520f, artHeight = 800f), 0.001f)
        assertEquals(0.05f, coverShowing(0f, artTop = -752f, artHeight = 800f), 0.001f)
        assertEquals(0f, coverShowing(0f, artTop = -800f, artHeight = 800f), 0.001f)
        assertEquals(0f, coverShowing(0f, artTop = -1600f, artHeight = 800f), 0.001f)

        for ((name, url, dark) in listOf(
            Triple("phone-light-cover", COVER_LIGHT, true),
            Triple("phone-dark-cover", COVER_DARK, false),
        )) {
            RenderedPage(PHONE_W, PHONE_H, dark, album(url)).use { page ->
                val atRest = page.settle { page.coverLoaded(it, url) && page.veilSettled(it, url) }
                val cover = assertNotNull(atRest.cover)
                val restingEdge = page.bandEdge(url)
                val topBar = TOP_BAR * SCALE
                page.scroll(topBar)
                page.settle { true }
                page.save("$name-scrolled")
                // Semantics bounds don't follow a placement-only offset here, so the picture itself
                // is measured: its second colour starts a top bar's height higher.
                assertEquals(restingEdge - topBar, page.bandEdge(url), 3f, "$name: the cover went up with the page")
                val band = page.luminance(page.width / 2, 2)
                val body = page.luminance(page.width / 2, (topBar + 40f).toInt())
                if (dark) assertTrue(body - band >= 0.3f, "$name scrolled: band $band over cover $body")
                else assertTrue(band - body >= 0.15f, "$name scrolled: band $band over cover $body")

                // Scrolled until the cover's foot has passed the top: page colour under the
                // glyphs, and no veil left on it.
                page.scroll(cover.height - topBar)
                page.settle { true }
                page.save("$name-scrolled-past")
                assertEquals(0, page.listState.firstVisibleItemIndex)
                assertEquals(cover.height, page.listState.firstVisibleItemScrollOffset.toFloat(), 1f)
                val top = page.pixel(2, 2)
                val page2 = page.pixel(2, page.height - 4)
                assertTrue(top.closeTo(page2), "$name: $top at the top, $page2 on the page")
            }
        }
    }

    @Test fun theStatusVeilFollowsTheStripOfCoverUnderTheGlyphs() {
        // Two dark bands over light ones: read between their middles, held at either end.
        val bands = List(10) { if (it < 2) 0f else 1f }
        assertEquals(0f, bands.luminanceAt(-1f), 0.001f)
        assertEquals(0f, bands.luminanceAt(0.15f), 0.001f)
        assertEquals(0.5f, bands.luminanceAt(0.2f), 0.001f)
        assertEquals(1f, bands.luminanceAt(0.25f), 0.001f)
        assertEquals(1f, bands.luminanceAt(2f), 0.001f)

        // Light glyphs over a cover that is dark at the top and pale below, scrolled until the pale is under them.
        RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(COVER_DARK_TOP)).use { page ->
            page.settle { page.coverLoaded(it, COVER_DARK_TOP) }
            page.scroll(230f)
            page.settle { true }
            page.save("phone-dark-top-scrolled")
            val band = page.luminance(page.width / 2, 2)
            val body = page.luminance(page.width / 2, (TOP_BAR * SCALE + 40f).toInt())
            assertTrue(body - band >= 0.45f, "band $band over cover $body")
        }
    }

    @Test fun aCoverThatFailsToLoadShowsThePlaceholder() {
        RenderedPage(PHONE_W, PHONE_H, dark = true, initial = album(COVER_BROKEN)).use { page ->
            val failed = page.settle { it.placeholder != null }
            page.save("phone-failed-cover")
            val cover = assertNotNull(failed.cover)
            assertEquals(0f, cover.left, 1f)
            assertEquals(cover, failed.placeholder)
            failed.assertReachable(page, "failed cover")
        }
    }

    private class Shot(
        val cover: Rect?,
        val placeholder: Rect?,
        val texts: Map<String, Rect>,
        val descriptions: Map<String, Rect>,
    ) {
        fun text(text: String): Rect = assertNotNull(texts[text], "\"$text\" on screen: ${texts.keys}")
        fun description(text: String): Rect = assertNotNull(descriptions[text], "\"$text\" on screen: ${descriptions.keys}")

        /** Title, credit, Play, Shuffle, Download and the first track all on the first screen. */
        fun assertReachable(page: RenderedPage, name: String) {
            val height = page.height.toFloat()
            for (rect in listOf(
                text(TITLE), text(CREDIT), text(page.labels.getValue("play")),
                description(page.labels.getValue("shuffle")), description(page.labels.getValue("download")),
                text(SONGS.first().title),
            )) {
                assertTrue(rect.top >= 0f && rect.bottom <= height && rect.width > 0f, "$name: $rect in $height")
            }
        }
    }

    private inner class RenderedPage(widthDp: Int, heightDp: Int, dark: Boolean, initial: DetailPage) : AutoCloseable {
        var page by mutableStateOf(initial)
        val listState = LazyListState()
        val width = widthDp * SCALE.toInt()
        val height = heightDp * SCALE.toInt()
        val labels = mutableMapOf<String, String>()
        private var time = 0L
        private var image: org.jetbrains.skia.Image? = null
        private var pixels: androidx.compose.ui.graphics.ImageBitmap? = null
        // On the event thread, which is the Main dispatcher Coil and the effects resume on, so
        // composition, image loads and state writes take turns as they do on a phone.
        private val scene = onEdt { ImageComposeScene(width, height, Density(SCALE)) {
            LayaTheme(darkTheme = dark) {
                labels["play"] = stringResource(Res.string.play)
                labels["shuffle"] = stringResource(Res.string.shuffle)
                labels["download"] = stringResource(Res.string.download_all)
                DetailScreen(
                    page = page,
                    currentSong = null,
                    isPlaying = false,
                    onSongClick = { _, _ -> },
                    onPlay = {},
                    onSongLongPress = {},
                    onSongSwipe = {},
                    onShuffle = {},
                    onSectionItemClick = {},
                    onArtistClick = { _, _ -> },
                    onAddSuggested = {},
                    contentPadding = PaddingValues(0.dp),
                    onDownloadSongs = {},
                    listState = listState,
                )
            }
        } }

        fun frame(): Shot = onEdt {
            time += 16_000_000L
            image?.close()
            pixels = null
            image = scene.render(time)
            val all = scene.semanticsOwners.flatMap { nodes(it.unmergedRootSemanticsNode) }
            val cover = all.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == DETAIL_COVER_TAG }?.boundsInRoot
            // The first of each, in tree order: the header's credit, not a track row's.
            val texts = all.flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text to node.boundsInRoot }
            }.reversed().toMap()
            val descriptions = all.flatMap { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().map { it to node.boundsInRoot }
            }.reversed().toMap()
            val placeholder = all.firstOrNull {
                it.config.getOrNull(SemanticsProperties.TestTag) == DETAIL_COVER_PLACEHOLDER_TAG
            }?.boundsInRoot
            Shot(cover, placeholder, texts, descriptions)
        }

        /** Frames, with real time between them for the image loads, until [ready] or a few seconds pass. */
        fun settle(ready: (Shot) -> Boolean): Shot {
            val deadline = System.nanoTime() + SETTLE_NANOS
            var shot = frame()
            repeat(3) { shot = frame() }
            while (!ready(shot) && System.nanoTime() < deadline) {
                Thread.sleep(16)
                shot = frame()
            }
            // Let the palette crossfade and the veil's fade finish.
            repeat(30) { shot = frame() }
            return shot
        }

        fun scroll(px: Float) {
            onEdt {
                val to = listState.firstVisibleItemScrollOffset + px.roundToInt()
                runBlocking { listState.scrollToItem(0, to) }
            }
        }

        fun pixel(x: Int, y: Int): Color {
            val bitmap = pixels ?: assertNotNull(image).toComposeImageBitmap().also { pixels = it }
            val out = IntArray(1)
            bitmap.readPixels(out, x.coerceIn(0, width - 1), y.coerceIn(0, height - 1), 1, 1)
            return Color(out[0])
        }

        fun luminance(x: Int, y: Int): Float = pixel(x, y).luminance()

        /** How far down the middle of the screen the cover's sleeve gives way to its band of second colour. */
        fun bandEdge(cover: String): Float {
            val y = (TOP_BAR * SCALE).toInt()..height / 2
            return assertNotNull(y.firstOrNull { row ->
                val l = luminance(width / 2, row)
                if (cover == COVER_LIGHT) l < 0.6f else l > 0.04f
            }, "no band edge").toFloat()
        }

        /** The cover's own colour, below the veil and above the foot's fade. */
        fun sample(cover: Rect): Float = luminance(cover.center.x.toInt(), (cover.top + cover.height * 0.3f).toInt())

        fun coverLoaded(shot: Shot, cover: String): Boolean {
            val rect = shot.cover ?: return false
            val l = sample(rect)
            return if (cover == COVER_DARK) l < 0.05f else l > 0.6f
        }

        fun veilSettled(shot: Shot, cover: String): Boolean {
            val rect = shot.cover ?: return false
            val gap = abs(sample(rect) - luminance(width / 2, 2))
            return gap >= if (cover == COVER_LIGHT) 0.3f else 0.15f
        }

        fun save(name: String) {
            val dir = File("build/detail-cover-proof").apply { mkdirs() }
            File(dir, "$name.png").writeBytes(assertNotNull(assertNotNull(image).encodeToData(EncodedImageFormat.PNG)).bytes)
        }

        override fun close() = onEdt {
            image?.close()
            scene.close()
        }
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    /** Serves the two test covers from memory, the way a cached card's arrive. */
    private class CoverFetcher(private val pixels: Bitmap) : Fetcher {
        override suspend fun fetch(): FetchResult = ImageFetchResult(pixels.asImage(), isSampled = false, dataSource = DataSource.MEMORY)

        class Factory : Fetcher.Factory<Uri> {
            override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? = when (data.toString()) {
                COVER_LIGHT -> CoverFetcher(sleeve(0xFFF3EAD7.toInt(), 0xFFD9A07A.toInt()))
                COVER_DARK -> CoverFetcher(sleeve(0xFF0E1622.toInt(), 0xFF1F5A66.toInt()))
                COVER_DARK_TOP -> CoverFetcher(sleeve(0xFF0E1622.toInt(), 0xFFF3EAD7.toInt(), bandFrom = 13))
                else -> null
            }
        }
    }

    private companion object {
        const val PHONE_W = 393
        const val PHONE_H = 852
        const val TABLET_W = 834
        const val TABLET_H = 1194
        const val SCALE = 2f
        /** The top bar's foot in the scene, which has no status bar inset: 52 + 12. */
        const val TOP_BAR = 64f
        const val SETTLE_NANOS = 5_000_000_000L
        const val COVER_LIGHT = "laya-test://cover/light"
        const val COVER_DARK = "laya-test://cover/dark"
        const val COVER_DARK_TOP = "laya-test://cover/dark-top"
        /** No fetcher serves it: the request fails, as an unreachable cover does. */
        const val COVER_BROKEN = "laya-test://cover/broken"
        const val TITLE = "Snow Day"
        const val CREDIT = "Aurora Lane"

        val SONGS = (1..12).map { n -> Song("track-$n", "Track number $n", CREDIT, null, durationText = "3:${10 + n}") }

        /** The same colour to within rounding: 3/255 a channel. */
        fun Color.closeTo(other: Color): Boolean =
            abs(red - other.red) <= 0.012f && abs(green - other.green) <= 0.012f && abs(blue - other.blue) <= 0.012f

        const val ALBUM_ID = "MPREb_cover_test"
        const val PLAYLIST_ID = "VLPL_cover_test"

        fun album(cover: String?, loading: Boolean = false, title: String = TITLE, id: String = ALBUM_ID) = DetailPage(
            browseId = id,
            title = title,
            subtitle = "Album • $CREDIT • 2026",
            thumbnailUrl = cover,
            songs = if (loading) UiState.Loading else UiState.Success(SONGS),
            type = BrowseType.ALBUM,
        )

        /** A flat cover with a band of a second colour across its lower part, so the palette has a hue. */
        fun sleeve(base: Int, band: Int, bandFrom: Int = 40): Bitmap {
            val size = 64
            val pixels = IntArray(size * size) { i -> if (i / size >= bandFrom) band else base }
            val bitmap = Bitmap()
            bitmap.allocPixels(ImageInfo(size, size, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL))
            val bytes = ByteBuffer.allocate(pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            bytes.asIntBuffer().put(pixels)
            bitmap.installPixels(bytes.array())
            bitmap.setImmutable()
            return bitmap
        }
    }
}
