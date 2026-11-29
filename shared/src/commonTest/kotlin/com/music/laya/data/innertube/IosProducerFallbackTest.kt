package com.music.laya.data.innertube

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosProducerFallbackTest {
    // Shape of a real IOS_PRODUCER answer for a made-for-kids video (OWPQlTzZa_I), URLs shortened.
    private val kidsAnswer = """
        {"playabilityStatus":{"status":"OK"},
         "streamingData":{
           "serverAbrStreamingUrl":"https://rr1---sn.googlevideo.com/videoplayback?sabr=1",
           "adaptiveFormats":[
             {"itag":160,"url":"https://rr1---sn.googlevideo.com/videoplayback?itag=160&c=IOS_PRODUCER","mimeType":"video/mp4; codecs=\"avc1.4d400c\"","bitrate":100000},
             {"itag":139,"url":"https://rr1---sn.googlevideo.com/videoplayback?itag=139&c=IOS_PRODUCER","mimeType":"audio/mp4; codecs=\"mp4a.40.5\"","bitrate":49959,"contentLength":"1234567"},
             {"itag":140,"url":"https://rr1---sn.googlevideo.com/videoplayback?itag=140&c=IOS_PRODUCER","mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":130460,"contentLength":"3456789"},
             {"itag":251,"signatureCipher":"s=abc&url=https%3A%2F%2Fexample","mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000}
           ]},
         "playerConfig":{"audioConfig":{"loudnessDb":6.07}}}
    """.trimIndent()

    private fun read(json: String) = IosProducerFallback.read(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun readsDirectAudioFormatsOnly() {
        val answer = read(kidsAnswer)
        assertEquals("OK", answer.status)
        // The video format and the ciphered Opus are left out: no player script on this path.
        assertEquals(listOf(139, 140), answer.formats.map { it.itag })
        assertEquals(3456789L, answer.formats.last().contentLength)
        assertEquals(6.07, answer.loudnessDb)
    }

    @Test
    fun picksTheBestFormatUnderTheCeilingElseTheCheapest() {
        val formats = read(kidsAnswer).formats
        assertEquals(140, IosProducerFallback.pick(formats, Int.MAX_VALUE, requireM4a = true)?.itag)
        assertEquals(139, IosProducerFallback.pick(formats, 64, requireM4a = true)?.itag)
        // Nothing at or under the ceiling: the cheapest rather than nothing.
        assertEquals(139, IosProducerFallback.pick(formats, 8, requireM4a = false)?.itag)
    }

    @Test
    fun anUnplayableAnswerHasNoFormats() {
        val answer = read("""{"playabilityStatus":{"status":"UNPLAYABLE","reason":"This video is not available"}}""")
        assertEquals("UNPLAYABLE", answer.status)
        assertEquals("This video is not available", answer.reason)
        assertTrue(answer.formats.isEmpty())
        assertNull(IosProducerFallback.pick(answer.formats, Int.MAX_VALUE, requireM4a = true))
    }

    @Test
    fun itsUrlsAreFetchedAsTheStudioAppNotAsTheYouTubeApp() {
        val url = "https://rr1---sn.googlevideo.com/videoplayback?itag=140&c=IOS_PRODUCER&cver=0.147.945"
        val client = PlayerClient.forStreamUrl(url)
        assertEquals("IOS_PRODUCER", client.clientName)
        assertEquals(IosProducerFallback.USER_AGENT, client.mediaHeaders()["User-Agent"])
        // The YouTube app's URLs keep their own identity.
        assertEquals("IOS", PlayerClient.forStreamUrl("https://rr1---sn.googlevideo.com/videoplayback?c=IOS&cver=21.29.1").clientName)
    }
}
