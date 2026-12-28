package tonearm

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.coroutineContext

data class Source(val id: String, val label: String, val address: ShareAddress)

private class Found(val path: String, val folder: String, val name: String, val size: Long, val modified: Long)
private class Unread(val id: Long, val uri: Uri, val name: String, val size: Long)

/**
 * Songs on network shares. Reading tags over a network is slow, so files are listed first and usable by name at once;
 * tags and covers follow in the background and are kept in the database, which also lets the library open offline.
 *
 * This talks SMB itself. Going through a documents provider (CIFS Documents Provider) hands out proxy file descriptors,
 * and overlapping reads on those locked up Android's storage service until the whole system restarted.
 */
object Remote {
    var sources by mutableStateOf<List<Source>>(emptyList()); private set
    /** What the scan is doing, or why it stopped. */
    var status by mutableStateOf<String?>(null); private set
    /** What the add dialog starts with. */
    var lastServer: String
        get() = Store.prefs.getString("lastServer", "").orEmpty()
        set(v) = Store.prefs.edit { putString("lastServer", v) }
    var lastFolder: String
        get() = Store.prefs.getString("lastFolder", "").orEmpty()
        set(v) = Store.prefs.edit { putString("lastFolder", v) }

    private const val WAITING = "On mobile data. Songs play, and the remaining tags are read on Wi-Fi."
    private val playable = setOf("mp3", "flac", "ogg", "oga", "opus", "m4a", "m4b", "aac", "wav", "mka")
    private val io = Dispatchers.IO.limitedParallelism(4)
    private lateinit var app: Context
    lateinit var kept: KeptSongs; private set
    private var job: Job? = null
    private val shares = HashMap<String, SmbShare>()

