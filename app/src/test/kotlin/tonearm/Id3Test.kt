package tonearm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

class Id3Test {
    private fun reader(b: ByteArray): Bytes = { p, n -> if (p >= b.size) ByteArray(0) else b.copyOfRange(p.toInt(), minOf(b.size, p.toInt() + n)) }
    private fun safe(n: Int) = byteArrayOf((n shr 21 and 127).toByte(), (n shr 14 and 127).toByte(), (n shr 7 and 127).toByte(), (n and 127).toByte())
    private fun frame(id: String, body: ByteArray, v4: Boolean) = id.toByteArray() +
        (if (v4) safe(body.size) else byteArrayOf(0, (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte())) + ByteArray(2) + body
    private fun file(version: Int, vararg frames: ByteArray): ByteArray {
        val tag = ByteArrayOutputStream().apply { frames.forEach { write(it) }; write(ByteArray(300)) }.toByteArray()
        // 100 frames of 128 kbps, 44.1 kHz, stereo: 417 bytes each.
        val sound = ByteArray(417 * 100).also { for (i in 0 until 100) { it[i * 417] = -1; it[i * 417 + 1] = 0xFB.toByte(); it[i * 417 + 2] = 0x90.toByte() } }
        return "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, 0) + safe(tag.size) + tag + sound
    }

    @Test fun readsTextAroundACover() {
        val picture = byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3) + "front".toByteArray() + byteArrayOf(0) + ByteArray(20000) { 7 }
        val utf16 = byteArrayOf(1) + "두번째 노래".toByteArray(Charsets.UTF_16)
        val b = file(3, frame("APIC", picture, false), frame("TIT2", utf16, false), frame("TPE1", byteArrayOf(0) + "Someone".toByteArray(), false),
            frame("TRCK", byteArrayOf(0) + "3/12".toByteArray(), false), frame("TCON", byteArrayOf(0) + "(17)Rock".toByteArray(), false), frame("TYER", byteArrayOf(0) + "2013".toByteArray(), false))
        val t = readMp3(b.size.toLong(), reader(b))!!
        assertEquals("두번째 노래", t.title); assertEquals("Someone", t.artist); assertEquals(3, t.number); assertEquals("Rock", t.genre); assertEquals(2013, t.year)
        assertEquals(20000L, t.picture!!.last - t.picture!!.first + 1); assertEquals(7, b[t.picture!!.first.toInt()].toInt())
        assertEquals(2606.0, t.duration.toDouble(), 10.0); assertEquals(128000.0, t.bitrate.toDouble(), 500.0)
    }

    @Test fun joinsSeveralValues() {
        val b = file(4, frame("TPE1", byteArrayOf(3) + "One\u0000Two".toByteArray(), true), frame("TDRC", byteArrayOf(3) + "2020-05-01".toByteArray(), true))
        val t = readMp3(b.size.toLong(), reader(b))!!
        assertEquals("One/Two", t.artist); assertEquals(2020, t.year)
    }

    @Test fun leavesOtherFilesAlone() {
        assertNull(readMp3(5000, reader(ByteArray(5000) { it.toByte() })))
        assertNull(readMp3(0, reader(ByteArray(0))))
        val cut = "ID3".toByteArray() + byteArrayOf(3, 0, 0) + safe(100000) + "TIT2".toByteArray()
        assertNull(readMp3(cut.size.toLong(), reader(cut)))
    }

    /** MP3_DIR=folder writes what was read from real files to out.tsv there, for comparing with another tool. */
    @Test fun realFiles() {
        val dir = System.getenv("MP3_DIR")
        assumeTrue(dir != null)
        File(dir!!, "out.tsv").writeText(File(dir).listFiles()!!.filter { it.extension == "mp3" }.joinToString("\n") { f ->
            RandomAccessFile(f, "r").use { r ->
                val blocks = HashSet<Long>()
                val t = readMp3(f.length()) { p, n -> for (b in p / SmbFile.PEEK..(p + n - 1) / SmbFile.PEEK) blocks += b; r.seek(p); val b = ByteArray(n); val g = r.read(b); if (g == n) b else b.copyOf(maxOf(g, 0)) }
                listOf(f.name, t?.title, t?.artist, t?.album, t?.year, t?.duration, t?.bitrate, t?.picture?.let { it.last - it.first + 1 }, blocks.size * 16).joinToString("\t")
            }
        })
    }
}
