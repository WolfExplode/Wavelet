package tonearm

/** All text fields of a file's tag, and its rating as 0 to 5 stars. Covers and other binary data are left out. */
class FileTags(val fields: List<Pair<String, String>>, val rating: Int)

/** Longer fields than this are not text anyone wrote. */
private const val LONGEST = 256 * 1024

/** Reads the tag of an MP3, Opus or Ogg Vorbis file. Null when it is none of these, or has a tag this doesn't understand. */
fun readFileTags(read: Bytes): FileTags? = if (String(read(0, 4), Charsets.ISO_8859_1) == "OggS") readOgg(read) else readId3(read)

private fun readId3(read: Bytes): FileTags? {
    val fields = ArrayList<Pair<String, String>>()
    var stars = 0
    var written = 0
    id3Frames(read) { id, body, length ->
        val known = id[0] == 'T' || id[0] == 'W' || id in setOf("COMM", "COM", "USLT", "ULT", "POPM", "POP", "PCNT", "CNT")
        if (!known || length > LONGEST) return@id3Frames
        val b = read(body, length)
        fun add(name: String, value: String) { if (value.isNotBlank()) fields += name to fixMojibake(value.trim()) }
        /** A short description, then the value. */
        fun described(name: String, from: Int, plainValue: Boolean = false) {
            val end = endOfText(b, from)
            val what = decodeText(b, from, minOf(end.first, b.size))
            if (end.second > b.size) return
            val value = if (plainValue) String(b, end.second, b.size - end.second, Charsets.ISO_8859_1).trimEnd('\u0000') else decodeText(b, end.second)
            add(if (name.isEmpty()) what.ifEmpty { "Other" } else if (what.isEmpty()) name else "$name ($what)", value)
            if (name.isEmpty()) written = maxOf(written, starsOf(what, value))
        }
        when (id) {
            "TXXX", "TXX" -> described("", 1)
            "WXXX", "WXX" -> described("Link", 1, plainValue = true)
            "COMM", "COM" -> if (b.size > 4) described("Comment", 4)
            "USLT", "ULT" -> if (b.size > 4) described("Lyrics", 4)
            "POPM", "POP" -> {
                // Whose rating it is, a zero, one byte of rating, then an optional play count.
                val at = b.indexOf(0) + 1
                if (at in 1 until b.size) {
                    val raw = b[at].toInt() and 255
                    stars = maxOf(stars, popmStars(raw))
                    if (raw > 0) add("Rating", "${popmStars(raw)} of 5")
                    val plays = b.drop(at + 1).fold(0L) { n, x -> (n shl 8) or (x.toLong() and 255) }
                    if (plays > 0) add("Play count", "$plays")
                }
            }
            "PCNT", "CNT" -> add("Play count", "${b.fold(0L) { n, x -> (n shl 8) or (x.toLong() and 255) }}")
            else -> add(id3Names[id] ?: id, if (id[0] == 'W') String(b, Charsets.ISO_8859_1).trimEnd('\u0000') else decodeText(b))
        }
    } ?: return null
    return FileTags(fields, if (stars > 0) stars else written)
}

/** Windows writes 1, 64, 128, 196 and 255; other programs land near those. */
fun popmStars(raw: Int) = when { raw <= 0 -> 0; raw < 32 -> 1; raw < 96 -> 2; raw < 160 -> 3; raw < 224 -> 4; else -> 5 }

/** Stars in a written-out field: "4" is out of 5, "80" out of 100, and FMPS_RATING runs from 0 to 1. */
fun starsOf(name: String, value: String): Int {
    val n = value.trim().toFloatOrNull()?.takeIf { it > 0 } ?: return 0
    val stars = when (name.uppercase()) { "RATING" -> if (n <= 5) n else n / 20; "FMPS_RATING" -> n * 5; else -> return 0 }
    return Math.round(stars).coerceIn(1, 5)
}

/** Not an IOException: those mean the network failed and the file is worth another try. */
private class CutOff : IllegalStateException("The tag is cut off")

/** The second packet of an Ogg stream, which spreads over many pages when it holds a cover. */
private class OggPacket(private val read: Bytes, private var page: Long) {
    private var at = 0L
    private var left = 0

    private fun turn() {
        val h = read(page, 27)
        if (h.size < 27 || String(h, 0, 4, Charsets.ISO_8859_1) != "OggS") throw CutOff()
        val lengths = read(page + 27, h[26].toInt() and 255)
        at = page + 27 + lengths.size
        left = lengths.sumOf { it.toInt() and 255 }
        page = at + left
    }

