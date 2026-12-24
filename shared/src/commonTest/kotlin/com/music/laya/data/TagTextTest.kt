package com.music.laya.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TagTextTest {
    private val source = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    private val lyricLink = "see youtu.be/AAAAAAAAAAA for the video"

    private fun of(bytes: ByteArray) = TagText.of(
        TagText.Source(bytes.size.toLong()) { offset, length ->
            bytes.copyOfRange(offset.toInt().coerceAtMost(bytes.size), (offset + length).toInt().coerceAtMost(bytes.size))
        },
    )

    private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun latin(s: String) = ByteArray(s.length) { s[it].code.toByte() }

    private fun id3Frame(id: String, payload: ByteArray) = latin(id) + be32(payload.size) + byteArrayOf(0, 0) + payload

    private fun mp3(): ByteArray {
        val frames = id3Frame("TIT2", byteArrayOf(3) + "Song".encodeToByteArray()) +
            id3Frame("USLT", byteArrayOf(3) + latin("eng") + byteArrayOf(0) + lyricLink.encodeToByteArray()) +
            id3Frame("TXXX", byteArrayOf(3) + "LYRICS\u0000$lyricLink".encodeToByteArray()) +
            id3Frame("COMM", byteArrayOf(3) + latin("eng") + byteArrayOf(0) + source.encodeToByteArray()) +
            ByteArray(32)
        val size = frames.size
        val syncsafe = byteArrayOf((size shr 21 and 0x7F).toByte(), (size shr 14 and 0x7F).toByte(), (size shr 7 and 0x7F).toByte(), (size and 0x7F).toByte())
        return latin("ID3") + byteArrayOf(3, 0, 0) + syncsafe + frames + ByteArray(256)
    }

    private fun comments(): ByteArray {
        val fields = listOf("TITLE=Song", "LYRICS=$lyricLink", "PURL=$source").map { it.encodeToByteArray() }
        val vendor = "test".encodeToByteArray()
        return le32(vendor.size) + vendor + le32(fields.size) + fields.fold(ByteArray(0)) { acc, f -> acc + le32(f.size) + f }
    }

    private fun flac(): ByteArray {
        val comment = comments()
        val streamInfo = ByteArray(34)
        fun header(type: Int, last: Boolean, length: Int) =
            byteArrayOf(((if (last) 0x80 else 0) or type).toByte(), (length shr 16).toByte(), (length shr 8).toByte(), length.toByte())
        return latin("fLaC") + header(0, false, 34) + streamInfo + header(4, true, comment.size) + comment + ByteArray(64)
    }

    private fun box(type: String, body: ByteArray) = be32(8 + body.size) + latin(type) + body
    private fun data(text: String) = box("data", be32(1) + be32(0) + text.encodeToByteArray())

    private fun m4a(): ByteArray {
        val ilst = box("ilst", box("\u00A9nam", data("Song")) + box("\u00A9lyr", data(lyricLink)) +
            box("----", box("name", be32(0) + latin("LYRICS")) + data(lyricLink)) + box("\u00A9cmt", data(source)))
        val moov = box("moov", box("udta", box("meta", ByteArray(4) + ilst)))
        return box("ftyp", latin("M4A ") + ByteArray(4)) + box("mdat", ByteArray(4096)) + moov
    }

    @Test
    fun mp3CommentIsReadAndLyricsAreNot() = check(of(mp3()))

    @Test
    fun flacCommentIsReadAndLyricsAreNot() = check(of(flac()))

    @Test
    fun m4aCommentIsReadAndLyricsAreNot() = check(of(m4a()))

    @Test
    fun mp4StopsRetainingTextAcrossRepeatedItems() {
        val text = "x".repeat(32 * 1024)
        val item = box("\u00A9cmt", data(text) + data(text))
        val ilst = box("ilst", item + item + item + item + item + box("\u00A9nam", data("past budget")))
        val moov = box("moov", box("udta", box("meta", ByteArray(4) + ilst)))
        val texts = of(box("ftyp", latin("M4A ") + ByteArray(4)) + moov)
        assertEquals(List(8) { text }, texts)
    }

    @Test
    fun mp4BoundsTheNumberOfShortFields() {
        val field = data("x")
        val item = box("\u00A9cmt", ByteArray(field.size * 512) { field[it % field.size] })
        val ilst = box("ilst", item + item + item)
        val moov = box("moov", box("udta", box("meta", ByteArray(4) + ilst)))
        val texts = of(box("ftyp", latin("M4A ") + ByteArray(4)) + moov)
        assertEquals(List(1024) { "x" }, texts)
    }

    @Test
    fun oggCommentIsReadAfterAnotherPacketInItsPage() {
        val header = latin("OggS") + ByteArray(22) + byteArrayOf(2)
        val id = latin("OpusHead")
        val tags = latin("OpusTags") + comments()
        check(of(header + byteArrayOf(id.size.toByte(), tags.size.toByte()) + id + tags))
    }

    private fun check(texts: List<String>) {
        assertTrue(texts.any { source in it }, "source link found in $texts")
        assertTrue(texts.none { "AAAAAAAAAAA" in it }, "lyrics left out of $texts")
        assertEquals("dQw4w9WgXcQ", youtubeIdIn(texts))
    }

    @Test
    fun anUnknownFileReadsAsNothing() = assertEquals(emptyList(), of(ByteArray(64) { 7 }))
}
