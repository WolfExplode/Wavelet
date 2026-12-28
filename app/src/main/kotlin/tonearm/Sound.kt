package tonearm

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import kotlin.math.roundToInt

private val presets = listOf(
    "Flat" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
    "Bass" to listOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
    "Warm" to listOf(3f, 3f, 2f, 1f, 0f, 0f, -1f, -2f, -2f, -3f),
    "Vocal" to listOf(-3f, -2f, -1f, 0f, 2f, 3f, 3f, 2f, 0f, -1f),
    "Bright" to listOf(-1f, -1f, 0f, 0f, 0f, 1f, 2f, 3f, 4f, 5f),
    "Loudness" to listOf(5f, 4f, 1f, 0f, -1f, -1f, 0f, 1f, 4f, 5f),
)

@Composable
fun SoundScreen(bottom: Dp) {
    val eq = Hub.eq
    // Moving any control means you want to hear it, so it switches the equalizer on.
    fun set(s: EqSettings) = Hub.updateEq(s.copy(on = true))
    Column(Modifier.fillMaxSize().padding(bottom = bottom)) {
        Header("Equalizer", if (eq.on) "On" else "Off", back = false) { Switch(eq.on, { Hub.updateEq(eq.copy(on = it)) }, Modifier.semantics { contentDescription = "Equalizer" }) }
        Curve(eq, Modifier.fillMaxWidth().height(84.dp).padding(horizontal = 16.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
            for ((name, gains) in presets) Pill(name, on = eq.on && eq.gains == gains) { set(eq.copy(gains = gains)) }
        }
        Row(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 10.dp)) {
            BANDS.forEachIndexed { i, f ->
                Fader(if (f < 1000) "$f" else "${f / 1000}k", if (f < 1000) "$f hertz" else "${f / 1000} kilohertz", eq.gains[i], eq.on, Modifier.weight(1f)) { v ->
                    set(Hub.eq.let { e -> e.copy(gains = e.gains.toMutableList().also { it[i] = v }) })
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), Arrangement.spacedBy(8.dp)) {
            Knob("Preamp", eq.preamp, eq.on, Modifier.weight(1f)) { set(Hub.eq.copy(preamp = it)) }
            Knob("Bass", eq.bass, eq.on, Modifier.weight(1f)) { set(Hub.eq.copy(bass = it)) }
            Knob("Treble", eq.treble, eq.on, Modifier.weight(1f)) { set(Hub.eq.copy(treble = it)) }
        }
    }
}

private fun db(v: Float) = if (v == 0f) "0" else "%+.1f".format(v)
private fun half(v: Float) = ((v * 2).roundToInt() / 2f).coerceIn(-EQ_RANGE, EQ_RANGE)

/** Drags move from the current value instead of jumping to the finger, so a stray touch can't slam a band. Double-tap for 0. */
private fun Modifier.dial(label: String, value: Float, full: Float, set: (Float) -> Unit, now: () -> Float) = this
    .semantics {
        contentDescription = "$label ${db(value)} decibels"
        progressBarRangeInfo = ProgressBarRangeInfo(value, -EQ_RANGE..EQ_RANGE)
        setProgress { set(half(it)); true }
    }
    .pointerInput(label) { detectTapGestures(onDoubleTap = { set(0f) }) }
    .pointerInput(label) {
        var v = 0f
        detectVerticalDragGestures({ v = now() }) { c, d ->
            c.consume()
            v = (v - d / (size.height * full) * EQ_RANGE * 2).coerceIn(-EQ_RANGE, EQ_RANGE)
            set(half(v))
        }
    }

@Composable
private fun Fader(label: String, spoken: String, value: Float, on: Boolean, modifier: Modifier, set: (Float) -> Unit) {
    val now by rememberUpdatedState(value)
    val send by rememberUpdatedState(set)
    Column(modifier.fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(db(value), color = if (value == 0f || !on) Dim else Olive, fontSize = 11.sp, maxLines = 1, style = MaterialTheme.typography.labelMedium)
        Canvas(Modifier.weight(1f).fillMaxWidth().padding(vertical = 6.dp).dial(spoken, value, 1f, { send(it) }) { now }) {
            val w = 26.dp.toPx(); val h = 40.dp.toPx(); val x = size.width / 2
            val run = size.height - h
            val mid = size.height / 2
            val y = mid - value / EQ_RANGE * run / 2
            drawLine(Raised, Offset(x, h / 2), Offset(x, size.height - h / 2), 4.dp.toPx())
            if (on) drawLine(Olive, Offset(x, mid), Offset(x, y), 4.dp.toPx())
            drawRoundRect(if (on) Paper else Dim, Offset(x - w / 2, y - h / 2), Size(w, h), CornerRadius(9.dp.toPx()))
            drawLine(Ink, Offset(x - 6.dp.toPx(), y), Offset(x + 6.dp.toPx(), y), 2.5.dp.toPx())
        }
        Text(label, color = Paper, fontSize = 12.sp, maxLines = 1, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Knob(label: String, value: Float, on: Boolean, modifier: Modifier, set: (Float) -> Unit) {
    val now by rememberUpdatedState(value)
    val send by rememberUpdatedState(set)
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Panel).dial(label, value, 2.5f, { send(it) }) { now }.padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Label(label, style = MaterialTheme.typography.bodyMedium, color = Dim)
        Canvas(Modifier.padding(vertical = 6.dp).width(52.dp).height(52.dp)) {
            val s = Stroke(5.dp.toPx())
            val inset = Offset(4.dp.toPx(), 4.dp.toPx())
            val box = Size(size.width - inset.x * 2, size.height - inset.y * 2)
            drawArc(Raised, 135f, 270f, false, inset, box, style = s)
            drawArc(if (on) Olive else Dim, 270f, value / EQ_RANGE * 135f, false, inset, box, style = s)
        }
        Label("${db(value)} dB", style = MaterialTheme.typography.labelMedium)
    }
}

/** What the filters really do to the sound, from 20 Hz to 20 kHz. */
@Composable
private fun Curve(eq: EqSettings, modifier: Modifier) {
    val points = remember(eq) {
        val filters = eq.filters(48000)
        FloatArray(97) { i -> val f = 20.0 * 1000.0.pow(i / 96.0); filters.sumOf { it.gainDb(f, 48000) }.toFloat() + eq.preamp }
    }
    Canvas(modifier.heightIn(min = 60.dp).clip(RoundedCornerShape(16.dp)).background(Panel)) {
        val mid = size.height / 2
        drawLine(Raised, Offset(0f, mid), Offset(size.width, mid), 2f)
        val path = Path()
        points.forEachIndexed { i, v ->
            val x = size.width * i / (points.size - 1)
            val y = (mid - v / 18f * mid).coerceIn(3f, size.height - 3f)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, if (eq.on) Olive else Dim, style = Stroke(3.dp.toPx()))
    }
}
