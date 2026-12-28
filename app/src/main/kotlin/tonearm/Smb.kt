package tonearm

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** @param folder share name, then folders: "H/Music" */
data class ShareAddress(val host: String, val port: Int, val folder: String, val user: String, val password: String) {
    val share get() = folder.substringBefore('/')
    val inside get() = folder.substringAfter('/', "")

    companion object {
        /** Accepts "192.168.0.1", "nas:4450" and "smb://nas/"; the folder may use either slash. */
        fun parse(server: String, folder: String, user: String, password: String): ShareAddress {
            val s = server.trim().removePrefix("smb://").trim('/', '\\')
            val port = s.substringAfterLast(':', "").toIntOrNull()
            return ShareAddress(if (port != null) s.substringBeforeLast(':') else s, port ?: 445,
                folder.replace('\\', '/').split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/"), user.trim(), password)
        }
    }
}

/** The server said no, so trying again won't help. The message is for the user. */
class RefusedException(message: String, cause: Throwable? = null) : IOException(message, cause)

class ShareEntry(val name: String, val dir: Boolean, val size: Long, val modified: Long)

/** One login to one share. Reconnects by itself after a dropped network, and is safe to use from several threads. */
class SmbShare(private val at: ShareAddress) : Closeable {
    private var connection: Connection? = null
    private var disk: DiskShare? = null

    @Synchronized private fun connect(stale: DiskShare?): DiskShare {
        disk?.let { if (it !== stale && it.isConnected && connection?.isConnected == true) return it }
        close()
        val c = client.connect(at.host, at.port)
        connection = c
        // An empty name means guest access.
        val login = if (at.user.isEmpty()) AuthenticationContext.guest()
            else AuthenticationContext(at.user.substringAfterLast('\\'), at.password.toCharArray(), at.user.substringBeforeLast('\\', ""))
        val d = c.authenticate(login).connectShare(at.share) as? DiskShare ?: throw RefusedException("${at.share} is not a file share")
        disk = d
        return d
    }

    private fun <T> run(block: (DiskShare) -> T): T {
        var used: DiskShare? = null
        repeat(2) { attempt ->
            try {
                return block(connect(used).also { used = it })
            } catch (e: Exception) {
                val api = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SMBApiException>().firstOrNull()
                when (api?.status) {
                    NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_PASSWORD_EXPIRED ->
                        throw RefusedException("Wrong username or password", e)
                    NtStatus.STATUS_ACCESS_DENIED -> throw RefusedException("This user isn't allowed to open that folder", e)
                    NtStatus.STATUS_BAD_NETWORK_NAME -> throw RefusedException("The server has no share called ${at.share}", e)
                    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE, NtStatus.STATUS_NOT_A_DIRECTORY ->
                        throw FileNotFoundException("Not found on the server").apply { initCause(e) }
                    else -> if (e is RefusedException) throw e
                }
                // Most likely a connection that died while idle: log in again once before giving up.
                if (attempt == 1) throw IOException("Can't reach ${at.host}", e)
            }
        }
        error("unreachable")
    }

    private fun full(path: String) = listOf(at.inside, path).filter { it.isNotEmpty() }.joinToString("/").replace('/', '\\')

    /** @param path relative to the picked folder; "" is the folder itself. */
    fun list(path: String): List<ShareEntry> = run { d ->
        d.list(full(path)).filter { it.fileName != "." && it.fileName != ".." }.map {
            ShareEntry(it.fileName, it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L, it.endOfFile, it.lastWriteTime.toEpochMillis())
        }
    }

    /** @param size the length if already known, which saves a round trip. */
    fun open(path: String, block: Int = SmbFile.STREAM, size: Long? = null): SmbFile =
        SmbFile(run { openOn(it, path) }, block, size) { run { openOn(it, path) } }

    private fun openOn(d: DiskShare, path: String): File = d.openFile(full(path), EnumSet.of(AccessMask.GENERIC_READ), null,
        SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)

    @Synchronized override fun close() {
        disk = null
        val c = connection ?: return
        connection = null
        // Forced: a polite goodbye would wait for a server that may be gone.
        try { c.close(true) } catch (_: Exception) { }
    }

    private companion object {
        val client = SMBClient(SmbConfig.builder().withSecurityProvider(BCSecurityProvider()).withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(0, TimeUnit.SECONDS).withReadBufferSize(256 * 1024).withDfsEnabled(false).build())
    }
}

/** A remote file read in large blocks: media parsers ask for a few bytes at a time, and each ask would be a round trip. */
class SmbFile(private var file: File, private val block: Int, known: Long?, private val reopen: () -> File) : SongBytes {
    override val size: Long = known ?: file.fileInformation.standardInformation.endOfFile
    private var closed = false
    private val blocks = object : LinkedHashMap<Long, ByteArray>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) = size > 6 * STREAM / block
    }

    @Synchronized override fun read(position: Long, into: ByteArray, offset: Int, count: Int): Int {
        if (count == 0) return 0
        if (closed) throw IOException("Closed")
        if (position >= size) return -1
        val n = position / block
        val data = blocks.getOrPut(n) { load(n * block) }
        val from = (position - n * block).toInt()
        if (from >= data.size) return -1
        val got = minOf(count, data.size - from)
        System.arraycopy(data, from, into, offset, got)
        return got
    }

    private fun load(at: Long): ByteArray = try {
        fill(at)
    } catch (_: Exception) {
        file = reopen()
        try { fill(at) } catch (e: Exception) { throw IOException("Reading was interrupted", e) }
    }

    private fun fill(at: Long): ByteArray {
        val b = ByteArray(minOf(block.toLong(), size - at).toInt())
        var n = 0
        while (n < b.size) {
            val r = file.read(b, at + n, n, b.size - n)
            if (r <= 0) break
            n += r
        }
        return if (n == b.size) b else b.copyOf(n)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try { file.close() } catch (_: Exception) { }
    }

    companion object {
        const val STREAM = 256 * 1024
        /** For picking small pieces out of a file. */
        const val PEEK = 16 * 1024
    }
}
