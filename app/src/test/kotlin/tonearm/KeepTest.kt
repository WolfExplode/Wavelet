package tonearm

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

class KeepTest {
    @get:Rule val tmp = TemporaryFolder()
    private val song = Random(1).nextBytes(KeptSongs.CHUNK * 5 + 777)
    private val sent = AtomicLong()
    private var up = true

    private inner class Server : SongBytes {
        override val size = song.size.toLong()
        override fun read(position: Long, into: ByteArray, offset: Int, count: Int): Int {
            if (!up) throw IOException("away")
            if (position >= size) return -1
            val n = minOf(count, song.size - position.toInt(), 10_000)
            System.arraycopy(song, position.toInt(), into, offset, n)
            sent.addAndGet(n.toLong())
            return n
        }
        override fun close() { }
    }

    private fun store(room: Long = Long.MAX_VALUE) = KeptSongs(File(tmp.root, "songs")) { room }
    private fun KeptSongs.file(id: String = "a") = KeptFile(open(id, song.size.toLong())) { Server() }

    @Test fun downloadsEachPieceOnceEvenWithSeveralReaders() {
        val s = store()
        val wrong = AtomicLong()
        List(6) { thread { s.file().use { if (!it.bytes(0, song.size).contentEquals(song)) wrong.incrementAndGet() } } }.forEach { it.join() }
        assertEquals(0, wrong.get())
        assertEquals(song.size.toLong(), sent.get())
    }

    @Test fun playsAgainWithoutTheServerAfterARestart() {
        store().file().use { it.bytes(0, song.size) }
        up = false
        val s = store()
        assertTrue(s.complete("a", song.size.toLong()))
        s.file().use { assertArrayEquals(song, it.bytes(0, song.size)); assertEquals(-1, it.read(song.size.toLong(), ByteArray(1), 0, 1)) }
        assertFalse(s.complete("b", song.size.toLong()))
    }

    @Test fun aFailedPieceIsFetchedLater() {
        val s = store()
        s.file().use { f ->
            f.bytes(0, 10)
            up = false
            assertThrows(IOException::class.java) { f.bytes(KeptSongs.CHUNK * 2L, 10) }
            assertArrayEquals(song.copyOf(1000), f.bytes(0, 1000))
            up = true
            assertArrayEquals(song, f.bytes(0, song.size))
        }
        assertEquals(song.size.toLong(), sent.get())
    }

    @Test fun dropsTheOldestSongWhenFullButNeverOneInUse() {
        val s = store(room = KeptSongs.CHUNK * 7L)
        val length = song.size.toLong()
        s.file("old").use { it.bytes(0, song.size) }
        File(tmp.root, "songs").listFiles()!!.forEach { it.setLastModified(1000) }
        val busy = s.file("busy").also { it.bytes(0, song.size) }
        s.file("new").use { it.bytes(0, song.size) }
        assertFalse(s.complete("old", length)); assertTrue(s.complete("busy", length)); assertTrue(s.complete("new", length))
        s.clear()
        assertTrue(s.complete("busy", length)); assertFalse(s.complete("new", length))
        busy.close()
        s.clear()
        assertEquals(0L, s.total()); assertEquals(0, File(tmp.root, "songs").list()!!.size)
    }
}
