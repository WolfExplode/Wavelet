package tonearm

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer

/** Keeps trying for about half a minute: a sleeping VPN or Wi-Fi needs a moment to come back. */
@OptIn(UnstableApi::class)
private object Patient : DefaultLoadErrorHandlingPolicy(8) {
    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (info.exception is RefusedException || info.exception is FileNotFoundException) C.TIME_UNSET
        else if (Remote.isRemote(info.loadEventInfo.uri)) minOf(info.errorCount * 1000L, 5000L) else super.getRetryDelayMsFor(info)
    override fun getMinimumLoadableRetryCount(type: Int) = 8
}

/** Up to five minutes ahead, so a short network drop goes unheard. On mobile data a minute, so that skipping wastes little. */
@OptIn(UnstableApi::class)
private class Ahead : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    // Each pair is for network and for on-phone songs: least and most to load ahead, then what it takes to start and to resume.
    60_000, 60_000, 300_000, 300_000, 1000, 1000, 2500, 2500,
    C.LENGTH_UNSET, true, true, 0, false,
) {
    private var enough = false
    override fun shouldContinueLoading(p: LoadControl.Parameters): Boolean {
        val more = super.shouldContinueLoading(p)
        if (!Remote.metered()) return more
        if (p.bufferedDurationUs > 60_000_000) enough = true else if (p.bufferedDurationUs < 30_000_000) enough = false
        return more && !enough
    }
}

/** @param order the place in the unshuffled queue, so turning shuffle off can restore it. */
data class QueueItem(val uid: Long, val order: Double, val track: Track)

enum class Sleep { OFF, TIMER, END_OF_SONG }

/** Owns the player for the life of the process. The UI reads its state; the service only publishes it to the system. */
@OptIn(UnstableApi::class)
object Hub {
    val scope = MainScope()
    lateinit var player: ExoPlayer
        private set

