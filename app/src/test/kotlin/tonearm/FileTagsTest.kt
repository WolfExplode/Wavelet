package tonearm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

class FileTagsTest {
    private fun reader(b: ByteArray): Bytes = { p, n -> if (p >= b.size) ByteArray(0) else b.copyOfRange(p.toInt(), minOf(b.size, p.toInt() + n)) }
    private fun big(n: Int) = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    private fun little(n: Int) = big(n).reversedArray()
    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun frame(id: String, body: ByteArray) = latin(id) + big(body.size) + ByteArray(2) + body
    private fun mp3(vararg frames: ByteArray): ByteArray {
        val tag = frames.fold(ByteArray(0)) { a, b -> a + b } + ByteArray(50)
        return latin("ID3") + byteArrayOf(3, 0, 0, 0, 0, (tag.size shr 7).toByte(), (tag.size and 127).toByte()) + tag
    }
    private fun page(lengths: List<Int>, body: ByteArray) = latin("OggS") + ByteArray(22) + byteArrayOf(lengths.size.toByte()) + lengths.map { it.toByte() }.toByteArray() + body
    private fun opus(vararg comments: ByteArray): ByteArray {
        val packet = ByteArrayOutputStream().apply {
            write(latin("OpusTags")); write(little(4)); write(latin("test")); write(little(comments.size))
            comments.forEach { write(little(it.size)); write(it) }
        }.toByteArray()
        val out = ByteArrayOutputStream().apply { write(page(listOf(19), latin("OpusHead") + ByteArray(11))) }
        for (part in packet.toList().chunked(255 * 255)) out.write(page(part.chunked(255).map { it.size }, part.toByteArray()))
        return out.toByteArray()
    }

    @Test fun readsMp3Fields() {
        val t = readFileTags(reader(mp3(
            frame("POPM", latin("Windows Media Player 9 Series\u0000") + byteArrayOf(196.toByte(), 0, 0, 1, 2)),
            frame("COMM", byteArrayOf(1) + latin("eng") + byteArrayOf(-1, -2, 0, 0) + byteArrayOf(-1, -2) + "좋은 노래".toByteArray(Charsets.UTF_16LE)),
            frame("TXXX", latin("\u0000Mood\u0000Calm")), frame("WXXX", latin("\u0000\u0000https://example.com")),
            frame("TCOM", latin("\u0000Someone")), frame("APIC", ByteArray(500)), frame("PRIV", ByteArray(20)))))!!
        assertEquals(4, t.rating)
        assertEquals(listOf("Rating" to "4 of 5", "Play count" to "258", "Comment" to "좋은 노래", "Mood" to "Calm", "Link" to "https://example.com", "Composer" to "Someone"), t.fields)
    }

    @Test fun readsOpusFieldsAroundACover() {
        val cover = latin("METADATA_BLOCK_PICTURE=") + ByteArray(300_000) { 65 }
        val t = readFileTags(reader(opus("title=노래".toByteArray(), cover, latin("rating=3"), latin("ALBUMARTIST=X"))))!!
        assertEquals(3, t.rating)
        assertEquals(listOf("Title" to "노래", "Rating" to "3", "Album artist" to "X"), t.fields)
    }

    @Test fun understandsRatingScales() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), listOf(0, 1, 64, 128, 196, 255).map(::popmStars))
        assertEquals(listOf(4, 2, 5, 0, 0), listOf("4", "40", "100", "0", "good").map { starsOf("Rating", it) })
        assertEquals(4, starsOf("FMPS_RATING", "0.8")); assertEquals(0, starsOf("title", "4"))
    }

    @Test fun leavesOtherFilesAlone() {
        assertNull(readFileTags(reader(ByteArray(5000) { it.toByte() })))
        assertNull(readFileTags(reader(ByteArray(0))))
    }

    /** MUSIC_DIR=folder prints how many real files have each rating, for comparing with another tool. */
    @Test fun realFiles() {
        val dir = System.getenv("MUSIC_DIR")
        assumeTrue(dir != null)
        val stars = java.util.TreeMap<String, Int>()
        File(dir!!).walk().filter { it.isFile && it.extension.lowercase() in setOf("mp3", "opus", "ogg") }.forEach { f ->
            RandomAccessFile(f, "r").use { r ->
                val result = try {
                    val t = readFileTags { p, n -> r.seek(p); val b = ByteArray(n); var g = 0; while (g < n) { val k = r.read(b, g, n - g); if (k < 0) break; g += k }; b.copyOf(g) }
                    if (t == null) "none" else "${t.rating} stars"
                } catch (e: RuntimeException) { println("${f.name}: $e"); "failed" }
                stars.merge("${f.extension.lowercase()} $result", 1, Int::plus)
            }
        }
        println(stars)
    }
}
