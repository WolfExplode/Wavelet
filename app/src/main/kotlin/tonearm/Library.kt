package tonearm

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class Track(
    val id: Long,
    /** Folder plus file name. MediaStore ids change on a rescan, so ratings and playlists are stored against this. */
    val key: String,
    val folder: String,
    val fileName: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String?,
    val genre: String?,
    val year: Int,
    val disc: Int,
    val number: Int,
    val duration: Long,
    val added: Long,
    val bitrate: Int,
    val size: Long,
    /** smb:// address for songs on a network share; null for songs in the phone's own media index. */
    val remote: String? = null,
    /** When the file last changed. */
    val changed: Long = 0,
) {
    val uri: Uri by lazy { remote?.let(Uri::parse) ?: ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id) }
    val artists: List<String> by lazy { splitArtists(artist) }
    val artistLine: String get() = artists.joinToString(", ")
    val titleKey: String by lazy { sortKey(title) }
    val fileKey: String by lazy { sortKey(fileName) }
    val haystack: String by lazy { "$title\n$artist\n$album\n$fileName".lowercase() }
}

enum class GroupKind(val label: String) { ALBUM("Albums"), ARTIST("Artists"), GENRE("Genres"), YEAR("Years") }

data class Group(val kind: GroupKind, val key: String, val name: String, val detail: String, val tracks: List<Track>)

class Folder(val path: String, val name: String, val children: List<Folder>, val tracks: List<Track>) {
    /** This folder's songs, then each subfolder's. */
    val all: List<Track> = tracks + children.flatMap { it.all }
    fun find(p: String): Folder? = if (p == path) this else children.firstNotNullOfOrNull { it.find(p) }
}

/** Builds the folder tree, then skips leading folders that hold nothing but one subfolder. */
fun buildFolders(tracks: List<Track>): Folder {
    class Node { val kids = sortedMapOf<String, Node>(compareBy({ sortKey(it) }, { it })); val own = mutableListOf<Track>() }
    val root = Node()
    for (t in tracks) {
        var n = root
        for (part in t.folder.split('/')) if (part.isNotEmpty()) n = n.kids.getOrPut(part) { Node() }
        n.own += t
    }
    fun freeze(n: Node, path: String, name: String): Folder = Folder(
        path, name,
        n.kids.map { (k, v) -> freeze(v, if (path.isEmpty()) k else "$path/$k", k) },
        n.own.sortedBy { it.fileKey },
    )
    var top = freeze(root, "", "Folders")
    while (top.tracks.isEmpty() && top.children.size == 1) top = top.children[0]
    return top
}

/** A song that is both on the phone and in a picked folder is listed once, and the phone's copy plays. */
fun withoutCopies(all: List<Track>): List<Track> {
    val here = all.filter { it.remote == null }.mapTo(HashSet()) { it.fileName to it.size }
    return all.filter { it.remote == null || (it.fileName to it.size) !in here }
}

/** @param all every song, copies included: the folder views show each place complete. */
class LibraryData(all: List<Track>) {
    val tracks = withoutCopies(all)
    val byKey = all.associateBy { it.key }
    /** The phone's folders, then one tree per picked folder with its label. */
    val folders = buildFolders(all.filter { it.remote == null })
    val picked: List<Pair<String, Folder>> = all.filter { it.remote != null }.groupBy { it.folder.substringBefore('/') }.map { (label, t) -> label to buildFolders(t) }

    fun folder(path: String): Folder? = folders.find(path) ?: picked.firstNotNullOfOrNull { it.second.find(path) }

    private val albums = tracks.groupBy { albumKey(it) }.map { (k, v) ->
        val sorted = v.sortedWith(compareBy({ it.disc }, { it.number }, { it.fileKey }))
        val artists = v.map { it.artistLine }.distinct()
        Group(GroupKind.ALBUM, k, v[0].album, v[0].albumArtist ?: artists.singleOrNull() ?: "Various artists", sorted)
    }.sortedBy { sortKey(it.name) }

    private val artists = named(GroupKind.ARTIST) { it.artists }
    private val genres = named(GroupKind.GENRE) { listOfNotNull(it.genre) }
    private val years = named(GroupKind.YEAR) { if (it.year > 0) listOf(it.year.toString()) else emptyList() }.reversed()