    var queue by mutableStateOf<List<QueueItem>>(emptyList()); private set
    var index by mutableIntStateOf(0); private set
    var playing by mutableStateOf(false); private set
    /** Asked to play, but still waiting for the file. */
    var loading by mutableStateOf(false); private set
    var position by mutableLongStateOf(0L); private set
    var shuffle by mutableStateOf(false); private set
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_ALL); private set
    var eq by mutableStateOf(EqSettings()); private set
    var sleep by mutableStateOf(Sleep.OFF); private set
    var sleepLeft by mutableLongStateOf(0L); private set
    var message by mutableStateOf<String?>(null)

    val current: Track? get() = queue.getOrNull(index)?.track

    private var length by mutableLongStateOf(0L)
    /** The current song's length. The player knows it even when the file's tags haven't been read yet. Never 0. */
    val duration: Long get() = (current?.duration?.takeIf { it > 0 } ?: length).coerceAtLeast(1)

    private lateinit var queueFile: File
    private val processor = EqProcessor()
    private var nextUid = 1L
    private var saving: Job? = null
    private var restored = false
    private var failures = 0
    private var heard = 0L
    private var counted = false
    private var sleepAt = 0L

    fun init(context: Context) {
        queueFile = File(context.filesDir, "queue.txt")
        val p = Store.prefs
        shuffle = p.getBoolean("shuffle", false)
        repeat = p.getInt("repeat", Player.REPEAT_MODE_ALL)
        eq = EqSettings(
            p.getBoolean("eqOn", false), p.getFloat("preamp", 0f),
            p.getString("gains", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == BANDS.size } ?: EqSettings().gains,
            p.getFloat("bass", 0f), p.getFloat("treble", 0f),
        )
        processor.settings = eq

        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(processor)).build()
        }
        player = ExoPlayer.Builder(context, renderers)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setLoadControl(Ahead())
            .setMediaSourceFactory(DefaultMediaSourceFactory(SongDataSource.Factory(context)).setLoadErrorHandlingPolicy(Patient))
            .setMaxSeekToPreviousPositionMs(3000)
            .build()
        player.repeatMode = repeat
        player.addListener(events)
        scope.launch { tick() }
    }

    private val events = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) readQueue()
        }
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            index = player.currentMediaItemIndex
            position = player.currentPosition
            length = 0
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) { heard = 0; counted = false }
            savePlace()
        }
        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            index = player.currentMediaItemIndex
            position = player.currentPosition
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playing = isPlaying
            if (isPlaying) failures = 0 else savePlace()
        }
        override fun onEvents(p: Player, events: Player.Events) { loading = p.playWhenReady && p.playbackState == Player.STATE_BUFFERING }
        override fun onRepeatModeChanged(mode: Int) {
            repeat = mode
            Store.prefs.edit { putInt("repeat", mode) }
        }
        override fun onPlayWhenReadyChanged(play: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) setSleep(Sleep.OFF)
        }
        override fun onPlayerError(error: PlaybackException) {
            val source = current?.let(Remote::sourceOf) ?: return skipBroken()
            val uid = queue.getOrNull(index)?.uid
            scope.launch {
                // Every song would fail while the share is away, so stay on this one instead of skipping.
                if (!Remote.reachable(source)) message = "Can't reach ${source.label}. Press play to try again."
                else if (queue.getOrNull(index)?.uid == uid && player.playerError != null) skipBroken()
            }
        }
    }

    private fun skipBroken() {
        message = "Can't play ${current?.title ?: "this song"}"
        // Skip a missing or broken file, but don't race through the whole queue if everything fails.
        if (++failures < 5 && player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
        }
    }

    private suspend fun tick() {
        var last = SystemClock.elapsedRealtime()
        var sinceSave = 0L
        while (true) {
            delay(250)
            val now = SystemClock.elapsedRealtime()
            val passed = now - last
            last = now
            if (sleep == Sleep.TIMER) {
                sleepLeft = (sleepAt - now).coerceAtLeast(0)
                if (sleepLeft == 0L) { player.pause(); setSleep(Sleep.OFF) }
            }
            if (!player.isPlaying) continue
            position = player.currentPosition
            length = player.duration.takeIf { it > 0 } ?: 0
            heard += passed
            val t = current ?: continue
            // A play counts once half the song, or four minutes of it, has been heard.
            if (!counted && duration > 1 && heard >= minOf(duration / 2, 240_000)) { counted = true; Store.countPlay(t.key) }
            sinceSave += passed
            if (sinceSave > 5000) { sinceSave = 0; savePlace() }
        }
    }

    // Queue

    private fun item(order: Double, t: Track): MediaItem {
        val meta = MediaMetadata.Builder().setTitle(t.title).setArtist(t.artistLine).setAlbumTitle(t.album)
            .setArtworkUri(t.uri).setIsPlayable(true).setIsBrowsable(false).build()
        return MediaItem.Builder().setUri(t.uri).setMediaId("${nextUid++}|$order|${t.key}").setMediaMetadata(meta).build()
    }

    private fun orderOf(i: MediaItem) = i.mediaId.split('|', limit = 3)[1].toDouble()
    private fun items() = List(player.mediaItemCount) { player.getMediaItemAt(it) }

    private fun readQueue() {
        val known = queue.associateBy { it.uid }
        val library = Library.data?.byKey.orEmpty()
        queue = items().mapNotNull { i ->
            val (uid, order, key) = i.mediaId.split('|', limit = 3)
            known[uid.toLong()] ?: library[key]?.let { QueueItem(uid.toLong(), order.toDouble(), it) }
        }
        index = player.currentMediaItemIndex
        saving?.cancel()
        saving = scope.launch {
            delay(500)
            val text = queue.joinToString("\n") { "${it.order}|${it.track.key}" }
            withContext(Dispatchers.IO) { queueFile.writeText(text) }
            savePlace()
        }
    }

    /** Picks up tags that were read after a song was queued. */
    fun refresh(library: Map<String, Track>) { queue = queue.map { q -> library[q.track.key]?.let { q.copy(track = it) } ?: q } }

    private fun savePlace() {
        if (!restored) return
        Store.prefs.edit { putInt("index", player.currentMediaItemIndex); putLong("position", player.currentPosition) }
    }

    /** Puts last time's queue back, paused where it stopped. */
    suspend fun restore() {
        if (restored) return
        val library = Library.ensure().byKey
        val lines = withContext(Dispatchers.IO) { if (queueFile.exists()) queueFile.readLines() else emptyList() }
        if (restored) return
        restored = true
        if (player.mediaItemCount > 0) return
        val wanted = Store.prefs.getInt("index", 0)
        var start = 0
        var exact = false
        val list = ArrayList<MediaItem>()
        lines.forEachIndexed { n, line ->
            val t = library[line.substringAfter('|')] ?: return@forEachIndexed
            if (n <= wanted) { start = list.size; exact = n == wanted }
            list += item(line.substringBefore('|').toDoubleOrNull() ?: n.toDouble(), t)
        }
        if (list.isEmpty()) return
        player.setMediaItems(list, start, if (exact) Store.prefs.getLong("position", 0) else 0)
        player.prepare()
    }

    fun play(tracks: List<Track>, start: Int = 0, shuffled: Boolean = shuffle) {
        if (tracks.isEmpty()) return
        restored = true
        setShuffleFlag(shuffled)
        val all = tracks.mapIndexed { i, t -> item(i.toDouble(), t) }
        if (shuffled) player.setMediaItems(listOf(all[start]) + (all - all[start]).shuffled(), 0, 0)
        else player.setMediaItems(all, start, 0)
        heard = 0; counted = false
        player.prepare()
        player.play()
    }

    fun shufflePlay(tracks: List<Track>) { if (tracks.isNotEmpty()) play(tracks, tracks.indices.random(), true) }

    fun playNext(tracks: List<Track>) = insert(tracks, player.currentMediaItemIndex + 1)
    fun enqueue(tracks: List<Track>) = insert(tracks, player.mediaItemCount)

    private fun insert(tracks: List<Track>, at: Int) {
        if (player.mediaItemCount == 0) return play(tracks, 0, false)
        val list = items()
        val before = orderOf(list[at - 1])
        // Sits between its neighbour and the next one, so it stays there when shuffle is turned off too.
        val after = list.map(::orderOf).filter { it > before }.minOrNull() ?: (before + tracks.size + 1)
        val step = (after - before) / (tracks.size + 1)
        player.addMediaItems(at, tracks.mapIndexed { i, t -> item(before + step * (i + 1), t) })
        message = if (tracks.size == 1) "Added to queue" else "Added ${songs(tracks.size)} to queue"
    }

    fun jump(i: Int) { player.seekTo(i, 0); player.prepare(); player.play() }
    fun remove(uid: Long) { queue.indexOfFirst { it.uid == uid }.takeIf { it >= 0 }?.let { player.removeMediaItem(it) } }
    fun move(from: Int, to: Int) = player.moveMediaItem(from, to)
    fun clearQueue() = player.clearMediaItems()

    fun toggleShuffle() {
        setShuffleFlag(!shuffle)
        val list = items()
        val at = player.currentMediaItemIndex
        if (list.size < 2) return
        val now = list[at]
        val next = if (shuffle) listOf(now) + (list - now).shuffled() else list.sortedBy(::orderOf)
        val pos = next.indexOf(now)
        // Rebuild around the current song so it keeps playing without a gap.
        if (at + 1 < list.size) player.removeMediaItems(at + 1, list.size)
        if (at > 0) player.removeMediaItems(0, at)
        player.addMediaItems(next.drop(pos + 1))
        player.addMediaItems(0, next.take(pos))
    }

    private fun setShuffleFlag(on: Boolean) { shuffle = on; Store.prefs.edit { putBoolean("shuffle", on) } }

    // Transport

    fun toggle() {
        if (player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playerError == null) return player.pause()
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        player.prepare()
        player.play()
    }
    fun next() = player.seekToNext()
    fun previous() = player.seekToPrevious()
    fun seek(ms: Long) { position = ms; player.seekTo(ms) }
    fun cycleRepeat() {
        player.repeatMode = when (repeat) {
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
    }

    fun setSleep(mode: Sleep, minutes: Int = 0) {
        sleep = mode
        player.pauseAtEndOfMediaItems = mode == Sleep.END_OF_SONG
        sleepLeft = minutes * 60_000L
        sleepAt = SystemClock.elapsedRealtime() + sleepLeft
    }

    fun updateEq(s: EqSettings) {
        eq = s
        processor.settings = s
        Store.prefs.edit {
            putBoolean("eqOn", s.on); putFloat("preamp", s.preamp); putString("gains", s.gains.joinToString(","))
            putFloat("bass", s.bass); putFloat("treble", s.treble)
        }
    }

    fun mediaItems() = items()
}

