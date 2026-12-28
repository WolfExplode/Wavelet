package tonearm

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

// Black for the OLED screen; cream and olive are the album panel of the owner's foobar2000 theme.
val Black = Color(0xFF000000)
val Panel = Color(0xFF171714)
val Raised = Color(0xFF262622)
val Paper = Color(0xFFFFFFE6)
val Ink = Color(0xFF17170F)
val Dim = Color(0xFFA3A399)
val Olive = Color(0xFFB4BA62)
val InkOlive = Color(0xFF666B1E)

private val colors = darkColorScheme(
    primary = Paper, onPrimary = Ink, secondary = Olive, onSecondary = Ink, background = Black, onBackground = Paper,
    surface = Black, onSurface = Paper, onSurfaceVariant = Dim, surfaceContainer = Raised, surfaceContainerLow = Panel,
    surfaceContainerHigh = Raised, surfaceContainerHighest = Raised, outline = Dim, outlineVariant = Raised,
)

@Composable
fun Theme(content: @Composable () -> Unit) {
    val base = Typography()
    MaterialTheme(colors, typography = base.copy(
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold, fontSize = 30.sp),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 22.sp),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
        bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 17.sp),
        // Same-width digits, so running times don't jitter.
        labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 17.sp, fontFeatureSettings = "tnum"),
    ), content = content)
}

private fun icon(path: String) = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
    .addPath(addPathNodes(path), fill = SolidColor(Color.White)).build()

