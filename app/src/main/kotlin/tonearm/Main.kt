package tonearm

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Tags.init(this)
        Library.init(this)
        Remote.init(this)
        Art.init(this)
        Waveforms.init(this)
        Hub.init(this)
    }
}

enum class Smart(val label: String) { RECENT("Recently added"), PLAYED("Most played"), RATED("Rated") }

sealed interface Screen {
    data object Home : Screen
    data object Songs : Screen
    data class InFolder(val path: String) : Screen
    data class Groups(val kind: GroupKind) : Screen
    data class InGroup(val kind: GroupKind, val key: String) : Screen
    data class SmartList(val kind: Smart) : Screen
    data object Playlists : Screen
    data class InPlaylist(val id: Long) : Screen
    data object Settings : Screen
    data object Sound : Screen
    data object Search : Screen
    data object Queue : Screen

    val isTool get() = this == Sound || this == Search || this == Queue
}

object Nav {
    val stack = mutableStateListOf<Screen>(Screen.Home)
    var player by mutableStateOf(false)
    var menu by mutableStateOf<TrackMenu?>(null)
    var adding by mutableStateOf<List<Track>?>(null)
    var connecting by mutableStateOf(false)

    fun open(s: Screen) { player = false; if (stack.last() != s) stack += s }
    fun tool(s: Screen) { player = false; if (stack.last().isTool) stack[stack.lastIndex] = s else stack += s }
    fun library() {
        val wasPlayer = player
        player = false
        if (stack.last().isTool) while (stack.last().isTool) stack.removeAt(stack.lastIndex)
        else if (!wasPlayer) while (stack.size > 1) stack.removeAt(stack.lastIndex)
    }
    fun back() { if (player) player = false else if (stack.size > 1) stack.removeAt(stack.lastIndex) }
}

