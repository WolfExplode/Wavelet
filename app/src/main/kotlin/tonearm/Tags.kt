package tonearm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Everything the files' own tags say, saved with the library. Android's index leaves out ratings, comments, lyrics and
 * custom fields, so each file is opened once, and again only when it changes. The files are never written to.
 */
object Tags {
    const val TABLE = "CREATE TABLE IF NOT EXISTS tag(key TEXT PRIMARY KEY, stamp TEXT NOT NULL, rating INTEGER NOT NULL, fields TEXT NOT NULL)"

    /** Stars from the files, for songs that have any. */
    val ratings = mutableStateMapOf<String, Int>()
    private val stamps = ConcurrentHashMap<String, String>()
    private val lock = Mutex()
    private lateinit var app: Context

    fun init(context: Context) {
        app = context
        Store.db.rawQuery("SELECT key, stamp, rating FROM tag", null).use {
            while (it.moveToNext()) {
                stamps[it.getString(0)] = it.getString(1)
                if (it.getInt(2) > 0) ratings[it.getString(0)] = it.getInt(2)
            }
        }
    }

    private fun stampOf(t: Track) = "${t.size}|${t.changed}"
    fun isNew(t: Track) = stamps[t.key] != stampOf(t)

    /** Name and value of every saved field, in the file's order. */
    fun of(key: String): List<Pair<String, String>> =
        Store.db.rawQuery("SELECT fields FROM tag WHERE key = ?", arrayOf(key)).use { q ->
            if (!q.moveToFirst()) return emptyList()
            val a = JSONArray(q.getString(0))
            List(a.length()) { i -> a.getJSONArray(i).let { it.getString(0) to it.getString(1) } }
        }

    /** Throws when the file can't be reached. A file that is there but makes no sense simply has no tags. */
    fun read(f: SongBytes): FileTags = f.use {
        try {
            readFileTags(f::bytes) ?: Remote.basicTags(f)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Wavelet", "Unreadable tag", e)
            FileTags(emptyList(), 0)
        }
    }

    fun openPhone(uri: Uri): SongBytes = PhoneFile(app.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException("$uri"))

    suspend fun save(read: List<Pair<Track, FileTags>>) {
        withContext(Dispatchers.IO) {
            Store.db.beginTransaction()
            try {
                for ((t, tags) in read) Store.db.insertWithOnConflict("tag", null, ContentValues().apply {
                    put("key", t.key); put("stamp", stampOf(t)); put("rating", tags.rating)
                    put("fields", JSONArray(tags.fields.map { JSONArray(listOf(it.first, it.second)) }).toString())
                }, SQLiteDatabase.CONFLICT_REPLACE)
                Store.db.setTransactionSuccessful()
            } finally {
                Store.db.endTransaction()
            }
        }
        withContext(Dispatchers.Main) {
            for ((t, tags) in read) {
                stamps[t.key] = stampOf(t)
                if (tags.rating > 0) ratings[t.key] = tags.rating else ratings.remove(t.key)
            }
        }
    }

    /** Reads the phone's new and changed songs. Those on network shares follow at the end of a scan. */
    suspend fun importPhone(tracks: Collection<Track>) = lock.withLock {
        for (some in tracks.filter { it.remote == null && isNew(it) }.chunked(50)) save(withContext(Dispatchers.IO) {
            some.mapNotNull { t ->
                try {
                    t to read(openPhone(t.uri))
                } catch (e: Exception) {
                    // Deleted or moved a moment ago. The next look at the library tries again.
                    android.util.Log.w("Wavelet", "Can't open ${t.fileName}", e)
                    null
                }
            }
        })
    }
}

private class PhoneFile(private val file: ParcelFileDescriptor) : SongBytes {
    private val channel = FileInputStream(file.fileDescriptor).channel
    override val size = channel.size()
    override fun read(position: Long, into: ByteArray, offset: Int, count: Int) = channel.read(ByteBuffer.wrap(into, offset, count), position)
    override fun close() { channel.close(); file.close() }
}
