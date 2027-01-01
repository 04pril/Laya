// The SDK stub's Uri constructor has package visibility. Uri.parse has no JVM implementation.
package android.net

import android.os.Parcel
import com.music.laya.data.canvas.AndroidSpotifyHarvest
import java.net.URI
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidSpotifyHarvestTest {
    @Test
    fun allowsSpotifyHttpsPages() {
        for (url in listOf("https://open.spotify.com/", "https://accounts.spotify.com/login", "https://spotify.com/")) {
            assertTrue(url, AndroidSpotifyHarvest.isAllowedHarvestUrl(HarvestUri(url)))
        }
    }

    @Test
    fun blocksNonHttpsRedirects() {
        for (url in listOf(
            "spotify://track/123",
            "intent://open.spotify.com/track/123#Intent;scheme=spotify;end",
            "http://open.spotify.com/",
        )) {
            assertFalse(url, AndroidSpotifyHarvest.isAllowedHarvestUrl(HarvestUri(url)))
        }
    }

    @Test
    fun blocksLookalikeHosts() {
        for (url in listOf("https://evilspotify.com/", "https://open.spotify.com.evil.com/")) {
            assertFalse(url, AndroidSpotifyHarvest.isAllowedHarvestUrl(HarvestUri(url)))
        }
    }

    @Test
    fun blocksMissingUrl() {
        assertFalse(AndroidSpotifyHarvest.isAllowedHarvestUrl(null))
    }
}

private class HarvestUri(url: String) : Uri() {
    private val parsed = URI.create(url)

    override fun getScheme(): String? = parsed.scheme
    override fun getHost(): String? = parsed.host
    override fun toString(): String = parsed.toString()

    override fun buildUpon(): Builder = unused()
    override fun getAuthority(): String = unused()
    override fun getEncodedAuthority(): String = unused()
    override fun getEncodedFragment(): String = unused()
    override fun getEncodedPath(): String = unused()
    override fun getEncodedQuery(): String = unused()
    override fun getEncodedSchemeSpecificPart(): String = unused()
    override fun getEncodedUserInfo(): String = unused()
    override fun getFragment(): String = unused()
    override fun getLastPathSegment(): String = unused()
    override fun getPath(): String = unused()
    override fun getPathSegments(): List<String> = unused()
    override fun getPort(): Int = unused()
    override fun getQuery(): String = unused()
    override fun getSchemeSpecificPart(): String = unused()
    override fun getUserInfo(): String = unused()
    override fun isHierarchical(): Boolean = unused()
    override fun isRelative(): Boolean = unused()
    override fun describeContents(): Int = unused()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = unused()

    private fun unused(): Nothing = error("Only scheme and host are provided by this fixture")
}