object Icons {
    val Play = icon("M8 5v14l11-7z")
    val Pause = icon("M6 19h4V5H6v14zm8-14v14h4V5h-4z")
    val Next = icon("M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z")
    val Previous = icon("M6 6h2v12H6zm3.5 6l8.5 6V6z")
    val Search = icon("M15.5 14h-.79l-.28-.27C15.41 12.59 16 11.11 16 9.5 16 5.91 13.09 3 9.5 3S3 5.91 3 9.5 5.91 16 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z")
    val Folder = icon("M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z")
    val More = icon("M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z")
    val Star = icon("M12 17.27L18.18 21l-1.64-7.03L22 9.24l-7.19-.61L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21z")
    val Shuffle = icon("M10.59 9.17L5.41 4 4 5.41l5.17 5.17 1.42-1.41zM14.5 4l2.04 2.04L4 18.59 5.41 20 17.96 7.46 20 9.5V4h-5.5zm.33 9.41l-1.41 1.41 3.13 3.13L14.5 20H20v-5.5l-2.04 2.04-3.13-3.13z")
    val Repeat = icon("M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4z")
    val RepeatOne = icon("M7 7h10v3l4-4-4-4v3H5v6h2V7zm10 10H7v-3l-4 4 4 4v-3h12v-6h-2v4zm-4-2V9h-1l-2 1v1h1.5v4H13z")
    val Queue = icon("M15 6H3v2h12V6zm0 4H3v2h12v-2zM3 16h8v-2H3v2zM17 6v8.18c-.31-.11-.65-.18-1-.18-1.66 0-3 1.34-3 3s1.34 3 3 3 3-1.34 3-3V8h3V6h-5z")
    val Album = icon("M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 14.5c-2.49 0-4.5-2.01-4.5-4.5S9.51 7.5 12 7.5s4.5 2.01 4.5 4.5-2.01 4.5-4.5 4.5zm0-5.5c-.55 0-1 .45-1 1s.45 1 1 1 1-.45 1-1-.45-1-1-1z")
    val Person = icon("M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z")
    val Note = icon("M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6z")
    val Bars = icon("M10 20h4V4h-4v16zm-6 0h4v-8H4v8zM16 9v11h4V9h-4z")
    val Close = icon("M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z")
    val Back = icon("M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z")
    val Down = icon("M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6 1.41-1.41z")
    val Clock = icon("M11.99 2C6.47 2 2 6.48 2 12s4.47 10 9.99 10C17.52 22 22 17.52 22 12S17.52 2 11.99 2zM12 20c-4.42 0-8-3.58-8-8s3.58-8 8-8 8 3.58 8 8-3.58 8-8 8zm.5-13H11v6l5.25 3.15.75-1.23-4.5-2.67z")
    val Handle = icon("M20 9H4v2h16V9zM4 15h16v-2H4v2z")
    val Add = icon("M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
    val Grid = icon("M4 3h6a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z M14 3h6a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1h-6a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1z M4 13h6a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1z M14 13h6a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1h-6a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1z")
    val Trend = icon("M16 6l2.29 2.29-4.88 4.88-4-4L2 16.59 3.41 18l6-6 4 4 6.3-6.29L22 12V6z")
    val Calendar = icon("M19 4h-1V2h-2v2H8V2H6v2H5C3.9 4 3 4.9 3 6v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zm0 16H5V9h14v11z")
    val Sort = icon("M3 18h6v-2H3v2zM3 6v2h18V6H3zm0 7h12v-2H3v2z")
    val Tune = icon("M3 17v2h6v-2H3zM3 5v2h10V5H3zm10 16v-2h8v-2h-8v-2h-2v6h2zM7 9v2H3v2h4v2h2V9H7zm14 4v-2H11v2h10zm-6-4h2V7h4V5h-4V3h-2v6z")
    val Tag = icon("M21.41 11.58l-9-9C12.05 2.22 11.55 2 11 2H4c-1.1 0-2 .9-2 2v7c0 .55.22 1.05.59 1.42l9 9c.36.36.86.58 1.41.58s1.05-.22 1.41-.59l7-7c.37-.36.59-.86.59-1.41s-.23-1.06-.59-1.42zM5.5 7C4.67 7 4 6.33 4 5.5S4.67 4 5.5 4 7 4.67 7 5.5 6.33 7 5.5 7z")
}

@Composable
fun Label(text: String, modifier: Modifier = Modifier, color: Color = Paper, style: TextStyle = MaterialTheme.typography.bodyLarge, lines: Int = 1) =
    Text(text, modifier, color = color, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis)

@Composable
fun IconBtn(icon: ImageVector, label: String, modifier: Modifier = Modifier, tint: Color = Paper, size: Dp = 24.dp, enabled: Boolean = true, onClick: () -> Unit) =
    Box(modifier.size(maxOf(48.dp, size + 16.dp)).clip(CircleShape).clickable(enabled, onClickLabel = label, onClick = onClick), Alignment.Center) {
        Icon(icon, label, Modifier.size(size), tint = if (enabled) tint else tint.copy(alpha = .3f))
    }

@Composable
fun Pill(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, on: Boolean = false, onClick: () -> Unit) =
    Row(modifier.heightIn(min = 48.dp).clip(CircleShape).background(if (on) Paper else Raised).clickable(onClick = onClick).padding(horizontal = 18.dp),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        val c = if (on) Ink else Paper
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = c)
        Label(text, color = c)
    }

/** Cover art, or the album's first letter when a file has none. */
@Composable
fun Cover(track: Track?, modifier: Modifier, large: Boolean = false, shape: Shape = RoundedCornerShape(6.dp), letter: TextUnit = 18.sp, name: String? = track?.album) {
    val size = if (large) Art.LARGE else Art.SMALL
    var none by remember(track?.id) { mutableStateOf(track == null || Art.known(track.uri)) }
    val art by produceState(track?.let { Art.cached(it.uri, size) }, track?.id, size) {
        value = track?.let { Art.cached(it.uri, size) ?: Art.cached(it.uri, Art.SMALL) }
        value = track?.let { Art.load(it.uri, size) }
        none = value == null
    }
    Box(modifier.clip(shape).background(Raised), Alignment.Center) {
        val b = art
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (none) {
            val first = name.orEmpty().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "♪"
            Text(first, Modifier.clearAndSetSemantics { }, color = Dim, fontSize = letter, fontStyle = FontStyle.Italic, fontWeight = FontWeight.Light)
        }
    }
}

@Composable
fun Stars(rating: Int, color: Color = Olive, size: Dp = 11.dp) =
    Row(Modifier.semantics { contentDescription = "Rated $rating of 5" }) { repeat(rating) { Icon(Icons.Star, null, Modifier.size(size), tint = color) } }

