package tonearm

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.pow

/** Cover art, from the system's thumbnail for lists and from the file's own tag for the player. */
object Art {
    const val SMALL = 192
    const val LARGE = 1080
    private lateinit var app: Context
    private val cache = object : LruCache<String, Bitmap>(64 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private val missing = ConcurrentHashMap.newKeySet<Uri>()
    private val io = Dispatchers.IO.limitedParallelism(4)
    private val network = Dispatchers.IO.limitedParallelism(2)

    private lateinit var dir: File
    fun init(context: Context) { app = context; dir = File(context.cacheDir, "covers").apply { mkdirs() } }
    fun cached(uri: Uri, size: Int): Bitmap? = cache["$uri@$size"]
    fun known(uri: Uri) = uri in missing

    suspend fun load(uri: Uri, size: Int): Bitmap? {
        cached(uri, size)?.let { return it }
        if (uri in missing) return null
        // Its own lane, so a frozen server can't hold up covers that are on the phone.
        val here = if (Remote.isRemote(uri)) withContext(io) { Remote.twin(uri) } else uri
        return withContext(if (here == null) network else io) {
            val b = if (here == null) remote(uri, size)
                else (if (size > SMALL) embedded(here, size) else null) ?: thumbnail(here, size) ?: embedded(here, size)
            if (b != null) cache.put("$uri@$size", b)
            // An unreachable server says nothing about whether there is a cover.
            else if (here != null || kept(uri).exists()) missing += uri
            b
        }
    }

    // Covers from picked folders are kept as small files; an empty file means the song has none.
    private fun kept(uri: Uri) = File(dir, UUID.nameUUIDFromBytes(uri.toString().toByteArray()).toString())

    fun keep(uri: Uri, picture: ByteArray?) {
        val b = picture?.let { decode(it, SMALL) }
        kept(uri).outputStream().use { out -> b?.compress(Bitmap.CompressFormat.JPEG, 85, out) }
    }

    private fun remote(uri: Uri, size: Int): Bitmap? {
        val f = kept(uri)
        if (f.exists() && f.length() == 0L) return null
        if (size <= SMALL && f.exists()) return BitmapFactory.decodeFile(f.path)
        // On mobile data only the song being played gets its cover: that is part of the file and downloaded with it anyway.
        if (Remote.metered() && (size <= SMALL || size == LARGE && uri != Hub.current?.uri)) return if (f.exists()) BitmapFactory.decodeFile(f.path) else null
        return try {
            val p = Remote.picture(uri, keep = size > SMALL)
            if (!f.exists()) keep(uri, p)
            p?.let { decode(it, size) }
        } catch (_: Exception) {
            if (f.exists()) BitmapFactory.decodeFile(f.path) else null
        }
    }

    private fun thumbnail(uri: Uri, size: Int): Bitmap? =
        try { app.contentResolver.loadThumbnail(uri, Size(size, size), null) } catch (_: Exception) { null }

    private fun embedded(uri: Uri, size: Int): Bitmap? = try {
        MediaMetadataRetriever().use { r ->
            r.setDataSource(app, uri)
            r.embeddedPicture?.let { decode(it, size) }
        }
    } catch (_: Exception) { null }

    fun decode(bytes: ByteArray, size: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (minOf(o.outWidth, o.outHeight) / (sample * 2) >= size) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

/** Gives the media notification the same covers as the app. */
@OptIn(UnstableApi::class)
object ArtLoader : BitmapLoader {
    override fun supportsMimeType(mimeType: String) = mimeType.startsWith("image/")
    override fun decodeBitmap(data: ByteArray) = future { Art.decode(data, 640) }
    override fun loadBitmap(uri: Uri) = future { Art.load(uri, 640) }

    private fun future(block: suspend () -> Bitmap?): ListenableFuture<Bitmap> {
        val f = SettableFuture.create<Bitmap>()
        Hub.scope.launch(Dispatchers.IO) {
            try { f.set(block() ?: error("No cover")) } catch (e: Exception) { f.setException(e) }
        }
        return f
    }
}

/** Loudness outlines for the seek bar, decoded once per song and kept on disk. */
object Waveforms {
    const val BARS = 90
    private lateinit var dir: File
    private lateinit var resolver: ContentResolver

    fun init(context: Context) {
        dir = File(context.cacheDir, "waveforms").apply { mkdirs() }
        resolver = context.contentResolver
    }

    /** Returns [BARS] heights from 0 to 1, or null when the file can't be decoded. */
    suspend fun load(t: Track): FloatArray? = withContext(Dispatchers.IO) {
        val file = File(dir, "${t.key.hashCode().toUInt()}-${t.size}")
        if (file.length() == BARS.toLong()) return@withContext file.readBytes().let { b -> FloatArray(BARS) { (b[it].toInt() and 255) / 255f } }
        // The outline reads the whole file, which is not worth mobile data.
        if (t.remote != null && Remote.metered() && Remote.twin(t.uri) == null && !Remote.isKept(t.uri)) return@withContext null
        try {
            val raw = decode(t)
            val top = raw.max()
            if (top <= 0f) return@withContext null
            val bars = FloatArray(BARS) { (raw[it] / top).pow(1.4f) }
            file.writeBytes(ByteArray(BARS) { (bars[it] * 255).toInt().toByte() })
            bars
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("Wavelet", "No outline for ${t.fileName}", e)
            null
        }
    }

    private suspend fun decode(t: Track): FloatArray {
        val sum = DoubleArray(BARS)
        val n = IntArray(BARS)
        val x = MediaExtractor()
        var codec: MediaCodec? = null
        val here = if (t.remote != null) Remote.twin(t.uri) else t.uri
        val remote = if (here == null) Remote.open(Remote.openKept(t.uri)) else null
        try {
            if (remote != null) x.setDataSource(remote) else resolver.openFileDescriptor(here!!, "r")!!.use { x.setDataSource(it.fileDescriptor) }
            val track = (0 until x.trackCount).first { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            x.selectTrack(track)
            val format = x.getTrackFormat(track)
            val total = format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1)
            fun bar(us: Long) = (us * BARS / total).toInt().coerceIn(0, BARS - 1)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            // Opus output is timed by how much was decoded, not by where it sat in the file. Once frames are skipped the two
            // drift apart, so remember how much had been fed when each bar began. MP3 output keeps each frame's own time.
            val opus = mime == MediaFormat.MIMETYPE_AUDIO_OPUS
            val canSkip = opus || mime == MediaFormat.MIMETYPE_AUDIO_MPEG
            val barStart = LongArray(BARS) { Long.MAX_VALUE }
            var fedUs = 0L
            val c = MediaCodec.createDecoderByType(mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            var fed = false
            var lastBar = -1
            var used = 0
            var float = false
            while (true) {
                coroutineContext.ensureActive()
                while (!fed) {
                    val i = c.dequeueInputBuffer(0)
                    if (i < 0) break
                    // A third of a second per bar is plenty for an outline; skip over the rest without decoding it.
                    if (canSkip && x.sampleTime >= 0 && bar(x.sampleTime) == lastBar && used >= 14) {
                        // Over a network, jump: stepping through would download everything in between.
                        if (remote != null && !opus && lastBar + 1 < BARS) x.seekTo((lastBar + 1) * total / BARS, MediaExtractor.SEEK_TO_NEXT_SYNC)
                        while (x.sampleTime >= 0 && bar(x.sampleTime) <= lastBar) x.advance()
                    }
                    val time = x.sampleTime
                    val size = if (time < 0) -1 else x.readSampleData(c.getInputBuffer(i)!!, 0)
                    if (size < 0) {
                        c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        fed = true
                    } else {
                        if (bar(time) != lastBar) { lastBar = bar(time); used = 0; barStart[lastBar] = fedUs }
                        used++
                        c.queueInputBuffer(i, 0, size, time, 0)
                        x.advance()
                        if (x.sampleTime > time) fedUs += x.sampleTime - time
                    }
                }
                val o = c.dequeueOutputBuffer(info, 2000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    float = c.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                }
                if (o < 0) continue
                val b = c.getOutputBuffer(o)!!
                val at = if (opus) barStart.indexOfLast { it <= info.presentationTimeUs }.coerceAtLeast(0) else bar(info.presentationTimeUs)
                if (float) {
                    val f = b.asFloatBuffer()
                    for (k in 0 until f.limit() step 7) { sum[at] += abs(f[k]); n[at]++ }
                } else {
                    val s = b.asShortBuffer()
                    for (k in 0 until s.limit() step 7) { sum[at] += abs(s[k] / 32768.0); n[at]++ }
                }
                c.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            codec?.release()
            x.release()
            remote?.close()
        }
        return FloatArray(BARS) { if (n[it] == 0) 0f else (sum[it] / n[it]).toFloat() }
    }
}