    fun skip(count: Int) {
        var n = count
        while (n > 0) { while (left == 0) turn(); val step = minOf(n, left); at += step; left -= step; n -= step }
    }

    fun take(count: Int): ByteArray {
        val out = ByteArray(count)
        var n = 0
        while (n < count) {
            while (left == 0) turn()
            val b = read(at, minOf(count - n, left))
            if (b.isEmpty()) throw CutOff()
            b.copyInto(out, n)
            n += b.size; at += b.size; left -= b.size
        }
        return out
    }

    fun int(): Int = take(4).let { b -> (0..3).sumOf { (b[it].toInt() and 255) shl (8 * it) } }.also { require(it >= 0) { "Not a length" } }
}

private fun readOgg(read: Bytes): FileTags? {
    // The first page holds only the packet that names the codec.
    val head = read(0, 27)
    if (head.size < 27) return null
    val lengths = read(27, head[26].toInt() and 255)
    val start = 27L + lengths.size
    val kind = String(read(start, 8), Charsets.ISO_8859_1)
    val p = OggPacket(read, start + lengths.sumOf { it.toInt() and 255 })
    p.skip(when { kind == "OpusHead" -> 8; kind.startsWith("\u0001vorbis") -> 7; else -> return null })
    p.skip(p.int())
    val fields = ArrayList<Pair<String, String>>()
    var stars = 0
    try {
        repeat(p.int()) {
            val length = p.int()
            if (length > LONGEST) { p.skip(length); return@repeat }
            // Small covers are read along with the rest, then dropped.
            val s = String(p.take(length), Charsets.UTF_8)
            val name = s.substringBefore('=', "").trim()
            val value = s.substringAfter('=').trim()
            if (name.isEmpty() || value.isEmpty() || name.uppercase() in setOf("METADATA_BLOCK_PICTURE", "COVERART")) return@repeat
            stars = maxOf(stars, starsOf(name, value))
            fields += (oggNames[name.uppercase()] ?: name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }) to fixMojibake(value)
        }
    } catch (e: CutOff) {
        if (fields.isEmpty()) throw e
    }
    return FileTags(fields, stars)
}

private val oggNames = mapOf("ALBUMARTIST" to "Album artist", "TRACKNUMBER" to "Track", "DISCNUMBER" to "Disc", "BPM" to "BPM", "ISRC" to "ISRC")

private val id3Names = mapOf(
    "TIT1" to "Grouping", "TIT2" to "Title", "TIT3" to "Subtitle", "TPE1" to "Artist", "TPE2" to "Album artist", "TPE3" to "Conductor", "TPE4" to "Remixer",
    "TALB" to "Album", "TCON" to "Genre", "TCOM" to "Composer", "TEXT" to "Lyricist", "TYER" to "Year", "TDAT" to "Day and month", "TIME" to "Time",
    "TDRC" to "Date", "TDRL" to "Release date", "TDOR" to "Original date", "TORY" to "Original year", "TDEN" to "Encoding date", "TDTG" to "Tagging date",
    "TRCK" to "Track", "TPOS" to "Disc", "TBPM" to "BPM", "TKEY" to "Key", "TLAN" to "Language", "TLEN" to "Length in ms", "TPUB" to "Publisher",
    "TCOP" to "Copyright", "TENC" to "Encoded by", "TSSE" to "Encoder", "TSRC" to "ISRC", "TMED" to "Media", "TMOO" to "Mood", "TCMP" to "Compilation",
    "TOPE" to "Original artist", "TOAL" to "Original album", "TOFN" to "Original file name", "TSOT" to "Title for sorting", "TSOP" to "Artist for sorting",
    "TSOA" to "Album for sorting", "TSO2" to "Album artist for sorting", "TSOC" to "Composer for sorting",
    "WCOM" to "Shop", "WCOP" to "Copyright link", "WOAF" to "File's page", "WOAR" to "Artist's page", "WOAS" to "Source", "WPUB" to "Publisher's page",
    "TT1" to "Grouping", "TT2" to "Title", "TT3" to "Subtitle", "TP1" to "Artist", "TP2" to "Album artist", "TP3" to "Conductor", "TAL" to "Album",
    "TCO" to "Genre", "TCM" to "Composer", "TYE" to "Year", "TRK" to "Track", "TPA" to "Disc", "TBP" to "BPM", "TEN" to "Encoded by", "TSS" to "Encoder",
)
