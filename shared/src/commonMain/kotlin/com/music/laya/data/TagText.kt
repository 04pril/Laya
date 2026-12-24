package com.music.laya.data

object TagText {
    class Source(val size: Long, val read: (offset: Long, length: Int) -> ByteArray)

    private const val MAX_WALK_BYTES = 16 * 1024 * 1024
    private const val MAX_FIELD_BYTES = 64 * 1024
    private const val MAX_TEXT_CHARS = 256 * 1024
    private const val MAX_TEXTS = 1024

    fun of(source: Source): List<String> = runCatching {
        val magic = source.read(0, 12)
        if (magic.size < 12) return emptyList()
        val texts = TextBudget()
        when {
            magic.startsWith("ID3") -> id3(source, magic, texts)
            magic.startsWith("fLaC") -> flac(source, texts)
            magic.copyOfRange(4, 8).startsWith("ftyp") -> mp4(source, texts)
            magic.startsWith("OggS") -> ogg(source, texts)
        }
        if (!texts.full) id3v1(source)?.let(texts::add)
        texts.values
    }.getOrDefault(emptyList())

    private class TextBudget {
        val values = mutableListOf<String>()
        private var remaining = MAX_TEXT_CHARS
        val full: Boolean get() = remaining == 0 || values.size == MAX_TEXTS

        fun add(text: String) {
            if (full || text.isBlank()) return
            // Truncating a tag could turn part of a URL into a different valid link.
            if (text.length > remaining) {
                remaining = 0
                return
            }
            values += text
            remaining -= text.length
        }
    }

