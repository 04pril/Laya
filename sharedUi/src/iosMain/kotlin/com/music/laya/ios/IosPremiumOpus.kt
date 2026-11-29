@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.music.laya.ios

import com.music.laya.data.NerdStats
import com.music.laya.data.TrackLog
import com.music.laya.data.innertube.InnerTubeXResolver
import com.music.laya.data.innertube.Innertube
import com.music.laya.data.innertube.PlayerClient
import com.music.laya.data.innertube.StreamResolver
import com.music.laya.data.settings.AppSettings
import com.music.laya.data.settings.AudioQuality
import com.music.laya.platform.NetHttp
import io.ktor.http.Url
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.coroutines.resume

/** Bounded, opt-in file preparation while the iOS player still expects an AVFoundation asset. */
internal object IosPremiumOpus {
    private const val MAX_BYTES = 16L * 1024 * 1024
    private const val PREPARE_MS = 4_000L

    fun isPrepared(url: String) = url.substringAfterLast('/').startsWith("laya-premium-opus-") && url.startsWith("file:")

    suspend fun prepare(videoId: String): Pair<String, Int>? {
        val host = IosNative.host ?: return null
        val account = Innertube.cookie?.takeIf { it.isNotBlank() } ?: return null
        val quality = if (AppSettings.meteredConnection.value == true) AppSettings.audioQualityCellular.value
            else AppSettings.audioQualityWifi.value
        if (!AppSettings.youtubePremiumAudio.value || IosCast.active || quality !in setOf(AudioQuality.HIGH, AudioQuality.LOSSLESS)) return null
        val prepared = try {
            withTimeoutOrNull(PREPARE_MS) {
                val stream = InnerTubeXResolver.extract(videoId, Int.MAX_VALUE, premium = true)
                    ?: return@withTimeoutOrNull null
                val url = Url(stream.url)
                val size = url.parameters["clen"]?.toLongOrNull() ?: return@withTimeoutOrNull null
                if (url.parameters["itag"] != "774" || !stream.mimeType.startsWith("audio/webm") ||
                    !stream.mimeType.contains("opus") || size !in 1..MAX_BYTES
                ) return@withTimeoutOrNull null
                val headers = StreamResolver.mediaHeadersFor(stream.url).filterKeys { !it.equals("Range", ignoreCase = true) }
                val data = ByteArray(size.toInt())
                val chunk = PlayerClient.rangeBytesFor(stream.url).coerceAtMost(1024L * 1024)
                var offset = 0L
                while (offset < size) {
                    val end = minOf(offset + chunk, size)
                    val (status, bytes) = NetHttp.readHead(
                        stream.url, headers + ("Range" to "bytes=$offset-${end - 1}"), end - offset + 1, PREPARE_MS,
                    )
                    if (status != 206 || bytes.size.toLong() != end - offset) return@withTimeoutOrNull null
                    bytes.copyInto(data, offset.toInt())
                    offset = end
                }
                if (Innertube.cookie != account) return@withTimeoutOrNull null
                val path = NSTemporaryDirectory() + "laya-premium-opus-input-${NSUUID().UUIDString}.webm"
                val staged = data.usePinned { NSData.create(bytes = it.addressOf(0), length = data.size.toULong()) }
                if (!staged.writeToFile(path, true)) return@withTimeoutOrNull null
                suspendCancellableCoroutine<String?> { waiting ->
                    host.remuxPremiumOpus(path) { result ->
                        if (waiting.isActive) waiting.resume(result)
                        else if (result != null) NSURL.URLWithString(result)?.let {
                            NSFileManager.defaultManager.removeItemAtURL(it, null)
                        }
                    }
                }?.let { it to stream.kbps }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w("Laya", "Premium Opus preparation failed (${e::class.simpleName})", about = videoId)
            null
        }
        if (prepared != null) {
            NerdStats.onStreamPicked(videoId, prepared.second)
            TrackLog.d("Laya", "Premium Opus prepared without transcoding (itag 774)", about = videoId)
        } else {
            TrackLog.d("Laya", "Premium Opus unavailable; trying YouTube AAC", about = videoId)
        }
        return prepared
    }
}
