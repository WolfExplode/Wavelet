package tonearm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.concurrent.thread

class SmbTest {
    @Test fun parsesWhatPeopleType() {
        val a = ShareAddress.parse(" smb://192.168.0.1/ ", "\\H\\Music\\", " me ", " p ")
        assertEquals(ShareAddress("192.168.0.1", 445, "H/Music", "me", " p "), a)
        assertEquals("H", a.share); assertEquals("Music", a.inside)
        assertEquals(4450, ShareAddress.parse("nas:4450", "H", "", "").port)
        assertEquals("", ShareAddress.parse("nas", "H", "", "").inside)
    }

    // The rest need a server: SMB_TEST=host:port|folder|user|password|local copy of the folder
    private val env = System.getenv("SMB_TEST")?.split('|')
    private fun address(password: String = env!![3], folder: String = env!![1]) = ShareAddress.parse(env!![0], folder, env[2], password)

    @Test fun readsFilesExactlyFromSeveralThreads() {
        assumeTrue(env != null)
        val local = File(env!![4])
        SmbShare(address()).use { s ->
            fun walk(dir: String): List<String> = s.list(dir).flatMap { val p = if (dir.isEmpty()) it.name else "$dir/${it.name}"; if (it.dir) walk(p) else listOf(p) }
            val files = walk("")
            assertEquals(local.walk().filter { it.isFile }.map { it.relativeTo(local).invariantSeparatorsPath }.toSet(), files.toSet())
            val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
            files.map { p -> thread {
                try {
                    s.open(p).use { f ->
                        val out = ByteArray(f.size.toInt()); var n = 0
                        while (true) { val r = f.read(n.toLong(), out, n, minOf(8191, out.size - n)); if (r <= 0) break; n += r }
                        assertArrayEquals(File(local, p).readBytes(), out)
                        assertEquals(-1, f.read(f.size, ByteArray(4), 0, 4))
                    }
                } catch (t: Throwable) { errors += t }
            } }.forEach { it.join() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertThrows(FileNotFoundException::class.java) { s.open("nope.mp3") }
        }
    }

    @Test fun saysWhatWentWrong() {
        assumeTrue(env != null)
        assertEquals("Wrong username or password", assertThrows(RefusedException::class.java) { SmbShare(address("wrong")).use { it.list("") } }.message)
        assertThrows(FileNotFoundException::class.java) { SmbShare(address(folder = env!![1] + "/Nope")).use { it.list("") } }
        assertThrows(IOException::class.java) { SmbShare(ShareAddress("127.0.0.1", 1, "H", "", "")).use { it.list("") } }
    }

    @Test fun recoversAfterTheConnectionDrops() {
        assumeTrue(env != null)
        val s = SmbShare(address())
        val name = s.list("LaTale").first { !it.dir }.name
        val f = s.open("LaTale/$name")
        s.close()
        assertTrue(f.read(0, ByteArray(10), 0, 10) > 0)
        assertTrue(s.list("").isNotEmpty())
        s.close()
    }
}