class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null
    private var allowed by mutableStateOf(false)
    private var asked by mutableStateOf(false)
    private val permission = Library.permission
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { asked = true; check() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        window.isNavigationBarContrastEnforced = false
        setContent {
            Theme {
                if (allowed) Root() else Welcome(asked, ::request) { Nav.connecting = true }
                if (Nav.connecting) ConnectDialog { Nav.connecting = false; check() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        check()
        controller = PlaybackService.connect(this)
    }

    override fun onStop() {
        controller?.let(MediaController::releaseFuture)
        controller = null
        super.onStop()
    }

    private fun check() {
        allowed = Library.canReadPhone(this) || Remote.sources.isNotEmpty()
        if (allowed) Hub.scope.launch { Hub.restore(); Remote.scanIfDue() }
    }

    private fun request() {
        if (asked && !shouldShowRequestPermissionRationale(permission))
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        else ask.launch(permission)
    }
}

@Composable
private fun Welcome(denied: Boolean, request: () -> Unit, pick: () -> Unit) = Column(
    Modifier.fillMaxSize().background(Black).padding(32.dp), Arrangement.Center) {
    Text("Wavelet", style = MaterialTheme.typography.headlineLarge, color = Paper)
    Spacer(Modifier.height(8.dp))
    Text(if (denied) "Without access to your audio files there is nothing to play. You can allow it in system settings."
        else "Plays the music already on this phone. It needs to see your audio files, and nothing leaves the device.",
        color = Dim, style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(24.dp))
    Pill("Allow access to music", on = true, onClick = request)
    Spacer(Modifier.height(10.dp))
    Pill("Use a network folder instead", icon = Icons.Folder, onClick = pick)
}

@Composable
private fun Root() {
    val holder = rememberSaveableStateHolder()
    val density = LocalDensity.current
    val context = LocalContext.current
    var bar by androidx.compose.runtime.remember { mutableStateOf(180.dp) }
    BackHandler(Nav.player || Nav.stack.size > 1) { Nav.back() }
    LaunchedEffect(Hub.message) { Hub.message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show(); Hub.message = null } }

    Box(Modifier.fillMaxSize().background(Black)) {
        val data = Library.data
        if (data == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else {
            val screen = Nav.stack.last()
            holder.SaveableStateProvider("${Nav.stack.size}:$screen") {
                Box(Modifier.fillMaxSize().statusBarsPadding()) { ScreenContent(screen, data, bar + 12.dp) }
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(bar)
                .background(Brush.verticalGradient(0f to Color.Transparent, .55f to Black.copy(alpha = .85f), 1f to Black)))
            AnimatedVisibility(Nav.player, enter = slideInVertically { it }, exit = slideOutVertically { it }) { PlayerScreen(bar) }
            BottomBar(Modifier.align(Alignment.BottomCenter).onSizeChanged { if (!Nav.player) bar = with(density) { it.height.toDp() } })
        }
    }
    Nav.menu?.let { TrackSheet(it) }
    Nav.adding?.let { AddToPlaylist(it) }
}

@Composable
private fun ScreenContent(s: Screen, data: LibraryData, bottom: Dp) = when (s) {
    Screen.Home -> HomeScreen(data, bottom)
    Screen.Songs -> TrackListScreen("Songs", data.tracks, bottom, sortId = "songs")
    is Screen.InFolder -> FolderScreen(data, s.path, bottom)
    is Screen.Groups -> GroupsScreen(data, s.kind, bottom)
    is Screen.InGroup -> GroupScreen(data, s, bottom)
    is Screen.SmartList -> SmartScreen(data, s.kind, bottom)
    Screen.Playlists -> PlaylistsScreen(data, bottom)
    is Screen.InPlaylist -> PlaylistScreen(data, s.id, bottom)
    Screen.Settings -> SettingsScreen(bottom)
    Screen.Sound -> SoundScreen(bottom)
    Screen.Search -> SearchScreen(data, bottom)
    Screen.Queue -> QueueScreen(bottom)
}

@Composable
private fun BottomBar(modifier: Modifier) {
    val screen = Nav.stack.last()
    Column(modifier.navigationBarsPadding().padding(8.dp).clip(RoundedCornerShape(28.dp)).background(Panel)
        .clickable(interactionSource = null, indication = null) {}) {
        val t = Hub.current
        AnimatedVisibility(!Nav.player && t != null) { if (t != null) MiniPlayer(t) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), Arrangement.SpaceAround) {
            fun tint(on: Boolean) = if (on && !Nav.player) Paper else Dim.copy(alpha = .75f)
            IconBtn(Icons.Grid, "Library", tint = tint(!screen.isTool), size = 26.dp) { Nav.library() }
            IconBtn(Icons.Bars, "Equalizer", tint = tint(screen == Screen.Sound), size = 26.dp) { Nav.tool(Screen.Sound) }
            IconBtn(Icons.Search, "Search", tint = tint(screen == Screen.Search), size = 26.dp) { Nav.tool(Screen.Search) }
            IconBtn(Icons.Queue, "Queue", tint = tint(screen == Screen.Queue), size = 26.dp) { Nav.tool(Screen.Queue) }
        }
    }
}

@Composable
private fun MiniPlayer(t: Track) = Row(
    Modifier.fillMaxWidth().clickable(onClickLabel = "Open player") { Nav.player = true }
        .drawBehind {
            val done = (Hub.position.toFloat() / Hub.duration).coerceIn(0f, 1f)
            drawRect(Raised)
            drawRect(Paper.copy(alpha = .16f), size = Size(size.width * done, size.height))
        }.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    Cover(t, Modifier.size(44.dp))
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
        Label(t.title)
        Label(if (Hub.loading) "Loading" else t.artistLine, color = if (Hub.loading) Olive else Dim, style = MaterialTheme.typography.bodyMedium)
    }
    IconBtn(if (Hub.playing || Hub.loading) Icons.Pause else Icons.Play, if (Hub.playing || Hub.loading) "Pause" else "Play", size = 30.dp) { Hub.toggle() }
    IconBtn(Icons.Next, "Next song", size = 26.dp) { Hub.next() }
}