    private fun named(kind: GroupKind, names: (Track) -> List<String>): List<Group> {
        val map = LinkedHashMap<String, Pair<String, MutableList<Track>>>()
        for (t in tracks) for (n in names(t)) map.getOrPut(n.lowercase()) { n to mutableListOf() }.second += t
        return map.map { (k, v) ->
            Group(kind, k, v.first, songs(v.second.size), v.second.sortedWith(compareBy({ sortKey(it.album) }, { it.disc }, { it.number }, { it.titleKey })))
        }.sortedBy { sortKey(it.name) }
    }

    fun groups(kind: GroupKind) = when (kind) {
        GroupKind.ALBUM -> albums
        GroupKind.ARTIST -> artists
        GroupKind.GENRE -> genres
        GroupKind.YEAR -> years
    }

    fun group(kind: GroupKind, key: String) = groups(kind).find { it.key == key }

    companion object {
        /** Without an album artist, equal album names in different folders stay apart. */
        fun albumKey(t: Track) = "${t.album.lowercase()}\n${t.albumArtist?.lowercase() ?: t.folder}"
    }
}

object Library {
    var data by mutableStateOf<LibraryData?>(null)
        private set
    /** Every folder with audio in it and its song count, including hidden ones. */
    var allFolders by mutableStateOf<List<Pair<String, Int>>>(emptyList())
        private set

    /** Every song on the phone by file name and size, hidden ones too, so that a network song can play from its twin here. */
    @Volatile private var twins = emptyMap<Pair<String, Long>, Uri>()
    fun twin(fileName: String, size: Long): Uri? = twins[fileName to size]

    private lateinit var app: Context
    private val lock = Mutex()
    private var pending: Job? = null
    private var watching = false

    fun init(context: Context) { app = context }

    suspend fun ensure(): LibraryData = data ?: rescan()

    suspend fun rescan(): LibraryData = lock.withLock {
        val (built, folders) = withContext(Dispatchers.IO) {
            val everything = query()
            twins = everything.associate { (it.fileName to it.size) to it.uri }
            val visible = if (Store.prefs.getBoolean("local", true)) everything.filter { folderVisible(it.folder) } else emptyList()
            LibraryData((visible + Remote.tracks()).sortedBy { it.titleKey }) to everything.groupingBy { it.folder }.eachCount().toList().sortedBy { sortKey(it.first) }
        }
        allFolders = folders
        data = built
        Hub.refresh(built.byKey)
        watch()
        Hub.scope.launch { Tags.importPhone(built.byKey.values) }
        built
    }

    fun rescanSoon(wait: Long = 0) {
        pending?.cancel()
        pending = Hub.scope.launch { delay(wait); rescan() }
    }

    /** Music lives under Music/; voice recordings and note attachments start hidden. Settings can override either way. */
    fun folderVisible(folder: String): Boolean = Store.folderOverride(folder)
        ?: (folder.startsWith("Music") && !folder.contains(Regex("record(er|ing)s?\\b", RegexOption.IGNORE_CASE)))

    private fun watch() {
        if (watching) return
        watching = true
        app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = rescanSoon(3000)
            })
    }

    fun onPhone() = query()

    private fun query(): List<Track> {
        val c = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf("_id", "relative_path", "_display_name", "title", "artist", "album", "album_artist",
            "genre", "year", "track", "duration", "date_added", "bitrate", "_size", "date_modified")
        val out = ArrayList<Track>()
        if (!canReadPhone(app)) return out
        app.contentResolver.query(c, columns, "is_music=1 AND duration>0", null, null)?.use { q ->
            fun text(i: Int) = q.getString(i)?.trim()?.takeIf { it.isNotEmpty() && it != "<unknown>" }?.let(::fixMojibake)
            while (q.moveToNext()) {
                val folder = q.getString(1).orEmpty().trim('/')
                val file = q.getString(2) ?: continue
                val number = q.getInt(9)
                out += Track(
                    id = q.getLong(0), key = "$folder/$file", folder = folder, fileName = file,
                    title = text(3) ?: file.substringBeforeLast('.'),
                    artist = text(4) ?: "Unknown artist",
                    album = text(5) ?: folder.substringAfterLast('/'),
                    albumArtist = text(6), genre = text(7), year = q.getInt(8),
                    disc = number / 1000, number = number % 1000,
                    duration = q.getLong(10), added = q.getLong(11), bitrate = q.getInt(12), size = q.getLong(13), changed = q.getLong(14),
                )
            }
        }
        return out
    }

    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    fun canReadPhone(c: Context) = c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
