package tonearm

import java.nio.charset.Charset

/** The text of an MP3's tag, and where its cover sits, so the cover needn't be downloaded to read the rest. */
class Mp3Tags(
    val title: String?, val artist: String?, val album: String?, val albumArtist: String?, val genre: String?,
    val year: Int, val number: Int, val disc: Int, val duration: Long, val bitrate: Int, val picture: LongRange?,
)

/** Random access to a file: returns up to `count` bytes from `position`, fewer only at the end. */
typealias Bytes = (position: Long, count: Int) -> ByteArray

/** Goes through the frames of an ID3v2 tag: name, position and length. Returns where the tag ends, or null when there is none it understands. */
fun id3Frames(read: Bytes, each: (id: String, body: Long, length: Int) -> Unit): Long? {
    val head = read(0, 10)
    if (head.size < 10 || head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) return null
    val version = head[3].toInt()
    val flags = head[5].toInt()
    // Whole-tag unsynchronisation shifts every offset; rare enough to leave to Android.
    if (version !in 2..4 || (version < 4 && flags and 0x80 != 0)) return null
    val end = 10L + synchsafe(head, 6)
    var at = 10L
    if (version > 2 && flags and 0x40 != 0) read(10, 4).let { at += if (version == 4) synchsafe(it, 0) else int(it, 0) + 4 }

    val header = if (version == 2) 6 else 10
    while (at + header < end) {
        val h = read(at, header)
        if (h.size < header || h[0].toInt() == 0) break
        val id = String(h, 0, if (version == 2) 3 else 4, Charsets.ISO_8859_1)
        if (!id.all { it in 'A'..'Z' || it in '0'..'9' }) break
        val length = when (version) { 2 -> (u(h, 3) shl 16) or (u(h, 4) shl 8) or u(h, 5); 3 -> int(h, 4); else -> synchsafe(h, 4) }
        val body = at + header
        if (length <= 0 || body + length > end) break
        // Compressed, encrypted or otherwise wrapped frames are skipped.
        val plain = version == 2 || h[9].toInt() and (if (version == 3) 0xE0 else 0x0F) == 0
        if (plain) each(id, body, length)
        at = body + length
    }
    return end
}

/** Reads an ID3v2 tag and the first audio frame. Null when this isn't a tagged MP3 it understands; use Android's reader then. */
fun readMp3(size: Long, read: Bytes): Mp3Tags? {
    val text = HashMap<String, String>()
    var picture: LongRange? = null
    val end = id3Frames(read) { id, body, length ->
        if (id in textFrames && length < 64 * 1024) text[textFrames.getValue(id)] = decodeText(read(body, length))
        if (picture == null && (id == "APIC" || id == "PIC")) picture = findPicture(read(body, minOf(length, 1024)), id == "PIC")?.let { body + it until body + length }
    } ?: return null
    val sound = readFrame(end, size, read)
    if (text.isEmpty() && sound == null) return null
    return Mp3Tags(
        text["title"], text["artist"], text["album"], text["albumArtist"], text["genre"]?.let(::genreName),
        yearOf(text["year"]), leadingInt(text["number"]), leadingInt(text["disc"]), sound?.first ?: 0, sound?.second ?: 0, picture,
    )
}

private val textFrames = mapOf(
    "TIT2" to "title", "TPE1" to "artist", "TALB" to "album", "TPE2" to "albumArtist", "TCON" to "genre", "TYER" to "year", "TDRC" to "year", "TRCK" to "number", "TPOS" to "disc",
    "TT2" to "title", "TP1" to "artist", "TAL" to "album", "TP2" to "albumArtist", "TCO" to "genre", "TYE" to "year", "TRK" to "number", "TPA" to "disc",
)

private fun u(b: ByteArray, i: Int) = b[i].toInt() and 255
private fun int(b: ByteArray, i: Int) = (u(b, i) shl 24) or (u(b, i + 1) shl 16) or (u(b, i + 2) shl 8) or u(b, i + 3)
private fun synchsafe(b: ByteArray, i: Int) = (u(b, i) shl 21) or (u(b, i + 1) shl 14) or (u(b, i + 2) shl 7) or u(b, i + 3)

