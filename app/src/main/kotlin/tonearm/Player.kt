package tonearm

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun PlayerScreen(bottom: Dp) {
    val t = Hub.current ?: return
    // `bottom` was measured with the mini player showing; here only the buttons remain, so most of that height is free.
    Column(Modifier.fillMaxSize().background(Black).clickable(interactionSource = null, indication = null) {}
        .pointerInput(Unit) {
            var down = 0f
            detectVerticalDragGestures({ down = 0f }, { if (down > 90.dp.toPx()) Nav.player = false }) { _, d -> down += d }
        }.statusBarsPadding().padding(bottom = bottom - 60.dp), horizontalAlignment = Alignment.CenterHorizontally) {

        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Icons.Down, "Close player", size = 30.dp) { Nav.player = false }
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClickLabel = "Open folder") { Nav.open(Screen.InFolder(t.folder)) }.padding(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Label(t.folder.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
                Label(if (Hub.loading) "Loading" else "${Hub.index + 1} of ${Hub.queue.size}", color = if (Hub.loading) Olive else Dim, style = MaterialTheme.typography.labelMedium)
            }
            IconBtn(Icons.More, "Song options") { Nav.menu = TrackMenu(t) }
        }

        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), Alignment.Center) { SwipeCover(t) }

        Text(t.title, Modifier.padding(horizontal = 24.dp).fillMaxWidth().basicMarquee(Int.MAX_VALUE), color = Paper,
            style = MaterialTheme.typography.headlineSmall, maxLines = 1, textAlign = TextAlign.Center)
        Spacer(Modifier.height(2.dp))
        Text(if (t.album == t.title) t.artistLine else "${t.artistLine} · ${t.album}",
            Modifier.clip(CircleShape).clickable(onClickLabel = "Open artist") { Nav.open(Screen.InGroup(GroupKind.ARTIST, t.artists[0].lowercase())) }
                .padding(horizontal = 24.dp, vertical = 4.dp).basicMarquee(Int.MAX_VALUE),
            color = Dim, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
        RatingBar(t.key)

        WaveSeek(t, Modifier.fillMaxWidth().height(84.dp).padding(horizontal = 20.dp))

        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            IconBtn(Icons.Shuffle, if (Hub.shuffle) "Shuffle is on" else "Shuffle is off", tint = if (Hub.shuffle) Olive else Dim) { Hub.toggleShuffle() }
            IconBtn(Icons.Previous, "Previous song", size = 42.dp) { Hub.previous() }
            Box(Modifier.size(76.dp).clip(CircleShape).background(Paper).clickable(onClickLabel = if (Hub.playing || Hub.loading) "Pause" else "Play") { Hub.toggle() }, Alignment.Center) {
                Icon(if (Hub.playing || Hub.loading) Icons.Pause else Icons.Play, if (Hub.playing || Hub.loading) "Pause" else "Play", Modifier.size(42.dp), tint = Ink)
            }
            IconBtn(Icons.Next, "Next song", size = 42.dp) { Hub.next() }
            val one = Hub.repeat == Player.REPEAT_MODE_ONE
            IconBtn(if (one) Icons.RepeatOne else Icons.Repeat, when (Hub.repeat) {
                Player.REPEAT_MODE_ONE -> "Repeating this song"; Player.REPEAT_MODE_ALL -> "Repeating the queue"; else -> "Repeat is off"
            }, tint = if (Hub.repeat == Player.REPEAT_MODE_OFF) Dim else Olive) { Hub.cycleRepeat() }
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Label(listOfNotNull(t.fileName.substringAfterLast('.').uppercase(), t.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbps" },
                t.year.takeIf { it > 0 }?.toString()).joinToString("  "), color = Dim, style = MaterialTheme.typography.labelMedium)
            SleepButton()
        }
    }
}