@Composable
fun RatingBar(key: String, modifier: Modifier = Modifier, size: Dp = 26.dp) {
    val now = Store.rating(key)
    Row(modifier) {
        for (n in 1..5) Box(Modifier.size(width = size + 14.dp, height = 48.dp).clip(CircleShape)
            .clickable(onClickLabel = if (n == now) "Clear rating" else "Rate $n") { Store.rate(key, if (n == now) 0 else n) }, Alignment.Center) {
            Icon(Icons.Star, "$n stars", Modifier.size(size), tint = if (n <= now) Olive else Color(0xFF45453F))
        }
    }
}

/** One song. The playing one turns cream, like the selected album in foobar. */
@Composable
fun TrackRow(track: Track, playing: Boolean, onClick: () -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier,
             number: String? = null, second: String = track.artistLine, trailing: (@Composable RowScope.() -> Unit)? = null) {
    val rating = Store.rating(track.key)
    Row(modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(10.dp)).background(if (playing) Paper else Color.Transparent)
        .combinedClickable(onLongClickLabel = "Song options", onLongClick = onMore, onClick = onClick)
        .heightIn(min = 60.dp).padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (number != null) Text(number, Modifier.width(32.dp), color = if (playing) InkOlive else Dim, style = MaterialTheme.typography.labelMedium)
        else Cover(track, Modifier.size(44.dp))
        Spacer(Modifier.width(if (number != null) 4.dp else 12.dp))
        Column(Modifier.weight(1f)) {
            Label(track.title, color = if (playing) Ink else Paper, lines = 2)
            Label(second, color = if (playing) InkOlive else Dim, style = MaterialTheme.typography.bodyMedium)
        }
        Column(Modifier.padding(start = 10.dp, end = 6.dp), horizontalAlignment = Alignment.End) {
            Text(if (track.duration > 0) clock(track.duration) else "", color = if (playing) Ink else Dim, style = MaterialTheme.typography.labelMedium)
            if (rating > 0) Stars(rating, if (playing) InkOlive else Olive)
        }
        trailing?.invoke(this)
    }
}

/** Drag the right edge to run through a long list. */
@Composable
fun BoxScope.FastScroll(state: LazyListState, bottom: Dp, label: (Int) -> String?) {
    val total by remember(state) { derivedStateOf { state.layoutInfo.totalItemsCount } }
    if (total < 40) return
    val scope = rememberCoroutineScope()
    var drag by remember { mutableStateOf<Float?>(null) }
    var height by remember { mutableFloatStateOf(1f) }
    val at by remember(state) { derivedStateOf {
        val seen = state.layoutInfo.visibleItemsInfo.size
        state.firstVisibleItemIndex / (state.layoutInfo.totalItemsCount - seen).coerceAtLeast(1).toFloat()
    } }
    val text by rememberUpdatedState(label)
    val where = (drag ?: at).coerceIn(0f, 1f)
    Box(Modifier.align(Alignment.TopEnd).padding(bottom = bottom).fillMaxHeight().width(22.dp).pointerInput(state) {
        height = size.height.toFloat()
        fun go(y: Float) {
            val f = (y / size.height).coerceIn(0f, 1f)
            drag = f
            scope.launch { state.scrollToItem((f * (state.layoutInfo.totalItemsCount - 1)).toInt()) }
        }
        detectVerticalDragGestures({ go(it.y) }, { drag = null }, { drag = null }) { c, _ -> c.consume(); go(c.position.y) }
    }) {
        Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (where * (height - 52.dp.toPx())).toInt().coerceAtLeast(0)) }
            .padding(end = 3.dp).size(5.dp, 52.dp).clip(CircleShape).background(if (drag != null) Paper else Color(0xFF55554E)))
    }
    if (drag != null) text((where * (total - 1)).toInt())?.let {
        Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(-36.dp.roundToPx(), (where * (height - 64.dp.toPx())).toInt().coerceAtLeast(0)) }
            .clip(RoundedCornerShape(14.dp)).background(Paper).padding(horizontal = 18.dp, vertical = 10.dp)) {
            Text(it, color = Ink, style = MaterialTheme.typography.headlineSmall, maxLines = 1)
        }
    }
}