private fun charsetOf(code: Int): Charset = when (code) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }

/** Text between two places in a frame whose first byte tells the encoding. */
fun decodeText(b: ByteArray, from: Int = 1, to: Int = b.size): String {
    val s = String(b, from, to - from, charsetOf(u(b, 0)))
    // Several values are separated by zeros; join them the way older tags do.
    return s.split('\u0000').map { it.trim().trimStart('\uFEFF') }.filter { it.isNotEmpty() }.joinToString("/")
}

/** Where the text starting at `from` ends, and where the next one starts. */
fun endOfText(b: ByteArray, from: Int): Pair<Int, Int> {
    val wide = u(b, 0) == 1 || u(b, 0) == 2
    var i = from
    while (i < b.size) {
        if (b[i].toInt() == 0 && (!wide || i + 1 >= b.size || b[i + 1].toInt() == 0)) return i to i + (if (wide) 2 else 1)
        i += if (wide) 2 else 1
    }
    return b.size to b.size
}

/** Where the image starts inside a picture frame: after encoding, type, kind and description. */
private fun findPicture(b: ByteArray, old: Boolean): Int? {
    var i = 1
    if (old) i += 3 else { while (i < b.size && b[i].toInt() != 0) i++; i++ }
    i++
    val wide = u(b, 0) == 1 || u(b, 0) == 2
    while (i + 1 < b.size) {
        if (wide) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0) return i + 2; i += 2 } else { if (b[i].toInt() == 0) return i + 1; i++ }
    }
    return null
}

/** "(17)Rock" -> "Rock". A bare number means nothing to a reader, so it is dropped. */
private fun genreName(s: String): String? = s.replace(Regex("^(\\(\\d+\\))+"), "").trim().takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }

private val rates = intArrayOf(44100, 48000, 32000)
private val bitrates1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
private val bitrates2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

/** Length in ms and bitrate, from the first Layer III frame and its Xing/Info/VBRI header if there is one. */
private fun readFrame(start: Long, size: Long, read: Bytes): Pair<Long, Int>? {
    val b = read(start, 8192)
    for (i in 0 until b.size - 200) {
        if (u(b, i) != 0xFF || u(b, i + 1) and 0xE0 != 0xE0) continue
        val version = u(b, i + 1) shr 3 and 3
        val bits = u(b, i + 2) shr 4
        val rate = u(b, i + 2) shr 2 and 3
        if (version == 1 || u(b, i + 1) shr 1 and 3 != 1 || bits == 0 || bits == 15 || rate == 3) continue
        val one = version == 3
        val hz = rates[rate] / when (version) { 3 -> 1; 2 -> 2; else -> 4 }
        val kbps = (if (one) bitrates1 else bitrates2)[bits]
        val samples = if (one) 1152 else 576
        val length = samples / 8 * kbps * 1000 / hz + (u(b, i + 2) shr 1 and 1)
        // A real frame is followed by another one.
        if (i + length + 1 < b.size && (u(b, i + length) != 0xFF || u(b, i + length + 1) and 0xE0 != 0xE0)) continue
        val mono = u(b, i + 3) shr 6 == 3
        val xing = i + 4 + if (one) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        fun name(at: Int) = if (at + 4 <= b.size) String(b, at, 4, Charsets.ISO_8859_1) else ""
        val frames = when {
            name(xing) == "Xing" || name(xing) == "Info" -> if (int(b, xing + 4) and 1 != 0) int(b, xing + 8) else 0
            name(i + 36) == "VBRI" -> int(b, i + 36 + 14)
            else -> 0
        }
        val audio = size - start - i
        val ms = if (frames > 0) frames.toLong() * samples * 1000 / hz else audio * 8 / kbps
        return ms to if (ms > 0) (audio * 8000 / ms).toInt() else kbps * 1000
    }
    return null
}
