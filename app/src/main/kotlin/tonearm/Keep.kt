package tonearm

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

/** Bytes of a song, wherever they come from. */
interface SongBytes : Closeable {
    val size: Long
    /** @return bytes read, or -1 at the end. May be fewer than asked for. */
    fun read(position: Long, into: ByteArray, offset: Int, count: Int): Int

    fun bytes(position: Long, count: Int): ByteArray {
        val out = ByteArray(count)
        var n = 0
        while (n < count) { val r = read(position + n, out, n, count - n); if (r <= 0) break; n += r }
        return if (n == count) out else out.copyOf(n)
    }
}

/**
 * Pieces of network songs that have been downloaded, so nothing is downloaded twice. Each song has a data file with holes
 * in it and a "have" file with one byte per piece. The songs opened longest ago go first when there is no room.
 *
 * @param room how many bytes may be kept, given how many are kept now
 */
class KeptSongs(private val dir: File, private val room: (Long) -> Long) {
    private val open = HashMap<String, Song>()
    private var total = -1L

    init { dir.mkdirs() }

    inner class Song internal constructor(private val name: String, val size: Long) : Closeable {
        internal var users = 0
        private val data = RandomAccessFile(File(dir, name), "rw")
        private val marks = RandomAccessFile(File(dir, "$name.have"), "rw")
        private val have = ByteArray(((size + CHUNK - 1) / CHUNK).toInt())
        // One lock per piece, more or less: a piece that is here can be read while another is stuck on a frozen server.
        private val locks = Array(16) { Any() }

        init {
            if (marks.length() == have.size.toLong()) marks.readFully(have) else marks.setLength(have.size.toLong())
            File(dir, "$name.have").setLastModified(System.currentTimeMillis())
        }

        val complete get() = have.all { it == HERE }

        /** The piece, from the phone or else from [fetch], which is given a position and a length. */
        fun piece(n: Int, fetch: (Long, Int) -> ByteArray): ByteArray = synchronized(locks[n % locks.size]) {
            val at = n.toLong() * CHUNK
            val length = minOf(CHUNK.toLong(), size - at).toInt()
            if (have[n] == HERE) try {
                return ByteArray(length).also { synchronized(data) { data.seek(at); data.readFully(it) } }
            } catch (_: IOException) { have[n] = 0 }
            val b = fetch(at, length)
            if (b.size != length) throw IOException("The file ended early")
            try {
                synchronized(data) { data.seek(at); data.write(b); marks.seek(n.toLong()); marks.write(1) }
                have[n] = HERE
                synchronized(this@KeptSongs) { if (total >= 0) total += length }
            } catch (_: IOException) { /* A full phone must not stop the music. */ }
            b
        }

        override fun close() = synchronized(this@KeptSongs) {
            if (--users > 0) return
            open.remove(name)
            data.close()
            marks.close()
        }
    }

    /** @param id changes whenever the file does */
    @Synchronized fun open(id: String, size: Long): Song {
        val name = UUID.nameUUIDFromBytes(id.toByteArray()).toString()
        val s = open.getOrPut(name) { makeRoom(); Song(name, size) }
        s.users++
        return s
    }

    @Synchronized fun complete(id: String, size: Long): Boolean {
        val f = File(dir, UUID.nameUUIDFromBytes(id.toByteArray()).toString() + ".have")
        return f.length() == (size + CHUNK - 1) / CHUNK && f.readBytes().all { it == HERE }
    }

    @Synchronized fun total(): Long {
        if (total < 0) total = songs().sumOf(::held)
        return total
    }

    /** Songs in use stay. */
    @Synchronized fun clear() { songs().forEach(::drop) }

    private fun songs() = dir.listFiles { f -> f.name.endsWith(".have") }.orEmpty().toList()
    // The last piece is counted as a full one, which is close enough.
    private fun held(have: File) = have.readBytes().count { it == HERE } * CHUNK.toLong()

    private fun drop(have: File) {
        val name = have.name.removeSuffix(".have")
        if (name in open) return
        total = (total() - held(have)).coerceAtLeast(0)
        have.delete()
        File(dir, name).delete()
    }

    private fun makeRoom() {
        if (total() <= room(total())) return
        for (f in songs().sortedBy { it.lastModified() }) { if (total() <= room(total())) break; drop(f) }
    }

    companion object {
        const val CHUNK = 128 * 1024
        private const val HERE: Byte = 1
    }
}

/** A network song read through [KeptSongs]. The server is only contacted for pieces that aren't on the phone yet. */
class KeptFile(private val kept: KeptSongs.Song, private val connect: () -> SongBytes) : SongBytes {
    override val size get() = kept.size
    private var server: SongBytes? = null
    private var last = ByteArray(0)
    private var lastAt = -1
    private var closed = false

    @Synchronized override fun read(position: Long, into: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (closed) throw IOException("Closed")
        if (position >= size) return -1
        val n = (position / KeptSongs.CHUNK).toInt()
        if (n != lastAt) {
            last = kept.piece(n) { at, length -> (server ?: connect().also { server = it }).bytes(at, length) }
            lastAt = n
        }
        val from = (position - n.toLong() * KeptSongs.CHUNK).toInt()
        val got = minOf(count, last.size - from)
        System.arraycopy(last, from, into, offset, got)
        return got
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        server?.close()
        kept.close()
    }
}