    fun init(context: Context) {
        app = context
        // Up to 10 GB, but always leaving the phone 5 GB of free space.
        val dir = File(context.noBackupFilesDir, "songs")
        kept = KeptSongs(dir) { now -> minOf(10_000_000_000L, now + dir.usableSpace - 5_000_000_000L) }
        costly = context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
        // Version 1.2 went through documents providers; give that access back.
        for (p in context.contentResolver.persistedUriPermissions)
            context.contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        sources = (Store.prefs.getStringSet("shares", null) ?: emptySet()).sorted().mapNotNull(::load)
        // Tags wait for Wi-Fi, so carry on when it comes back.
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) {
                val was = costly
                costly = !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (was && !costly) Hub.scope.launch { scanIfDue() }
            }
        })
    }

    private fun load(id: String): Source? = try {
        val j = JSONObject(Store.prefs.getString("share:$id", null) ?: return null)
        Source(id, j.getString("label"), ShareAddress(j.getString("host"), j.getInt("port"), j.getString("folder"), j.getString("user"), Vault.open(j.getString("secret"))))
    } catch (e: Exception) {
        // For example a backup restored to another phone, where the key that locked the password doesn't exist.
        android.util.Log.w("Wavelet", "Can't read a saved share", e)
        null
    }

    /** Logs in and lists the folder before saving anything. Returns what went wrong, or null. */
    suspend fun add(address: ShareAddress): String? = withContext(Dispatchers.IO) {
        if (address.host.isEmpty()) return@withContext "Enter the server's address"
        if (address.folder.isEmpty()) return@withContext "Enter the folder, starting with the share's name"
        try {
            SmbShare(address).use { it.list("") }
        } catch (e: FileNotFoundException) {
            return@withContext "The share ${address.share} has no folder called ${address.inside}"
        } catch (e: RefusedException) {
            return@withContext e.message
        } catch (e: Exception) {
            android.util.Log.w("Wavelet", "Connecting failed", e)
            return@withContext "Can't reach ${address.host}. Is WireGuard connected?"
        }
        val old = sources.find { it.address.host == address.host && it.address.port == address.port && it.address.folder == address.folder }
        val base = "${address.folder.substringAfterLast('/')} (network)"
        val label = old?.label ?: generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { l -> sources.none { it.label == l } }
        val id = old?.id ?: java.util.UUID.randomUUID().toString().take(8)
        val json = JSONObject().put("label", label).put("host", address.host).put("port", address.port).put("folder", address.folder)
            .put("user", address.user).put("secret", Vault.lock(address.password))
        Store.prefs.edit {
            putString("share:$id", json.toString()); putStringSet("shares", sources.map { it.id }.toSet() + id)
        }
        withContext(Dispatchers.Main) {
            synchronized(shares) { shares.remove(id) }?.let { s -> launch(Dispatchers.IO) { s.close() } }
            sources = sources.filter { it.id != id } + Source(id, label, address)
            scan()
        }
        null
    }

    fun remove(s: Source) {
        job?.cancel()
        status = null
        sources = sources - s
        Store.prefs.edit { remove("share:${s.id}"); putStringSet("shares", sources.map { it.id }.toSet()) }
        Hub.scope.launch {
            withContext(Dispatchers.IO) {
                synchronized(shares) { shares.remove(s.id) }?.close()
                Store.db.delete("remote", "source = ?", arrayOf(s.id))
            }
            Library.rescan()
        }
    }

    fun isRemote(uri: Uri) = uri.scheme == "smb"
    fun sourceOf(t: Track) = t.remote?.let { r -> val id = Uri.parse(r).host; sources.find { it.id == id } }
    private fun uriOf(source: String, path: String): Uri = Uri.Builder().scheme("smb").authority(source).path(path).build()

    private fun share(id: String): SmbShare = synchronized(shares) {
        shares.getOrPut(id) { SmbShare(sources.find { it.id == id }?.address ?: throw FileNotFoundException("This network folder was removed")) }
    }

    fun openFile(uri: Uri, block: Int = SmbFile.STREAM, size: Long? = null): SmbFile =
        share(uri.host.orEmpty()).open(uri.path.orEmpty().trimStart('/'), block, size)

    /** Size and time of change, as last listed. */
    private fun listed(uri: Uri): Pair<Long, Long>? =
        Store.db.rawQuery("SELECT size, modified FROM remote WHERE source = ? AND doc = ?", arrayOf(uri.host.orEmpty(), uri.path.orEmpty().trimStart('/')))
            .use { if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null }

    /** The same file on the phone itself, if there is one. */
    fun twin(uri: Uri): Uri? = listed(uri)?.let { Library.twin(uri.lastPathSegment.orEmpty(), it.first) }

    fun isKept(uri: Uri) = listed(uri)?.let { (size, modified) -> kept.complete("$uri|$size|$modified", size) } ?: false

    /** For playing: what is downloaded stays on the phone, and what is there already isn't downloaded. */
    fun openKept(uri: Uri): SongBytes {
        val (size, modified) = listed(uri) ?: return openFile(uri)
        return KeptFile(kept.open("$uri|$size|$modified", size)) {
            val f = openFile(uri, KeptSongs.CHUNK)
            if (f.size != size) {
                // Changed since the last scan. Note the new size, so that the player's next try starts afresh.
                f.close()
                Store.db.update("remote", ContentValues().apply { put("size", f.size); put("read", 0) }, "source = ? AND doc = ?",
                    arrayOf(uri.host.orEmpty(), uri.path.orEmpty().trimStart('/')))
                throw IOException("The file was changed")
            }
            f
        }
    }

    /** The same file in the form Android's tag reader and decoders take. */
    fun open(f: SongBytes): MediaDataSource {
        return object : MediaDataSource(), Watched {
            override var broke: IOException? = null
            override fun getSize() = f.size
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
                try { f.read(position, buffer, offset, size) } catch (e: IOException) { broke = e; throw e }
            override fun close() = f.close()
        }
    }

    /** The cover from the file's tag, downloading little else. Throws when the network fails; null when there is none. */
    fun picture(uri: Uri, keep: Boolean): ByteArray? {
        fun file() = if (keep) openKept(uri) else openFile(uri, 64 * 1024)
        if (uri.path.orEmpty().endsWith(".mp3", true)) file().use { f ->
            readMp3(f.size, f::bytes)?.let { t -> return t.picture?.let { f.bytes(it.first, (it.last - it.first + 1).toInt()) } }
        }
        return open(file()).use { data -> MediaMetadataRetriever().use { r ->
            try { r.setDataSource(data) } catch (_: RuntimeException) { (data as Watched).broke?.let { throw it }; return null }
            r.embeddedPicture
        } }
    }

    suspend fun reachable(s: Source): Boolean = withContext(Dispatchers.IO) {
        try { share(s.id).list(""); true } catch (_: Exception) { false }
    }

    /** True on mobile data, also through a VPN, which passes on what the network under it costs. */
    fun metered() = costly
    @Volatile private var costly = false

    /** Looks for new files on opening the app, but not more than twice a day. */
    fun scanIfDue() {
        if (sources.isEmpty() || job?.isActive == true) return
        val unread = Store.db.rawQuery("SELECT 1 FROM remote WHERE read = 0 LIMIT 1", null).use { it.moveToFirst() } ||
            Library.data?.byKey?.values?.any { it.remote != null && Tags.isNew(it) } == true
        if (metered()) { if (unread) status = WAITING; return }
        if (unread || System.currentTimeMillis() - Store.prefs.getLong("scanned", 0) > 12 * 3_600_000L) scan()
    }

    fun scan() {
        job?.cancel()
        if (sources.isEmpty()) return
        job = Hub.scope.launch {
            var trouble: String? = null
            try {
                for (s in sources) {
                    status = "Looking through ${s.label}"
                    try {
                        list(s)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("Wavelet", "Listing ${s.label} failed", e)
                        trouble = if (e is RefusedException) "${s.label}: ${e.message}" else "Can't reach ${s.label}. Songs already found stay listed."
                    }
                    Library.rescan()
                }
                if (trouble == null) Store.prefs.edit { putLong("scanned", System.currentTimeMillis()) }
                if (trouble == null) trouble = readTags()
                if (trouble == null) trouble = readDetails()
            } finally {
                if (coroutineContext[Job] == job) status = trouble
            }
        }
    }

    private suspend fun <T> retry(block: () -> T): T {
        repeat(3) { n ->
            try {
                return withContext(io) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RefusedException) {
                throw e
            } catch (_: Exception) {
                delay(1000L * (n + 1))
            }
        }
        return withContext(io) { block() }
    }

    /** Walks the whole folder tree. Songs are only dropped from the library after a complete walk. */
    private suspend fun list(s: Source) = coroutineScope {
        val found = ArrayList<Found>()
        var level = listOf("")
        while (level.isNotEmpty()) {
            level = level.map { dir ->
                async {
                    val all = retry { share(s.id).list(dir) }.filter { !it.name.startsWith(".") }
                    fun path(name: String) = if (dir.isEmpty()) name else "$dir/$name"
                    val files = all.filter { !it.dir && it.name.substringAfterLast('.', "").lowercase() in playable }
                    val n = synchronized(found) {
                        files.mapTo(found) { Found(path(it.name), if (dir.isEmpty()) s.label else "${s.label}/$dir", it.name, it.size, it.modified) }.size
                    }
                    status = "Looking through ${s.label}: ${songs(n)}"
                    all.filter { it.dir }.map { path(it.name) }
                }
            }.awaitAll().flatten()
        }
        withContext(Dispatchers.IO) { save(s, found) }
    }

    private fun save(s: Source, found: List<Found>) {
        val known = HashMap<String, Triple<Long, Long, Long>>()
        Store.db.rawQuery("SELECT doc, id, size, modified FROM remote WHERE source = ?", arrayOf(s.id)).use {
            while (it.moveToNext()) known[it.getString(0)] = Triple(it.getLong(1), it.getLong(2), it.getLong(3))
        }
        Store.db.beginTransaction()
        try {
            for (f in found) {
                val old = known.remove(f.path)
                if (old != null && old.second == f.size && old.third == f.modified) continue
                val (artist, title) = nameParts(f.name)
                val v = ContentValues().apply {
                    put("source", s.id); put("doc", f.path); put("folder", f.folder); put("name", f.name); put("size", f.size)
                    put("modified", f.modified); put("title", title); put("artist", artist); put("read", 0)
                }
                if (old == null) Store.db.insert("remote", null, v) else Store.db.update("remote", v, "id = ?", arrayOf(old.first.toString()))
            }
            for (gone in known.values) Store.db.delete("remote", "id = ?", arrayOf(gone.first.toString()))
            Store.db.setTransactionSuccessful()
        } finally {
            Store.db.endTransaction()
        }
    }

    /** Returns why it stopped part-way, or null when all are read. The next scan picks up the rest. */
    private suspend fun readTags(): String? {
        val todo = ArrayDeque<Unread>()
        withContext(Dispatchers.IO) {
            Store.db.rawQuery("SELECT id, source, doc, name, size FROM remote WHERE read = 0 ORDER BY folder, name", null).use {
                while (it.moveToNext()) if (sources.any { s -> s.id == it.getString(1) })
                    todo += Unread(it.getLong(0), uriOf(it.getString(1), it.getString(2)), it.getString(3), it.getLong(4))
            }
        }
        withContext(Dispatchers.IO) { copyFromPhone(todo) }
        var shown = System.currentTimeMillis()
        val trouble = through(todo, "Reading tags") { u ->
            val tags = withContext(io) { tagsOf(u) }
            // A file that is there but can't be read keeps its name and isn't tried again until it changes.
            withContext(Dispatchers.IO) {
                Store.db.update("remote", (tags ?: ContentValues()).apply { put("read", if (tags == null) 2 else 1) }, "id = ?", arrayOf(u.id.toString()))
            }
            if (System.currentTimeMillis() - shown > 15_000) { shown = System.currentTimeMillis(); Library.rescan() }
        }
        Library.rescan()
        return trouble
    }

    /** Saves everything else the files' tags say. This comes last, as the library is complete without it. */
    private suspend fun readDetails(): String? =
        through(withContext(Dispatchers.IO) { ArrayDeque(tracks().filter(Tags::isNew)) }, "Saving song details") { t ->
            Tags.save(listOf(t to withContext(io) {
                Tags.read(Library.twin(t.fileName, t.size)?.let(Tags::openPhone) ?: openFile(Uri.parse(t.remote), SmbFile.PEEK, t.size))
            }))
        }

    /** Works through files on the network. Returns why it stopped part-way, or null when all are done. */
    private suspend fun <T> through(todo: ArrayDeque<T>, doing: String, work: suspend (T) -> Unit): String? = coroutineScope {
        val total = todo.size
        val done = AtomicInteger()
        var misses = 0
        // Two at a time: a small router's drive has to serve the music as well.
        List(2) {
            async {
                while (misses < 6 && !metered()) {
                    val u = synchronized(todo) { todo.removeFirstOrNull() } ?: break
                    try {
                        work(u)
                        misses = 0
                    } catch (_: FileNotFoundException) {
                        continue
                    } catch (e: IOException) {
                        // Servers can freeze for a minute while a drive wakes up. Put the song back and give it time.
                        android.util.Log.w("Wavelet", "Waiting for the server: ${e.message}")
                        misses++
                        synchronized(todo) { todo.addLast(u) }
                        status = "Waiting for the server: ${done.get()} of $total songs read"
                        delay(10_000)
                        continue
                    }
                    status = "$doing: ${done.incrementAndGet()} of $total"
                }
            }
        }.awaitAll()
        coroutineContext.ensureActive()
        when {
            synchronized(todo) { todo.isEmpty() } -> null
            metered() -> WAITING
            else -> "The network went away. The rest is read next time you open Wavelet."
        }
    }

    /** Songs that are also on the phone have their tags there already. */
    private fun copyFromPhone(todo: ArrayDeque<Unread>) {
        val phone = Library.onPhone().associateBy { it.fileName to it.size }
        Store.db.beginTransaction()
        try {
            todo.removeAll { u ->
                val t = phone[u.name to u.size] ?: return@removeAll false
                Store.db.update("remote", ContentValues().apply {
                    put("title", t.title); put("artist", t.artist); put("album", t.album); put("album_artist", t.albumArtist); put("genre", t.genre)
                    put("year", t.year); put("number", t.number); put("disc", t.disc); put("duration", t.duration); put("bitrate", t.bitrate); put("read", 1)
                }, "id = ?", arrayOf(u.id.toString()))
                true
            }
            Store.db.setTransactionSuccessful()
        } finally {
            Store.db.endTransaction()
        }
    }

    private fun mp3TagsOf(u: Unread): ContentValues? = openFile(u.uri, SmbFile.PEEK, u.size).use { f ->
        val t = readMp3(u.size, f::bytes) ?: return null
        val (artist, title) = nameParts(u.name)
        ContentValues().apply {
            put("title", t.title?.let(::fixMojibake) ?: title); put("artist", t.artist?.let(::fixMojibake) ?: artist); put("album", t.album?.let(::fixMojibake))
            put("album_artist", t.albumArtist?.let(::fixMojibake)); put("genre", t.genre?.let(::fixMojibake)); put("year", t.year); put("number", t.number)
            put("disc", t.disc); put("duration", t.duration); put("bitrate", t.bitrate)
        }
    }

    /** Null when the file itself can't be read as music. Throws when the network or server failed. */
    private fun tagsOf(u: Unread): ContentValues? = try {
        (if (u.name.endsWith(".mp3", true)) mp3TagsOf(u) else null) ?: open(openFile(u.uri, 64 * 1024)).use { data ->
            MediaMetadataRetriever().use { r ->
                try { r.setDataSource(data) } catch (e: RuntimeException) { (data as Watched).broke?.let { throw it }; throw e }
                fun text(k: Int) = r.extractMetadata(k)?.trim()?.takeIf { it.isNotEmpty() }?.let(::fixMojibake)
                val duration = text(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                Art.keep(u.uri, r.embeddedPicture)
                val (artist, title) = nameParts(u.name)
                ContentValues().apply {
                    put("title", text(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: title)
                    put("artist", text(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: artist)
                    put("album", text(MediaMetadataRetriever.METADATA_KEY_ALBUM))
                    put("album_artist", text(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))
                    put("genre", text(MediaMetadataRetriever.METADATA_KEY_GENRE))
                    put("year", yearOf(text(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: text(MediaMetadataRetriever.METADATA_KEY_DATE)))
                    put("number", leadingInt(text(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)))
                    put("disc", leadingInt(text(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)))
                    put("duration", duration)
                    put("bitrate", text(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: if (duration > 0) (u.size * 8000 / duration).toInt() else 0)
                }
            }
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("Wavelet", "No tags for ${u.name}", e)
        null
    }

    /** What Android's reader knows about files in other formats, such as M4A and FLAC. */
    fun basicTags(f: SongBytes): FileTags = open(f).let { data -> MediaMetadataRetriever().use { r ->
        try { r.setDataSource(data) } catch (e: RuntimeException) { (data as Watched).broke?.let { throw it }; throw e }
        FileTags(basic.mapNotNull { (key, name) -> r.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }?.let { name to fixMojibake(it) } }, 0)
    } }

    private val basic = listOf(
        MediaMetadataRetriever.METADATA_KEY_TITLE to "Title", MediaMetadataRetriever.METADATA_KEY_ARTIST to "Artist",
        MediaMetadataRetriever.METADATA_KEY_ALBUM to "Album", MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST to "Album artist",
        MediaMetadataRetriever.METADATA_KEY_GENRE to "Genre", MediaMetadataRetriever.METADATA_KEY_YEAR to "Year", MediaMetadataRetriever.METADATA_KEY_DATE to "Date",
        MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER to "Track", MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER to "Disc",
        MediaMetadataRetriever.METADATA_KEY_COMPOSER to "Composer", MediaMetadataRetriever.METADATA_KEY_AUTHOR to "Author",
        MediaMetadataRetriever.METADATA_KEY_WRITER to "Writer", MediaMetadataRetriever.METADATA_KEY_COMPILATION to "Compilation",
    )

    fun tracks(): List<Track> {
        val live = sources.map { it.id }.toSet()
        val out = ArrayList<Track>()
        Store.db.rawQuery("SELECT id, source, doc, folder, name, size, modified, title, artist, album, album_artist, genre, year, disc, number, duration, bitrate FROM remote", null).use { q ->
            while (q.moveToNext()) {
                if (q.getString(1) !in live) continue
                val folder = q.getString(3); val name = q.getString(4)
                out += Track(
                    // Negative, so it can't meet a MediaStore id.
                    id = -q.getLong(0), key = "$folder/$name", folder = folder, fileName = name,
                    title = q.getString(7), artist = q.getString(8) ?: "Unknown artist", album = q.getString(9) ?: folder.substringAfterLast('/'),
                    albumArtist = q.getString(10), genre = q.getString(11), year = q.getInt(12), disc = q.getInt(13), number = q.getInt(14),
                    duration = q.getLong(15), added = q.getLong(6) / 1000, bitrate = q.getInt(16), size = q.getLong(5),
                    remote = uriOf(q.getString(1), q.getString(2)).toString(), changed = q.getLong(6),
                )
            }
        }
        return out
    }

    /** "doc" is the path inside the picked folder. */
    const val TABLE = "CREATE TABLE remote(id INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT NOT NULL, doc TEXT NOT NULL, folder TEXT NOT NULL, " +
        "name TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, title TEXT NOT NULL, artist TEXT, album TEXT, album_artist TEXT, genre TEXT, " +
        "year INTEGER DEFAULT 0, disc INTEGER DEFAULT 0, number INTEGER DEFAULT 0, duration INTEGER DEFAULT 0, bitrate INTEGER DEFAULT 0, " +
        "read INTEGER NOT NULL DEFAULT 0, UNIQUE(source, doc))"
}

/** Android's parsers report a lost connection as a bad file; this tells the two apart. */
private interface Watched { val broke: IOException? }

/** Locks passwords with a key that never leaves this phone's secure hardware. */
private object Vault {
    /** The app's earlier name. Changing it would lose the saved passwords. */
    private const val NAME = "waveley-shares"
    private const val METHOD = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(NAME, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun lock(text: String): String {
        val c = Cipher.getInstance(METHOD).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    fun open(locked: String): String {
        val b = Base64.decode(locked, Base64.NO_WRAP)
        val c = Cipher.getInstance(METHOD).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        return String(c.doFinal(b, 12, b.size - 12))
    }
}

/** Feeds the player: network songs from the share, everything else the usual way. */
@androidx.annotation.OptIn(UnstableApi::class)
class SongDataSource(private val local: DataSource) : DataSource {
    private val smb = SmbDataSource()
    private var now: DataSource = local

    override fun addTransferListener(l: TransferListener) { local.addTransferListener(l); smb.addTransferListener(l) }
    override fun open(spec: DataSpec): Long {
        now = local
        if (!Remote.isRemote(spec.uri)) return local.open(spec)
        Remote.twin(spec.uri)?.let { twin ->
            // The twin may have been deleted a moment ago; then the network has to do.
            try { return local.open(spec.withUri(twin)) } catch (_: IOException) { try { local.close() } catch (_: IOException) { } }
        }
        now = smb
        return smb.open(spec)
    }
    override fun read(b: ByteArray, offset: Int, length: Int) = now.read(b, offset, length)
    override fun getUri() = now.uri
    override fun getResponseHeaders() = now.responseHeaders
    override fun close() = now.close()

    class Factory(context: Context) : DataSource.Factory {
        private val local = DefaultDataSource.Factory(context)
        override fun createDataSource(): DataSource = SongDataSource(local.createDataSource())
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class SmbDataSource : BaseDataSource(true) {
    private var file: SongBytes? = null
    private var at: Uri? = null
    private var position = 0L
    private var left = 0L

    override fun open(spec: DataSpec): Long {
        at = spec.uri
        transferInitializing(spec)
        val f = Remote.openKept(spec.uri)
        file = f
        if (spec.position > f.size) throw EOFException("Past the end")
        position = spec.position
        left = if (spec.length != C.LENGTH_UNSET.toLong()) spec.length else f.size - position
        transferStarted(spec)
        return left
    }

    override fun read(b: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left <= 0) return C.RESULT_END_OF_INPUT
        val n = file!!.read(position, b, offset, minOf(length.toLong(), left).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        position += n
        left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri() = at
    override fun close() {
        at = null
        val f = file ?: return
        file = null
        f.close()
        transferEnded()
    }
}
