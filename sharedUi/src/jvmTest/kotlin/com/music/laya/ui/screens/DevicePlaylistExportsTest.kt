package com.music.laya.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.Song
import com.music.laya.data.spotify.DevicePlaylistExport
import com.music.laya.sharedui.resources.Res
import com.music.laya.sharedui.resources.create_playlist
import com.music.laya.sharedui.resources.playlist_export_partial
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.jetbrains.compose.resources.stringResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class DevicePlaylistExportsTest {
    private val outcome = CompletableDeferred<DevicePlaylistExport.Outcome>()
    private var submissions = 0
    private val created = mutableListOf<String>()
    private val exports = DevicePlaylistExports(CoroutineScope(Dispatchers.Unconfined)) { _, _ ->
        submissions++
        outcome.await()
    }

    @Test
    fun `an export confirmed once reports its partial outcome on the rebuilt screen`() {
        exports.open(ACCOUNT, "Mix", songs)
        screen { nodes, strings ->
            val confirm = assertNotNull(nodes.firstOrNull { strings.create in it.texts() }, "${nodes.map { it.texts() }}")
                .config[SemanticsActions.OnClick].action!!
            repeat(2) { confirm() }
        }

        outcome.complete(DevicePlaylistExport.Outcome("newPlaylist", 50, complete = false))

        screen { nodes, strings ->
            assertTrue(nodes.any { strings.partial in it.texts() }, "${nodes.map { it.texts() }}")
            assertTrue(nodes.none { strings.create in it.texts() })
        }
        assertEquals(1, submissions)
        assertEquals(listOf("newPlaylist"), created)
    }

    @Test
    fun `an account change voids a confirmation and keeps a sent export for its own account`() {
        exports.open(ACCOUNT, "Mix", songs)
        exports.accountChanged(OTHER_ACCOUNT)
        exports.accountChanged(ACCOUNT)
        assertNull(exports[ACCOUNT])

        exports.open(ACCOUNT, "Mix", songs)
        assertNotNull(exports[ACCOUNT]).submit({ true }, {})
        exports.accountChanged(OTHER_ACCOUNT)
        assertNull(exports[OTHER_ACCOUNT])
        outcome.complete(DevicePlaylistExport.Outcome("newPlaylist", 50, complete = false))
        exports.accountChanged(ACCOUNT)

        assertEquals(ExportStep.Incomplete, exports[ACCOUNT]?.step)
    }

    private class Strings(val create: String, val partial: String)

    private fun screen(whileOpen: (List<SemanticsNode>, Strings) -> Unit) {
        lateinit var strings: Strings
        val scene = ImageComposeScene(800, 800, Density(1f)) {
            strings = Strings(
                stringResource(Res.string.create_playlist),
                stringResource(Res.string.playlist_export_partial, "Mix", 50, songs.size),
            )
            MaterialTheme {
                exports[ACCOUNT]?.let {
                    DevicePlaylistExportDialog(it, isCurrentAccount = { true }, onDismiss = {}, onCreated = created::add)
                }
            }
        }
        fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }
        try {
            repeat(2) { frame -> scene.render(frame * 33_333_333L).close() }
            whileOpen(scene.semanticsOwners.flatMap { it.rootSemanticsNode.all() }, strings)
        } finally {
            scene.close()
        }
    }

    private fun SemanticsNode.texts() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        const val ACCOUNT = "account:profile"
        const val OTHER_ACCOUNT = "account:other"
        val songs = List(51) { index ->
            Song(
                videoId = "Exp${index.toString().padStart(8, '0')}",
                title = "Song $index",
                artist = "Artist",
                thumbnailUrl = null,
                partyCatalogueStatus = PartyCatalogueStatus.PUBLIC,
            )
        }
    }
}