@OptIn(UnstableApi::class)
class EqProcessor : BaseAudioProcessor() {
    @Volatile var settings = EqSettings()
    private var dsp: Equalizer? = null
    private var made: AudioProcessor.AudioFormat? = null

    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(input)
        return input
    }

    override fun queueInput(input: ByteBuffer) {
        // The sink also passes a shared empty buffer, which can be the very one replaceOutputBuffer returns.
        if (!input.hasRemaining()) return
        val out = replaceOutputBuffer(input.remaining())
        val s = settings
        if (!s.on) {
            out.put(input)
        } else {
            val channels = inputAudioFormat.channelCount
            if (made != inputAudioFormat) { made = inputAudioFormat; dsp = Equalizer(inputAudioFormat.sampleRate, channels) }
            val eq = dsp!!.apply { use(s) }
            val frame = DoubleArray(channels)
            while (input.remaining() >= channels * 2) {
                for (c in 0 until channels) frame[c] = input.short / 32768.0
                eq.frame(frame)
                for (c in 0 until channels) out.putShort((frame[c] * 32767).toInt().coerceIn(-32768, 32767).toShort())
            }
        }
        out.flip()
    }
}

/** Notification, lock screen, headset buttons and Bluetooth, all through the media session. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaSession.Builder(this, Hub.player)
            .setSessionActivity(open)
            .setBitmapLoader(CacheBitmapLoader(ArtLoader))
            .setCallback(object : MediaSession.Callback {
                override fun onPlaybackResumption(s: MediaSession, c: MediaSession.ControllerInfo, isForPlayback: Boolean):
                    ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                    Hub.scope.launch {
                        try {
                            Hub.restore()
                            check(Hub.player.mediaItemCount > 0) { "Nothing to resume" }
                            result.set(MediaSession.MediaItemsWithStartPosition(
                                Hub.mediaItems(), Hub.player.currentMediaItemIndex, Hub.player.currentPosition))
                        } catch (e: Exception) {
                            result.setException(e)
                        }
                    }
                    return result
                }
            })
            .build()
    }

    override fun onGetSession(info: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) { if (!Hub.player.isPlaying) stopSelf() }

    override fun onDestroy() {
        Hub.player.pause()
        session?.release()
        session = null
        super.onDestroy()
    }

    companion object {
        /** Binding a controller is what starts the service and lets it run in the foreground while music plays. */
        fun connect(context: Context): ListenableFuture<MediaController> =
            MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
    }
}
