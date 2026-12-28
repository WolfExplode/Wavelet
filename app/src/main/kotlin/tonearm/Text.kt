package tonearm

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

private val cp1252: Charset = Charset.forName("windows-1252")
private val digits = Regex("\\d+")

/** Repairs UTF-8 text that a tagger stored as Windows-1252 ("Câ€™est" -> "C’est"). Anything else is returned as is. */
fun fixMojibake(s: String): String {
    if (s.none { it == 'Ã' || it == 'â' || it == 'Â' }) return s
    val encoder = cp1252.newEncoder()
    val bytes = ByteArray(s.length)
    s.forEachIndexed { i, c ->
        bytes[i] = when {
            encoder.canEncode(c) -> c.toString().toByteArray(cp1252)[0]
            c.code < 256 -> c.code.toByte()
            else -> return s
        }
    }
    return try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        s
    }
}

/** ID3 joins several artists with "/". Very short parts (AC/DC) or a slash inside quotes belong to the name. */
fun splitArtists(s: String): List<String> {
    val parts = s.split('/', ';').map { it.trim() }.filter { it.isNotEmpty() }
    return if (parts.size < 2 || parts.any { p -> p.length <= 2 || p.count { it == '"' } % 2 == 1 }) listOf(s.trim()) else parts.distinct()
}

/** Case-insensitive sort key where "2" comes before "10". */
fun sortKey(s: String): String = digits.replace(s.lowercase()) { it.value.padStart(8, '0') }

fun clock(ms: Long): String {
    val s = (ms.coerceAtLeast(0)) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

fun totalTime(ms: Long): String {
    val min = ms / 60_000
    return when {
        min >= 60 -> "${min / 60} h ${min % 60} min"
        min > 0 -> "$min min"
        else -> "${ms / 1000} s"
    }
}

fun songs(n: Int) = if (n == 1) "1 song" else "$n songs"

/** "Artist - Title.mp3" -> (Artist, Title), for files whose tags haven't been read. */
fun nameParts(file: String): Pair<String?, String> {
    val name = file.substringBeforeLast('.')
    val cut = name.indexOf(" - ")
    return if (cut <= 0 || cut + 3 >= name.length) null to name else name.take(cut).trim() to name.drop(cut + 3).trim()
}

/** "3/12" -> 3 */
fun leadingInt(s: String?): Int = s?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0

/** The year in "2013", "2013-04-01" or "20130401T000000.000Z"; 1904 is how MP4 files say "unknown". */
fun yearOf(s: String?): Int = s?.trim()?.take(4)?.toIntOrNull()?.takeIf { it in 1905..2200 } ?: 0
