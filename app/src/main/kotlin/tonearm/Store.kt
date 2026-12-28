package tonearm

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.core.content.edit
import java.util.concurrent.Executors

/** @param rating stars given here; 0 when none were, so the file's own count; and -1 when they were cleared. */
data class Stat(val rating: Int = 0, val plays: Int = 0, val last: Long = 0)
data class Playlist(val id: Long, val name: String, val keys: List<String>)

/** Ratings, play counts and playlists. Held in memory for the UI; every change is written through on one thread. */
object Store {
    val stats = mutableStateMapOf<String, Stat>()
    val playlists = mutableStateListOf<Playlist>()
    lateinit var prefs: SharedPreferences
        private set

    lateinit var db: SQLiteDatabase
        private set
    private val writer = Executors.newSingleThreadExecutor()

    fun init(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        db = object : SQLiteOpenHelper(context, "tonearm.db", null, 5) {
            override fun onCreate(d: SQLiteDatabase) {
                d.execSQL("CREATE TABLE stat(key TEXT PRIMARY KEY, rating INTEGER NOT NULL, plays INTEGER NOT NULL, last INTEGER NOT NULL)")
                d.execSQL("CREATE TABLE playlist(id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
                d.execSQL("CREATE TABLE item(playlist INTEGER NOT NULL, pos INTEGER NOT NULL, key TEXT NOT NULL, PRIMARY KEY(playlist, pos))")
                d.execSQL(Remote.TABLE)
                d.execSQL(Tags.TABLE)
            }
            override fun onUpgrade(d: SQLiteDatabase, old: Int, new: Int) { 
                d.execSQL(Tags.TABLE)
                if (old == 4) return
                // Version 3 gave up on songs when the server merely froze.
                if (old == 3) return d.execSQL("UPDATE remote SET read = 0 WHERE read = 2")
                // Version 2 listed songs through a documents provider; their addresses mean nothing now.
                d.execSQL("DROP TABLE IF EXISTS remote")
                d.execSQL(Remote.TABLE)
             }
        }.writableDatabase
        db.rawQuery("SELECT key, rating, plays, last FROM stat", null).use {
            while (it.moveToNext()) stats[it.getString(0)] = Stat(it.getInt(1), it.getInt(2), it.getLong(3))
        }
        val items = HashMap<Long, MutableList<String>>()
        db.rawQuery("SELECT playlist, key FROM item ORDER BY playlist, pos", null).use {
            while (it.moveToNext()) items.getOrPut(it.getLong(0)) { mutableListOf() } += it.getString(1)
        }
        db.rawQuery("SELECT id, name FROM playlist ORDER BY name COLLATE NOCASE", null).use {
            while (it.moveToNext()) playlists += Playlist(it.getLong(0), it.getString(1), items[it.getLong(0)].orEmpty())
        }
    }

    /** Stars given in the app win over those in the file's tag. */
    fun rating(key: String): Int = when (val own = stats[key]?.rating ?: 0) { 0 -> Tags.ratings[key] ?: 0; -1 -> 0; else -> own }
    fun rate(key: String, stars: Int) = put(key, (stats[key] ?: Stat()).copy(rating = if (stars == 0) -1 else stars))
    fun countPlay(key: String) = (stats[key] ?: Stat()).let {
        put(key, it.copy(plays = it.plays + 1, last = System.currentTimeMillis()))
    }

    private fun put(key: String, s: Stat) {
        stats[key] = s
        writer.execute {
            db.insertWithOnConflict("stat", null, ContentValues().apply {
                put("key", key); put("rating", s.rating); put("plays", s.plays); put("last", s.last)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun createPlaylist(name: String, keys: List<String> = emptyList()) =
        save(Playlist((playlists.maxOfOrNull { it.id } ?: 0) + 1, name, keys))

    fun addTo(id: Long, keys: List<String>) = playlists.find { it.id == id }?.let { save(it.copy(keys = it.keys + keys)) }

    fun save(p: Playlist) {
        val i = playlists.indexOfFirst { it.id == p.id }
        if (i >= 0) playlists[i] = p else playlists += p
        writer.execute {
            db.beginTransaction()
            try {
                db.execSQL("INSERT OR REPLACE INTO playlist(id, name) VALUES(?, ?)", arrayOf<Any>(p.id, p.name))
                db.execSQL("DELETE FROM item WHERE playlist = ?", arrayOf<Any>(p.id))
                p.keys.forEachIndexed { n, k -> db.execSQL("INSERT INTO item VALUES(?, ?, ?)", arrayOf<Any>(p.id, n, k)) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun deletePlaylist(id: Long) {
        playlists.removeAll { it.id == id }
        writer.execute {
            db.execSQL("DELETE FROM item WHERE playlist = ?", arrayOf<Any>(id))
            db.execSQL("DELETE FROM playlist WHERE id = ?", arrayOf<Any>(id))
        }
    }

    fun folderOverride(folder: String): Boolean? =
        if (prefs.contains("folder:$folder")) prefs.getBoolean("folder:$folder", true) else null

    fun setFolderVisible(folder: String, visible: Boolean) = prefs.edit { putBoolean("folder:$folder", visible) }
}