@Composable
private fun SleepButton() {
    var open by remember { mutableStateOf(false) }
    Box {
        val text = when (Hub.sleep) { Sleep.OFF -> "Sleep timer"; Sleep.TIMER -> clock(Hub.sleepLeft); Sleep.END_OF_SONG -> "After this song" }
        val tint = if (Hub.sleep == Sleep.OFF) Dim else Olive
        Row(Modifier.clip(CircleShape).clickable { open = true }.height(48.dp).padding(horizontal = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Icon(Icons.Clock, null, Modifier.size(18.dp), tint = tint)
            Label(text, color = tint, style = MaterialTheme.typography.labelMedium)
        }
        DropdownMenu(open, { open = false }) {
            if (Hub.sleep != Sleep.OFF) DropdownMenuItem({ Text("Turn off") }, { Hub.setSleep(Sleep.OFF); open = false })
            DropdownMenuItem({ Text("After this song") }, { Hub.setSleep(Sleep.END_OF_SONG); open = false })
            for (m in listOf(15, 30, 45, 60, 90)) DropdownMenuItem({ Text("$m minutes") }, { Hub.setSleep(Sleep.TIMER, m); open = false })
        }
    }
}

/** Swipe the cover sideways to change song. */
@Composable
private fun SwipeCover(t: Track) {
    val scope = rememberCoroutineScope()
    val x = remember { Animatable(0f) }
    Cover(t, Modifier.aspectRatio(1f, matchHeightConstraintsFirst = true).pointerInput(Unit) {
        detectHorizontalDragGestures(
            onDragEnd = {
                scope.launch {
                    val w = size.width.toFloat()
                    if (abs(x.value) > w / 5) {
                        val left = x.value < 0
                        x.animateTo(if (left) -w * 1.3f else w * 1.3f)
                        if (left) Hub.next() else Hub.player.seekToPreviousMediaItem()
                        x.snapTo(if (left) w * 1.3f else -w * 1.3f)
                    }
                    x.animateTo(0f)
                }
            },
            onDragCancel = { scope.launch { x.animateTo(0f) } },
        ) { c, d -> c.consume(); scope.launch { x.snapTo(x.value + d) } }
    }.offset { IntOffset(x.value.toInt(), 0) }, large = true, shape = RoundedCornerShape(14.dp), letter = 96.sp)
}

@Composable
private fun WaveSeek(t: Track, modifier: Modifier) {
    val bars by produceState<FloatArray?>(null, t.id) {
        value = null
        if (t.remote != null) {
            // Let the song start first; the outline shares the same slow line.
            snapshotFlow { Hub.loading }.first { !it }
            delay(1500)
        }
        value = Waveforms.load(t)
        // Have the next song's outline ready before it starts.
        Hub.queue.getOrNull(Hub.index + 1)?.takeIf { it.track.remote == null }?.let { Waveforms.load(it.track) }
    }
    var drag by remember(t.id) { mutableStateOf<Float?>(null) }
    val at = drag ?: (Hub.position.toFloat() / Hub.duration).coerceIn(0f, 1f)
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().weight(1f)
            .semantics {
                contentDescription = "Position ${clock((at * Hub.duration).toLong())} of ${clock(Hub.duration)}"
                progressBarRangeInfo = ProgressBarRangeInfo(at, 0f..1f)
                setProgress { Hub.seek((it * Hub.duration).toLong()); true }
            }
            .pointerInput(t.id) {
                awaitEachGesture {
                    val d = awaitFirstDown()
                    d.consume()
                    drag = (d.position.x / size.width).coerceIn(0f, 1f)
                    while (true) {
                        val c = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: break
                        c.consume()
                        if (!c.pressed) { drag?.let { Hub.seek((it * Hub.duration).toLong()) }; break }
                        drag = (c.position.x / size.width).coerceIn(0f, 1f)
                    }
                    drag = null
                }
            }) {
            val n = Waveforms.BARS
            val step = size.width / n
            val w = step * .62f
            for (i in 0 until n) {
                val h = (bars?.get(i) ?: 0f).coerceAtLeast(.05f) * size.height
                val fill = ((at * n) - i).coerceIn(0f, 1f)
                val color = if (fill >= 1f) Paper else if (fill > 0f) Olive else Color(0xFF55554E)
                drawRoundRect(color, Offset(i * step, (size.height - h) / 2), Size(w, h), CornerRadius(w / 2))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.SpaceBetween) {
            Text(clock((at * Hub.duration).toLong()), color = if (drag != null) Olive else Paper, style = MaterialTheme.typography.labelMedium)
            Text(clock(Hub.duration), color = Dim, style = MaterialTheme.typography.labelMedium)
        }
    }
}
