package com.music.laya.data.spotify

import com.music.laya.data.model.PRIVATELY_OWNED_TRACK
import com.music.laya.data.model.PartyCatalogueStatus
import com.music.laya.data.model.PlaylistPrivacy
import com.music.laya.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DevicePlaylistExportTest {
    @Test
    fun `plan keeps only trusted YouTube Music rows in playlist order`() {
        val first = track(1)
        val second = track(2)
        val plan = DevicePlaylistExport.plan(listOf(
            first,
            track(3).copy(videoId = "spotify:pending:123"),
            track(4).copy(videoId = "short"),
            track(5).copy(localUri = "file:///music/track"),
            track(6).copy(localPath = "/music/track"),
            track(7).copy(videoType = PRIVATELY_OWNED_TRACK),
            track(8).copy(partyCatalogueStatus = PartyCatalogueStatus.PRIVATE),
            track(9).copy(partyCatalogueStatus = PartyCatalogueStatus.UNVERIFIED),
            track(10).copy(partyCatalogueStatus = null),
            track(11).copy(videoId = "src:tidal::123"),
            track(12).copy(isRegularYouTube = true),
            track(13).copy(sourceQuality = "HIGH"),
            second,
            first,
        ))

        assertEquals(listOf(first.videoId, second.videoId, first.videoId), plan.videoIds)
        assertEquals(11, plan.skipped)
    }

    @Test
    fun `export creates a private playlist and appends ordered batches`() = runBlocking {
        val writes = FakeWrites()
        val plan = writes.plan(103)

        val result = writes.export(" Mix ", plan)

        assertEquals(DevicePlaylistExport.Outcome("newPlaylist", 103, true), result)
        assertEquals(listOf(Creation("Mix", PlaylistPrivacy.PRIVATE, plan.videoIds.take(50))), writes.creates)
        assertEquals(listOf(
            "newPlaylist" to plan.videoIds.subList(50, 100),
            "newPlaylist" to plan.videoIds.subList(100, 103),
        ), writes.adds)
    }

    @Test
    fun `empty plans blank titles and signed out sessions never write`() = runBlocking {
        val writes = FakeWrites()
        val none = DevicePlaylistExport.Outcome(null, 0, false)

        assertEquals(none, writes.export("Mix", writes.plan(0)))
        assertEquals(none, writes.export("  ", writes.plan(1)))
        writes.generation = null
        assertEquals(none, writes.export("Mix", writes.plan(1)))
        assertTrue(writes.creates.isEmpty())
        assertTrue(writes.adds.isEmpty())
    }

    @Test
    fun `an unconfirmed create does not append or retry`() = runBlocking {
        val writes = FakeWrites(createResult = Result.failure(IllegalStateException("no response")))

        val result = writes.export("Mix", writes.plan(51))

        assertEquals(DevicePlaylistExport.Outcome(null, 0, false), result)
        assertEquals(1, writes.creates.size)
        assertTrue(writes.adds.isEmpty())
    }

    @Test
    fun `failed append stops at the last confirmed batch without replay`() = runBlocking {
        val writes = FakeWrites(append = { attempt ->
            if (attempt == 2) Result.failure(IllegalStateException("no response")) else Result.success(emptyMap())
        })
        val plan = writes.plan(151)

        val result = writes.export("Mix", plan)

        assertEquals(DevicePlaylistExport.Outcome("newPlaylist", 100, false), result)
        assertEquals(1, writes.creates.size)
        assertEquals(listOf(plan.videoIds.subList(50, 100), plan.videoIds.subList(100, 150)), writes.adds.map { it.second })
    }

    @Test
    fun `a session change after preview rejects the plan before preparing any write`() = runBlocking {
        val writes = FakeWrites(beforeBegin = { error("stale plan must not begin") })
        val plan = writes.plan(1)
        writes.generation = Any()

        assertEquals(DevicePlaylistExport.Outcome(null, 0, false), writes.export("Mix", plan))
        assertTrue(writes.creates.isEmpty())
        assertTrue(writes.adds.isEmpty())
    }

    @Test
    fun `session change during write preparation cannot bind the plan to the new session`() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val writes = FakeWrites(beforeBegin = { finish.await() })
        val plan = writes.plan(1)

        val exporting = async(start = CoroutineStart.UNDISPATCHED) { writes.export("Mix", plan) }
        writes.generation = Any()
        finish.complete(Unit)

        assertEquals(DevicePlaylistExport.Outcome(null, 0, false), exporting.await())
        assertTrue(writes.creates.isEmpty())
        assertTrue(writes.adds.isEmpty())
    }

    @Test
    fun `account change during an append preserves confirmed writes but prevents another batch`() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val writes = FakeWrites(append = {
            finish.await()
            Result.success(emptyMap())
        })

        val exporting = async(start = CoroutineStart.UNDISPATCHED) { writes.export("Mix", writes.plan(101)) }
        assertEquals(1, writes.adds.size)
        writes.generation = Any()
        finish.complete(Unit)

        assertEquals(DevicePlaylistExport.Outcome("newPlaylist", 100, false), exporting.await())
        assertEquals(1, writes.adds.size)
    }

    private data class Creation(val title: String, val privacy: PlaylistPrivacy, val ids: List<String>)

    private class FakeWrites(
        private val createResult: Result<String> = Result.success("newPlaylist"),
        private val append: suspend (Int) -> Result<Map<String, String>> = { Result.success(emptyMap()) },
        private val beforeBegin: suspend () -> Unit = {},
    ) {
        var generation: Any? = Any()
        val creates = mutableListOf<Creation>()
        val adds = mutableListOf<Pair<String, List<String>>>()

        fun plan(count: Int) = DevicePlaylistExport.plan(List(count, ::track), generation)

        suspend fun export(title: String, plan: DevicePlaylistExport.Plan) = DevicePlaylistExport.export(
            title, plan,
            currentGeneration = { generation },
            begin = {
                beforeBegin()
                generation?.let { expected -> { generation === expected } }
            },
            create = { name, privacy, ids, isCurrent ->
                assertTrue(isCurrent())
                creates += Creation(name, privacy, ids)
                createResult
            },
            add = { id, ids, isCurrent ->
                assertTrue(isCurrent())
                adds += id to ids
                append(adds.size)
            },
        )
    }

    private companion object {
        fun track(index: Int) = Song(
            videoId = "Exp${index.toString().padStart(8, '0')}",
            title = "Song $index",
            artist = "Artist",
            thumbnailUrl = null,
            partyCatalogueStatus = PartyCatalogueStatus.PUBLIC,
        )
    }
}
