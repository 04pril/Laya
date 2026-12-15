package com.music.laya.playback

import androidx.media3.common.Player
import com.music.laya.data.model.Song
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalControllerPolicyTest {

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(colonHex: String) = colonHex.split(':').map { it.toInt(16).toByte() }.toByteArray()

    // Android Auto's prod release key, from UAMP's allowed_media_browser_callers.xml.
    private val androidAutoReleaseKey =
        hex("fd:b0:0c:43:db:de:8b:51:cb:31:2a:a8:1d:3b:5f:a1:77:13:ad:b9:4b:28:f5:98:d7:7f:8e:b8:9d:ac:ee:df")

    private val gearhead = "com.google.android.projection.gearhead"
    private val attackerUid = 10_234

    private fun access(isVerifiedCar: Boolean = false, isSelf: Boolean = false) = ExternalControllerPolicy.hasFullAccess(
        ExternalControllerPolicy.ControllerFacts(
            isSelf = isSelf,
            isVerifiedCar = isVerifiedCar,
            isPlatformUid = false,
            holdsMediaContentControl = false,
        ),
    )

    private fun car(boundToUid: Boolean = true, isSystemApp: Boolean = false, signers: List<ByteArray> = emptyList()) =
        ExternalControllerPolicy.isVerifiedCarController(
            claimsCarPackage = true,
            packageBoundToUid = boundToUid,
            isSystemApp = isSystemApp,
            signerDigests = signers,
        )

    @Test
    fun `a sideloaded app named like Android Auto does not get full access`() {
        assertFalse(access(isVerifiedCar = car(signers = listOf(sha256("attacker certificate".toByteArray())))))
    }

    @Test
    fun `naming Android Auto from another uid is denied even with genuine Android Auto installed`() {
        val bound = ExternalControllerPolicy.packageBelongsToUid(
            uid = attackerUid,
            packageName = gearhead,
            packagesForUid = listOf("com.attacker.remote"),
        )
        assertFalse(bound)
        assertFalse(access(isVerifiedCar = car(boundToUid = bound, isSystemApp = true, signers = listOf(androidAutoReleaseKey))))
    }

    @Test
    fun `a controller with an unknown uid owns no package`() {
        assertFalse(ExternalControllerPolicy.packageBelongsToUid(-1, gearhead, listOf(gearhead)))
    }

    @Test
    fun `naming this app's package from another uid is not this app`() {
        assertFalse(access(isSelf = ExternalControllerPolicy.isSelf(controllerUid = attackerUid, ownUid = 10_111)))
        assertTrue(access(isSelf = ExternalControllerPolicy.isSelf(controllerUid = 10_111, ownUid = 10_111)))
    }

    @Test
    fun `an app uid is not a platform uid`() {
        assertFalse(ExternalControllerPolicy.isPlatformUid(attackerUid))
        assertTrue(ExternalControllerPolicy.isPlatformUid(1002))
    }

    @Test
    fun `a car package name with no readable signer is not trusted`() {
        assertFalse(car())
    }

    @Test
    fun `a package co-signed by Android Auto and another key is not trusted`() {
        assertFalse(car(signers = listOf(androidAutoReleaseKey, sha256("other".toByteArray()))))
    }

    @Test
    fun `genuine Android Auto keeps full access whether preinstalled or Play-installed`() {
        val bound = ExternalControllerPolicy.packageBelongsToUid(10_077, gearhead, listOf(gearhead))
        assertTrue(access(isVerifiedCar = car(boundToUid = bound, isSystemApp = true)))
        assertTrue(access(isVerifiedCar = car(boundToUid = bound, signers = listOf(androidAutoReleaseKey))))
    }

    @Test
    fun `a system app that is not a car controller gains nothing from the car check`() {
        assertFalse(
            ExternalControllerPolicy.isVerifiedCarController(
                claimsCarPackage = false,
                packageBoundToUid = true,
                isSystemApp = true,
                signerDigests = listOf(androidAutoReleaseKey),
            ),
        )
    }

    @Test
    fun `an app the listener installed is refused while trusted ones are served`() {
        assertFalse(ExternalControllerPolicy.acceptsConnection(trusted = false, isPreinstalled = false, hasNotificationAccess = false))
        assertTrue(ExternalControllerPolicy.acceptsConnection(trusted = true, isPreinstalled = false, hasNotificationAccess = false))
    }

    @Test
    fun `a preinstalled routine or assistant without full access can still connect to start playback`() {
        // #106: Bixby Routines starting playback on a car's Bluetooth connection.
        assertTrue(ExternalControllerPolicy.acceptsConnection(trusted = false, isPreinstalled = true, hasNotificationAccess = false))
        assertTrue(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_PLAY_PAUSE))
    }

    @Test
    fun `an installed watch plugin the listener granted notification access can control playback`() {
        // #107: com.samsung.wearable.watch7plugin, installed from Galaxy Store, was refused.
        assertTrue(ExternalControllerPolicy.acceptsConnection(trusted = false, isPreinstalled = false, hasNotificationAccess = true))
        assertTrue(ExternalControllerPolicy.servesSession(trusted = false, isPreinstalled = false, hasNotificationAccess = true, callerUid = 10_686))
    }

    @Test
    fun `notification access is read from the caller's own packages, and from the reported name only when they are hidden`() {
        val plugin = "com.samsung.wearable.watch7plugin"
        val listeners = setOf(plugin)
        assertTrue(ExternalControllerPolicy.hasNotificationAccess(listOf(plugin), plugin, listeners))
        // A visible caller claiming the plugin's name is judged by the packages its uid owns.
        assertFalse(ExternalControllerPolicy.hasNotificationAccess(listOf("com.attacker.remote"), plugin, listeners))
        // A listener whose service is not exported stays hidden from the package manager.
        assertTrue(ExternalControllerPolicy.hasNotificationAccess(emptyList(), plugin, listeners))
        assertFalse(ExternalControllerPolicy.hasNotificationAccess(emptyList(), "com.attacker.remote", listeners))
        // Access the listener revoked.
        assertFalse(ExternalControllerPolicy.hasNotificationAccess(listOf(plugin), plugin, emptySet()))
    }

    @Test
    fun `binding the service with the app closed gets a preinstalled routine through to the connection check`() {
        // #106: with no live session, a routine has to bind the service first.
        assertTrue(ExternalControllerPolicy.servesSession(trusted = false, isPreinstalled = true, hasNotificationAccess = false, callerUid = 10_050))
        // A legacy MediaBrowserCompat bind only names the caller later, in the connection check.
        assertTrue(ExternalControllerPolicy.servesSession(trusted = false, isPreinstalled = false, hasNotificationAccess = false, callerUid = -1))
        assertFalse(ExternalControllerPolicy.servesSession(trusted = false, isPreinstalled = false, hasNotificationAccess = false, callerUid = attackerUid))
        assertTrue(ExternalControllerPolicy.servesSession(trusted = true, isPreinstalled = false, hasNotificationAccess = false, callerUid = 10_077))
    }

    @Test
    fun `an outside controller's all-filtered request never replaces the queue`() {
        assertFalse(ExternalControllerPolicy.mayReplaceQueue(trusted = false, resolvedCount = 0))
        assertTrue(ExternalControllerPolicy.mayReplaceQueue(trusted = false, resolvedCount = 1))
        assertTrue(ExternalControllerPolicy.mayReplaceQueue(trusted = true, resolvedCount = 0))
    }

    @Test
    fun `an untrusted controller cannot read the current item or its metadata but keeps transport`() {
        assertFalse(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_GET_CURRENT_MEDIA_ITEM))
        assertFalse(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_GET_METADATA))
        assertFalse(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_GET_TIMELINE))
        assertTrue(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_PLAY_PAUSE))
        assertTrue(ExternalControllerPolicy.untrustedMayUse(Player.COMMAND_SEEK_TO_NEXT))
    }

    @Test
    fun `exported metadata extras never carry a local track's path or uri`() {
        val localUri = "content://media/external/audio/media/42"
        val localPath = "/storage/emulated/0/Music/Secret Album/01 Track.flac"
        val song = Song(
            videoId = "dQw4w9WgXcQ",
            title = "Track",
            artist = "Artist",
            thumbnailUrl = null,
            localUri = localUri,
            localPath = localPath,
        )

        val exported = song.exportedMetadataExtras(isLocal = true)

        val strings = exported.mapNotNull { it.second as? String }
        assertTrue(strings.none { it == localUri || it == localPath || it.startsWith("file://") || it.startsWith("/") })
        assertEquals(true, exported.toMap()[EXTRA_IS_LOCAL])
    }

    @Test
    fun `the local address stays readable inside the app`() {
        val item = Any()
        LocalMediaSources.record(item, "local-test-id", LocalMediaSources.Source("content://media/external/audio/media/7", "/sdcard/Music/a.flac"))
        assertEquals("content://media/external/audio/media/7", LocalMediaSources.source(item, "local-test-id")?.uri)
        assertEquals("/sdcard/Music/a.flac", LocalMediaSources.source(null, "local-test-id")?.path)
    }

    @Test
    fun `building the same track again without a path keeps the queued item's path`() {
        val queued = Any()
        val uri = "content://media/external/audio/media/8"
        LocalMediaSources.record(queued, "merge-test-id", LocalMediaSources.Source(uri, "/sdcard/Music/b.m4a"))
        LocalMediaSources.record(Any(), "merge-test-id", LocalMediaSources.Source(uri, null))

        assertEquals("/sdcard/Music/b.m4a", LocalMediaSources.source(queued, "merge-test-id")?.path)
        assertEquals("/sdcard/Music/b.m4a", LocalMediaSources.source(null, "merge-test-id")?.path)
    }

    private data class EqualMediaKey(val id: String)

    @Test
    fun `rebuilding an equal item without a path keeps the queued item's path`() {
        val queued = EqualMediaKey("equal-merge-id")
        val rebuilt = EqualMediaKey("equal-merge-id")
        val uri = "content://media/external/audio/media/8"
        LocalMediaSources.record(queued, "equal-merge-id", LocalMediaSources.Source(uri, "/sdcard/Music/b.flac"))
        LocalMediaSources.record(rebuilt, "equal-merge-id", LocalMediaSources.Source(uri, null))

        assertEquals("/sdcard/Music/b.flac", LocalMediaSources.source(queued, "equal-merge-id")?.path)
        assertEquals("/sdcard/Music/b.flac", LocalMediaSources.source(rebuilt, "equal-merge-id")?.path)
        assertEquals("/sdcard/Music/b.flac", LocalMediaSources.source(null, "equal-merge-id")?.path)
    }

    @Test
    fun `browsing past the cache's capacity keeps a queued item's address`() {
        val queued = Any()
        LocalMediaSources.record(queued, "pinned-test-id", LocalMediaSources.Source("content://media/external/audio/media/9", "/sdcard/Music/c.flac"))
        repeat(LocalMediaSources.CAPACITY + 50) {
            LocalMediaSources.record(Any(), "browsed-$it", LocalMediaSources.Source("content://media/external/audio/media/x$it", null))
        }

        assertEquals("/sdcard/Music/c.flac", LocalMediaSources.source(queued, "pinned-test-id")?.path)
    }

    @Test
    fun `a cover stored as a file is published without its path and loads back in the app`() {
        val cover = "file:///data/user/0/com.music.laya/files/artwork/Secret%20Album.jpg"

        val exported = LocalMediaSources.exportedArtwork(cover)!!

        assertFalse(exported.contains("file:"))
        assertFalse(exported.contains("/data/"))
        assertFalse(exported.contains("Secret"))
        assertEquals(cover, LocalMediaSources.localArtwork(null, exported))
    }

    @Test
    fun `a MediaStore content cover is also published as an opaque stand-in and loads back in the app`() {
        val cover = "content://media/external/audio/albumart/42"

        val exported = LocalMediaSources.exportedArtwork(cover)!!

        assertFalse(exported.contains("content:"))
        assertFalse(exported.contains("albumart"))
        assertEquals(cover, LocalMediaSources.localArtwork(null, exported))
    }

    @Test
    fun `remote covers are published as they are`() {
        val remote = "https://lh3.googleusercontent.com/abc=w544-h544"
        assertEquals(remote, LocalMediaSources.exportedArtwork(remote))
        assertEquals(remote, LocalMediaSources.localArtwork(null, remote))
    }
}