    private fun ByteArray.startsWith(text: String) =
        size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }

    private fun latin1(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): String =
        buildString(to - from) { for (i in from until to) append((bytes[i].toInt() and 0xFF).toChar()) }

    private fun id3(source: Source, magic: ByteArray, texts: TextBudget) {
        val version = magic[3].toInt() and 0xFF
        if (version !in 2..4) return
        val unsync = magic[5].toInt() and 0x80 != 0
        val tagSize = syncsafe(magic, 6)
        if (tagSize <= 0 || tagSize > MAX_WALK_BYTES) return
        val tag = source.read(10, tagSize)
        val idLen = if (version == 2) 3 else 4
        val headLen = if (version == 2) 6 else 10
        var pos = 0
        if (version > 2 && magic[5].toInt() and 0x40 != 0 && tag.size >= 4) {
            val declared = if (version == 4) syncsafe(tag, 0) else u32(tag, 0)
            pos = listOf(declared, declared + 4, 6, 10).firstOrNull { at ->
                at in 0..tag.size - idLen && latin1(tag, at, at + idLen).all { it.isLetterOrDigit() }
            } ?: return
        }
        while (!texts.full && pos + headLen <= tag.size) {
            val id = latin1(tag, pos, pos + idLen)
            if (!id.all { it.isUpperCase() || it.isDigit() }) break
            val size = when (version) {
                2 -> u24(tag, pos + 3)
                4 -> syncsafe(tag, pos + 4)
                else -> u32(tag, pos + 4)
            }
            if (size <= 0 || size > tag.size - pos - headLen) break
            val flags = if (version == 2) 0 else tag[pos + 9].toInt() and 0xFF
            val start = pos + headLen
            pos = start + size
            val packed = if (version == 4) flags and 0x0C != 0 else flags and 0xC0 != 0
            if (packed || size > MAX_FIELD_BYTES) continue
            var payload = tag.copyOfRange(start, pos)
            if (unsync || (version == 4 && flags and 0x02 != 0)) payload = deunsync(payload)
            if (version == 4 && flags and 0x01 != 0) payload = payload.copyOfRange(minOf(4, payload.size), payload.size)
            frameText(id, payload, version)?.let(texts::add)
        }
    }

    private fun frameText(id: String, payload: ByteArray, version: Int): String? {
        if (payload.isEmpty()) return null
        val lyrics = if (version == 2) id == "ULT" || id == "SLT" else id == "USLT" || id == "SYLT"
        if (lyrics) return null
        val comment = if (version == 2) id == "COM" else id == "COMM"
        val userUrl = if (version == 2) id == "WXX" else id == "WXXX"
        val userText = if (version == 2) id == "TXX" else id == "TXXX"
        if ((comment || userUrl || userText) &&
            decode(payload[0], payload, if (comment) 4 else 1).substringBefore('\u0000').isLyricsTag()
        ) return null
        return when {
            comment -> if (payload.size > 4) decode(payload[0], payload, 4) else null
            userUrl -> decode(payload[0], payload, 1) + " " + latin1(payload, 1)
            id.startsWith("W") -> latin1(payload)
            id.startsWith("T") -> decode(payload[0], payload, 1)
            else -> null
        }?.replace('\u0000', ' ')
    }

    private fun String.isLyricsTag() = contains("lyric", ignoreCase = true)

    private fun decode(encoding: Byte, bytes: ByteArray, from: Int): String {
        if (from >= bytes.size) return ""
        val body = bytes.copyOfRange(from, bytes.size)
        return when (encoding.toInt()) {
            1 -> utf16(body, bigEndian = !(body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0xFE.toByte()))
            2 -> utf16(body, bigEndian = true)
            3 -> body.decodeToString()
            else -> latin1(body)
        }
    }

    private fun utf16(bytes: ByteArray, bigEndian: Boolean): String = buildString {
        var i = 0
        while (i + 1 < bytes.size) {
            val a = bytes[i].toInt() and 0xFF
            val b = bytes[i + 1].toInt() and 0xFF
            val c = if (bigEndian) (a shl 8) or b else (b shl 8) or a
            if (c != 0xFEFF) append(c.toChar())
            i += 2
        }
    }

    private fun deunsync(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size)
        var w = 0
        var r = 0
        while (r < bytes.size) {
            out[w++] = bytes[r]
            if (bytes[r] == 0xFF.toByte() && r + 1 < bytes.size && bytes[r + 1] == 0.toByte()) r++
            r++
        }
        return out.copyOf(w)
    }

    private fun id3v1(source: Source): String? {
        if (source.size < 128) return null
        val tail = source.read(source.size - 128, 128)
        if (tail.size < 128 || !tail.startsWith("TAG")) return null
        return latin1(tail, 97, 127).trimEnd('\u0000', ' ')
    }

    private fun flac(source: Source, texts: TextBudget) {
        var at = 4L
        while (at < minOf(source.size, MAX_WALK_BYTES.toLong())) {
            val head = source.read(at, 4)
            if (head.size < 4) return
            val last = head[0].toInt() and 0x80 != 0
            val type = head[0].toInt() and 0x7F
            val length = u24(head, 1)
            if (type == 4) return vorbisComments(source.read(at + 4, minOf(length, MAX_WALK_BYTES)), 0, texts)
            if (last) return
            at += 4 + length
        }
    }

    private fun ogg(source: Source, texts: TextBudget) {
        var at = 0L
        var packet = ByteArray(0)
        var pages = 0
        while (pages++ < 64 && at < MAX_WALK_BYTES) {
            val head = source.read(at, 27)
            if (head.size < 27 || !head.startsWith("OggS")) return
            val continued = head[5].toInt() and 0x01 != 0
            val count = head[26].toInt() and 0xFF
            val table = source.read(at + 27, count)
            if (table.size < count) return
            val bodyLen = table.sumOf { it.toInt() and 0xFF }
            val body = source.read(at + 27 + count, bodyLen)
            if (body.size < bodyLen) return
            if (!continued) packet = ByteArray(0)
            var start = 0
            var end = 0
            for (lace in table) {
                val length = lace.toInt() and 0xFF
                end += length
                if (length == 255) continue
                // Each page can end multiple packets, including both the header and comment.
                val complete = packet + body.copyOfRange(start, end)
                if (complete.size > 7 && complete[0] == 0x03.toByte() && latin1(complete, 1, 7) == "vorbis") {
                    return vorbisComments(complete, 7, texts)
                }
                if (complete.size > 8 && latin1(complete, 0, 8) == "OpusTags") return vorbisComments(complete, 8, texts)
                packet = ByteArray(0)
                start = end
            }
            packet += body.copyOfRange(start, body.size)
            at += 27 + count + bodyLen
        }
    }

    private fun vorbisComments(block: ByteArray, start: Int, texts: TextBudget) {
        var pos = start
        fun u32le(): Int {
            if (pos + 4 > block.size) return -1
            val v = (block[pos].toInt() and 0xFF) or ((block[pos + 1].toInt() and 0xFF) shl 8) or
                ((block[pos + 2].toInt() and 0xFF) shl 16) or ((block[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        val vendor = u32le()
        if (vendor < 0 || vendor > block.size - pos) return
        pos += vendor
        val count = u32le()
        repeat(count.coerceIn(0, 4096)) {
            if (texts.full) return
            val length = u32le()
            if (length < 0 || length > block.size - pos) return
            if (length <= MAX_FIELD_BYTES) {
                val field = block.decodeToString(pos, pos + length)
                val key = field.substringBefore('=')
                if (!key.isLyricsTag() && !key.equals("METADATA_BLOCK_PICTURE", ignoreCase = true)) {
                    texts.add(field.substringAfter('='))
                }
            }
            pos += length
        }
    }

    private class Box(val type: String, val start: Long, val end: Long)

    private fun boxes(source: Source, from: Long, until: Long): List<Box> {
        val found = mutableListOf<Box>()
        var at = from
        while (at <= until - 8 && found.size < 512) {
            val head = source.read(at, 16)
            if (head.size < 8) break
            var size = u32(head, 0).toLong() and 0xFFFFFFFFL
            var headerLen = 8L
            if (size == 1L && head.size >= 16) {
                size = u64(head, 8)
                headerLen = 16
            } else if (size == 0L) {
                size = until - at
            }
            if (size < headerLen || size > until - at) break
            found += Box(latin1(head, 4, 8), at + headerLen, at + size)
            at += size
        }
        return found
    }

    private fun mp4(source: Source, texts: TextBudget) {
        fun child(parent: Box?, type: String, skip: Long = 0) =
            parent?.let { boxes(source, it.start + skip, it.end).firstOrNull { b -> b.type == type } }
        fun body(box: Box): ByteArray {
            val length = box.end - box.start
            return if (length in 1..MAX_FIELD_BYTES.toLong()) source.read(box.start, length.toInt()) else ByteArray(0)
        }
        // Follow only moov/udta/meta/ilst/item/field; arbitrary nested boxes cannot increase depth.
        val moov = boxes(source, 0, source.size).firstOrNull { it.type == "moov" }
        val ilst = child(child(child(moov, "udta"), "meta"), "ilst", skip = 4) ?: return
        for (item in boxes(source, ilst.start, ilst.end)) {
            if (texts.full) return
            if (item.type == "\u00A9lyr" || item.type == "covr") continue
            val children = boxes(source, item.start, item.end)
            if (item.type == "----" && children.any { field ->
                    field.type == "name" && body(field).let { it.size > 4 && it.decodeToString(4).isLyricsTag() }
                }
            ) continue
            for (data in children) {
                if (texts.full) return
                if (data.type != "data" && data.type != "name") continue
                val bytes = body(data)
                when (data.type) {
                    "data" -> if (bytes.size > 8 && u32(bytes, 0) and 0xFFFFFF == 1) texts.add(bytes.decodeToString(8))
                    "name" -> if (bytes.size > 4) texts.add(bytes.decodeToString(4))
                }
            }
        }
    }

    private fun syncsafe(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0x7F) shl 21) or ((b[at + 1].toInt() and 0x7F) shl 14) or
            ((b[at + 2].toInt() and 0x7F) shl 7) or (b[at + 3].toInt() and 0x7F)

    private fun u24(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 16) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() and 0xFF)

    private fun u32(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    private fun u64(b: ByteArray, at: Int): Long =
        ((u32(b, at).toLong() and 0xFFFFFFFFL) shl 32) or (u32(b, at + 4).toLong() and 0xFFFFFFFFL)
}
