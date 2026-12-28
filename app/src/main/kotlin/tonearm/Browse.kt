package tonearm

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

enum class Sort(val label: String) {
    DEFAULT("Default order"), TITLE("Title"), ARTIST("Artist"), ADDED("Newest first"), LENGTH("Longest first"), RATING("Highest rated"), PLAYS("Most played");

    fun apply(l: List<Track>): List<Track> = when (this) {
        DEFAULT -> l
        TITLE -> l.sortedBy { it.titleKey }
        ARTIST -> l.sortedWith(compareBy({ sortKey(it.artist) }, { it.titleKey }))
        ADDED -> l.sortedByDescending { it.added }
        LENGTH -> l.sortedByDescending { it.duration }
        RATING -> l.sortedByDescending { Store.rating(it.key) }
        PLAYS -> l.sortedByDescending { Store.stats[it.key]?.plays ?: 0 }
    }
}

@Composable
fun Header(title: String, detail: String? = null, back: Boolean = true, italic: Boolean = false, actions: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(start = if (back) 4.dp else 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back) IconBtn(Icons.Back, "Back") { Nav.back() }
        Column(Modifier.weight(1f).padding(start = if (back) 4.dp else 0.dp)) {
            Text(title, color = Paper, maxLines = 2, fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                style = if (back) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineLarge)
            if (detail != null) Label(detail, color = Olive, style = MaterialTheme.typography.bodyMedium)
        }
        actions()
    }

/** Keeps a press on a drag handle from also counting as a press on its row. */
private fun Modifier.holdStill() = pointerInput(Unit) { detectTapGestures { } }

@Composable
private fun PlayButtons(tracks: List<Track>) = Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp)) {
    Pill("Play", Modifier.weight(1f), Icons.Play) { Hub.play(tracks, 0, false) }
    Pill("Shuffle", Modifier.weight(1f), Icons.Shuffle) { Hub.shufflePlay(tracks) }
}

@Composable
private fun Empty(title: String, text: String) = Column(Modifier.fillMaxWidth().padding(28.dp)) {
    Text(title, color = Paper, style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(6.dp))
    Text(text, color = Dim, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun SortButton(now: Sort, pick: (Sort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconBtn(Icons.Sort, "Sort: ${now.label}", tint = if (now == Sort.DEFAULT) Paper else Olive) { open = true }
        DropdownMenu(open, { open = false }) {
            for (s in Sort.entries) DropdownMenuItem({ Text(s.label, color = if (s == now) Olive else Paper) }, { pick(s); open = false })
        }
    }
}

/** Play next / queue / playlist for a whole folder, album or list. */
@Composable
private fun ListMenu(tracks: List<Track>, extra: (@Composable (close: () -> Unit) -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconBtn(Icons.More, "More options") { open = true }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text("Play next") }, { Hub.playNext(tracks); open = false })
            DropdownMenuItem({ Text("Add to queue") }, { Hub.enqueue(tracks); open = false })
            DropdownMenuItem({ Text("Add to playlist") }, { Nav.adding = tracks; open = false })
            extra?.invoke { open = false }
        }
    }
}

@Composable
private fun rememberSort(id: String): Pair<Sort, (Sort) -> Unit> {
    var s by remember(id) { mutableStateOf(Sort.entries.getOrElse(Store.prefs.getInt("sort:$id", 0)) { Sort.DEFAULT }) }
    return s to { s = it; Store.prefs.edit { putInt("sort:$id", it.ordinal) } }
}

/** Songs with play buttons above them; [above] adds rows such as subfolders. */
@Composable
fun TrackListScreen(title: String, tracks: List<Track>, bottom: Dp, detail: String? = null, sortId: String? = null, numbered: Boolean = false,
                    playAll: List<Track>? = null, empty: Pair<String, String>? = null, aboveCount: Int = 0, back: Boolean = true,
                    above: LazyListScope.() -> Unit = {}) {
    val (sort, setSort) = rememberSort(sortId ?: "none")
    val shown = remember(tracks, sort) { sort.apply(tracks) }
    val everything = if (playAll != null && playAll.size != tracks.size) playAll else shown
    val state = rememberLazyListState()
    val now = Hub.current?.key
    Column {
        Header(title, detail ?: "${songs(everything.size)}, ${totalTime(everything.sumOf { it.duration })}", back) {
            if (sortId != null && tracks.size > 1) SortButton(sort, setSort)
            if (everything.isNotEmpty()) ListMenu(everything)
        }
        Box(Modifier.weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(bottom = bottom)) {
                if (everything.isNotEmpty()) item { PlayButtons(everything) }
                else if (empty != null) item { Empty(empty.first, empty.second) }
                above()
                itemsIndexed(shown, { _, t -> t.id }, { _, _ -> "song" }) { i, t ->
                    TrackRow(t, t.key == now, { Hub.play(shown, i) }, { Nav.menu = TrackMenu(t) },
                        number = if (numbered) (if (t.number > 0) t.number else i + 1).toString() else null)
                }
            }
            FastScroll(state, bottom) { i ->
                shown.getOrNull(i - aboveCount - 1)?.let { t ->
                    when (sort) {
                        Sort.ARTIST -> t.artist; Sort.LENGTH -> clock(t.duration); Sort.ADDED, Sort.RATING, Sort.PLAYS -> null; else -> t.title
                    }?.firstOrNull()?.uppercase().takeIf { sort != Sort.LENGTH } ?: if (sort == Sort.LENGTH) clock(t.duration) else null
                }
            }
        }
    }
}

@Composable
private fun FolderRow(f: Folder) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(10.dp)).clickable { Nav.open(Screen.InFolder(f.path)) }
        .heightIn(min = 60.dp).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Cover(f.all.firstOrNull(), Modifier.size(44.dp), name = f.name)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
        Label(f.name)
        val inside = if (f.children.isEmpty()) "" else if (f.children.size == 1) ", 1 folder" else ", ${f.children.size} folders"
        Label(songs(f.all.size) + inside, color = Dim, style = MaterialTheme.typography.bodyMedium)
    }
    IconBtn(Icons.Shuffle, "Shuffle ${f.name}", tint = Dim, size = 20.dp) { Hub.shufflePlay(f.all) }
}

@Composable
fun HomeScreen(data: LibraryData, bottom: Dp) = LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
    item {
        Header("Library", "${songs(data.tracks.size)}, ${totalTime(data.tracks.sumOf { it.duration })}", back = false) {
            IconBtn(Icons.Tune, "Settings") { Nav.open(Screen.Settings) }
        }
    }
    val tiles: List<Triple<String, ImageVector, Screen>> = listOf(
        Triple("Songs", Icons.Note, Screen.Songs), Triple("Albums", Icons.Album, Screen.Groups(GroupKind.ALBUM)),
        Triple("Artists", Icons.Person, Screen.Groups(GroupKind.ARTIST)), Triple("Playlists", Icons.Queue, Screen.Playlists),
        Triple("Rated", Icons.Star, Screen.SmartList(Smart.RATED)), Triple("Most played", Icons.Trend, Screen.SmartList(Smart.PLAYED)),
        Triple("Newest", Icons.Clock, Screen.SmartList(Smart.RECENT)), Triple("Years", Icons.Calendar, Screen.Groups(GroupKind.YEAR)),
        Triple("Genres", Icons.Tag, Screen.Groups(GroupKind.GENRE)),
    )
    items(tiles.chunked(3)) { row ->
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            for ((name, icon, to) in row) Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Panel).clickable { Nav.open(to) }.padding(12.dp, 12.dp)) {
                Icon(icon, null, Modifier.size(22.dp), tint = Olive)
                Spacer(Modifier.height(8.dp))
                Label(name, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    Remote.status?.let { s -> item { Label(s, Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp), color = Olive, style = MaterialTheme.typography.bodyMedium, lines = 2) } }
    if (data.tracks.isEmpty()) item {
        Empty("No music found", "Copy some onto the phone, or add a folder from your home network.")
        Pill("Open settings", Modifier.padding(horizontal = 28.dp), Icons.Tune) { Nav.open(Screen.Settings) }
    }
    val places = (if (data.folders.all.isEmpty()) emptyList() else listOf((if (data.picked.isEmpty()) "Folders" else "On this phone") to data.folders)) + data.picked
    for ((label, root) in places) {
        item { Text(label, Modifier.padding(start = 20.dp, top = 22.dp, bottom = 6.dp), color = Paper, style = MaterialTheme.typography.headlineSmall) }
        items(root.children, { it.path }) { FolderRow(it) }
        itemsIndexed(root.tracks, { _, t -> t.id }) { i, t -> TrackRow(t, t.key == Hub.current?.key, { Hub.play(root.tracks, i) }, { Nav.menu = TrackMenu(t) }) }
    }
}

@Composable
fun FolderScreen(data: LibraryData, path: String, bottom: Dp) {
    val f = remember(data, path) { data.folder(path) }
    if (f == null) return Column { Header("Folder"); Empty("This folder is gone", "It was moved, emptied or hidden since you opened it.") }
    TrackListScreen(f.name, f.tracks, bottom, sortId = "folder", playAll = f.all, aboveCount = f.children.size) {
        items(f.children, { it.path }) { FolderRow(it) }
    }
}

@Composable
fun GroupsScreen(data: LibraryData, kind: GroupKind, bottom: Dp) {
    val groups = data.groups(kind)
    Column {
        Header(kind.label, groups.size.toString())
        if (groups.isEmpty()) return Empty("Nothing here", "None of your files are tagged with this.")
        if (kind == GroupKind.ALBUM) {
            LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp, 0.dp, 12.dp, bottom),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(groups, { it.key }) { g ->
                    Column(Modifier.clip(RoundedCornerShape(8.dp)).combinedClickable(onLongClickLabel = "Play", onLongClick = { Hub.play(g.tracks, 0, false) }) { Nav.open(Screen.InGroup(kind, g.key)) }) {
                        Cover(g.tracks[0], Modifier.fillMaxWidth().aspectRatio(1f), letter = 34.sp)
                        Spacer(Modifier.height(5.dp))
                        Label(g.name, style = MaterialTheme.typography.bodyMedium)
                        Label(g.detail, color = Dim, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) { }
            }
        } else {
            val state = rememberLazyListState()
            Box(Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(bottom = bottom)) {
                    items(groups, { it.key }) { g ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(10.dp)).clickable { Nav.open(Screen.InGroup(kind, g.key)) }
                            .heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Cover(g.tracks[0], Modifier.size(44.dp), name = g.name)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Label(g.name)
                                Label(g.detail, color = Dim, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                FastScroll(state, bottom) { groups.getOrNull(it)?.name?.let { n -> if (kind == GroupKind.YEAR) n else n.take(1).uppercase() } }
            }
        }
    }
}

@Composable
fun GroupScreen(data: LibraryData, s: Screen.InGroup, bottom: Dp) {
    val g = remember(data, s) { data.group(s.kind, s.key) }
    if (g == null) return Column { Header("Not found"); Empty("Nothing here any more", "The files were moved or retagged since you opened this.") }
    if (s.kind != GroupKind.ALBUM) return TrackListScreen(g.name, g.tracks, bottom, sortId = s.kind.name)
    val year = g.tracks.maxOf { it.year }
    val now = Hub.current?.key
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("") { ListMenu(g.tracks) } }
        item {
            Row(Modifier.padding(horizontal = 20.dp).padding(bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
                Cover(g.tracks[0], Modifier.size(132.dp), large = true, shape = RoundedCornerShape(10.dp), letter = 48.sp)
                Spacer(Modifier.width(16.dp))
                Column {
                    Label(g.name, style = MaterialTheme.typography.headlineSmall.copy(fontStyle = FontStyle.Italic), lines = 3)
                    Label(g.detail, color = Olive, lines = 2)
                    Label(listOfNotNull(year.takeIf { it > 0 }?.toString(), songs(g.tracks.size), totalTime(g.tracks.sumOf { it.duration })).joinToString(", "),
                        color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item { PlayButtons(g.tracks) }
        itemsIndexed(g.tracks, { _, t -> t.id }) { i, t ->
            TrackRow(t, t.key == now, { Hub.play(g.tracks, i) }, { Nav.menu = TrackMenu(t) }, number = (if (t.number > 0) t.number else i + 1).toString())
        }
    }
}

@Composable
fun SmartScreen(data: LibraryData, kind: Smart, bottom: Dp) {
    // Taken once per visit, so rating or playing a song doesn't reshuffle the list under your finger.
    val list = remember(data, kind) {
        when (kind) {
            Smart.RECENT -> data.tracks.sortedByDescending { it.added }.take(300)
            Smart.PLAYED -> data.tracks.filter { (Store.stats[it.key]?.plays ?: 0) > 0 }.sortedByDescending { Store.stats[it.key]!!.plays }.take(300)
            Smart.RATED -> data.tracks.filter { Store.rating(it.key) > 0 }.sortedByDescending { Store.rating(it.key) }
        }
    }
    TrackListScreen(kind.label, list, bottom, empty = when (kind) {
        Smart.RECENT -> "No music found" to "Copy some into the phone's Music folder."
        Smart.PLAYED -> "Nothing played yet" to "A song counts once you've heard half of it."
        Smart.RATED -> "No ratings yet" to "Tap the stars in the player, or hold any song, to rate it."
    })
}

// Playlists

@Composable
fun NameDialog(title: String, start: String, done: (String) -> Unit, close: () -> Unit) {
    var text by remember { mutableStateOf(start) }
    val ok = { if (text.isNotBlank()) { done(text.trim()); close() } }
    AlertDialog(close, { TextButton(ok, enabled = text.isNotBlank()) { Text("Save") } }, dismissButton = { TextButton(close) { Text("Cancel") } },
        title = { Text(title) }, text = {
            OutlinedTextField(text, { text = it }, label = { Text("Name") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { ok() })
        })
}

@Composable
fun PlaylistsScreen(data: LibraryData, bottom: Dp) {
    var naming by remember { mutableStateOf(false) }
    if (naming) NameDialog("New playlist", "", { Store.createPlaylist(it) }) { naming = false }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Playlists") { IconBtn(Icons.Add, "New playlist") { naming = true } } }
        if (Store.playlists.isEmpty()) item { Empty("No playlists yet", "Make one with +, or hold a song and choose Add to playlist.") }
        items(Store.playlists, { it.id }) { p ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(10.dp)).clickable { Nav.open(Screen.InPlaylist(p.id)) }
                .heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(p.keys.firstNotNullOfOrNull { data.byKey[it] }, Modifier.size(44.dp), name = p.name)
                Spacer(Modifier.width(12.dp))
                Column { Label(p.name); Label(songs(p.keys.size), color = Dim, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}

private class Entry(val uid: Int, val key: String, val track: Track?)

@Composable
fun PlaylistScreen(data: LibraryData, id: Long, bottom: Dp) {
    val p = Store.playlists.find { it.id == id } ?: return Column { Header("Playlist"); Empty("Deleted", "This playlist no longer exists.") }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    if (renaming) NameDialog("Rename playlist", p.name, { Store.save(p.copy(name = it)) }) { renaming = false }
    if (deleting) AlertDialog({ deleting = false }, { TextButton({ deleting = false; Nav.back(); Store.deletePlaylist(id) }) { Text("Delete") } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } }, title = { Text("Delete ${p.name}?") }, text = { Text("The songs themselves stay on your phone.") })

    // Files missing right now keep their place in the saved playlist and are just not shown.
    var entries by remember(data, id) { mutableStateOf(p.keys.mapIndexed { i, k -> Entry(i, k, data.byKey[k]) }) }
    if (entries.size != p.keys.size) entries = p.keys.mapIndexed { i, k -> Entry(i, k, data.byKey[k]) }
    val shown = entries.filter { it.track != null }
    val tracks = shown.map { it.track!! }
    fun save(l: List<Entry>) { entries = l; Store.save(p.copy(keys = l.map { it.key })) }
    val state = rememberLazyListState()
    val order = rememberReorderableLazyListState(state) { from, to ->
        val a = entries.indexOfFirst { it.uid == from.key }
        val b = entries.indexOfFirst { it.uid == to.key }
        if (a >= 0 && b >= 0) entries = entries.toMutableList().apply { add(b, removeAt(a)) }
    }
    val now = Hub.current?.key
    Column {
        Header(p.name, "${songs(tracks.size)}, ${totalTime(tracks.sumOf { it.duration })}") {
            ListMenu(tracks) { close ->
                DropdownMenuItem({ Text("Rename") }, { renaming = true; close() })
                DropdownMenuItem({ Text("Delete playlist") }, { deleting = true; close() })
            }
        }
        LazyColumn(Modifier.weight(1f), state, PaddingValues(bottom = bottom)) {
            item { if (tracks.isEmpty()) Empty("This playlist is empty", "Hold a song anywhere and choose Add to playlist.") else PlayButtons(tracks) }
            itemsIndexed(shown, { _, e -> e.uid }) { i, e ->
                ReorderableItem(order, e.uid) {
                    TrackRow(e.track!!, e.key == now, { Hub.play(tracks, i) }, { Nav.menu = TrackMenu(e.track, "Remove from playlist") { save(entries - e) } }) {
                        Icon(Icons.Handle, "Drag to reorder", Modifier.draggableHandle(onDragStopped = { save(entries) }).holdStill().size(44.dp).padding(11.dp), tint = Dim)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylist(tracks: List<Track>) {
    var naming by remember { mutableStateOf(false) }
    val close = { Nav.adding = null }
    val keys = tracks.map { it.key }
    if (naming) NameDialog("New playlist", "", { Store.createPlaylist(it, keys); Hub.message = "Added to $it" }, close)
    else ModalBottomSheet(close, containerColor = Panel) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            Text("Add ${songs(tracks.size)} to", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = Paper, style = MaterialTheme.typography.headlineSmall)
            SheetRow(Icons.Add, "New playlist") { naming = true }
            for (p in Store.playlists) SheetRow(Icons.Queue, p.name) { Store.addTo(p.id, keys); Hub.message = "Added to ${p.name}"; close() }
        }
    }
}

// Song menu

class TrackMenu(val track: Track, val removeLabel: String? = null, val remove: () -> Unit = {})

@Composable
private fun SheetRow(icon: ImageVector, text: String, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).height(52.dp).padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = Dim)
        Spacer(Modifier.width(18.dp))
        Label(text)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackSheet(m: TrackMenu) {
    val t = m.track
    val close = { Nav.menu = null }
    ModalBottomSheet(close, containerColor = Panel) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(t, Modifier.size(56.dp))
                Spacer(Modifier.width(14.dp))
                Column {
                    Label(t.title, lines = 2)
                    Label(t.artistLine, color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
            }
            RatingBar(t.key, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            SheetRow(Icons.Play, "Play next") { Hub.playNext(listOf(t)); close() }
            SheetRow(Icons.Queue, "Add to queue") { Hub.enqueue(listOf(t)); close() }
            SheetRow(Icons.Add, "Add to playlist") { Nav.adding = listOf(t); close() }
            SheetRow(Icons.Album, t.album) { close(); Nav.open(Screen.InGroup(GroupKind.ALBUM, LibraryData.albumKey(t))) }
            for (a in t.artists) SheetRow(Icons.Person, a) { close(); Nav.open(Screen.InGroup(GroupKind.ARTIST, a.lowercase())) }
            SheetRow(Icons.Folder, t.folder.substringAfterLast('/')) { close(); Nav.open(Screen.InFolder(t.folder)) }
            if (m.removeLabel != null) SheetRow(Icons.Close, m.removeLabel) { m.remove(); close() }
            val plays = Store.stats[t.key]?.plays ?: 0
            Text("${t.fileName}\n${clock(t.duration)}, ${if (t.bitrate > 0) "${t.bitrate / 1000} kbps, " else ""}${"%.1f".format(t.size / 1e6)} MB, played $plays ${if (plays == 1) "time" else "times"}",
                Modifier.padding(horizontal = 24.dp, vertical = 12.dp), color = Dim, style = MaterialTheme.typography.bodyMedium)
            val fields by produceState(emptyList<Pair<String, String>>(), t.key) { value = withContext(Dispatchers.IO) { Tags.of(t.key) } }
            for ((name, value) in fields) Column(Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
                Text(name, color = Dim, style = MaterialTheme.typography.bodySmall)
                Text(value, color = Paper, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

// Search, queue, settings

@Composable
fun SearchScreen(data: LibraryData, bottom: Dp) {
    var query by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalFocusManager.current
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    val words = query.lowercase().split(' ').filter { it.isNotEmpty() }
    fun hit(s: String) = words.all { it in s }
    val found = remember(data, query) { if (words.isEmpty()) emptyList() else data.tracks.filter { hit(it.haystack) } }
    val folders = remember(data, query) {
        fun walk(f: Folder): List<Folder> = f.children.flatMap { listOf(it) + walk(it) }
        if (words.isEmpty()) emptyList() else (listOf(data.folders) + data.picked.map { it.second }).flatMap(::walk).filter { hit(it.name.lowercase()) }.take(4)
    }
    val groups = remember(data, query) {
        if (words.isEmpty()) emptyList() else listOf(GroupKind.ARTIST, GroupKind.ALBUM).flatMap { k -> data.groups(k).filter { hit(it.name.lowercase()) }.take(4) }
    }
    val now = Hub.current?.key
    Column {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp, 12.dp).focusRequester(focus), shape = RoundedCornerShape(28.dp),
            placeholder = { Text("Songs, artists, albums, folders") }, singleLine = true, leadingIcon = { Icon(Icons.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconBtn(Icons.Close, "Clear") { query = ""; focus.requestFocus() } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { keyboard.clearFocus() })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = bottom)) {
            if (words.isNotEmpty() && found.isEmpty() && folders.isEmpty()) item { Empty("No matches", "Nothing in your library contains “${query.trim()}”.") }
            items(folders, { it.path }) { FolderRow(it) }
            items(groups, { "${it.kind}${it.key}" }) { g ->
                Row(Modifier.fillMaxWidth().clickable { Nav.open(Screen.InGroup(g.kind, g.key)) }.heightIn(min = 52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(44.dp), Alignment.Center) { Icon(if (g.kind == GroupKind.ARTIST) Icons.Person else Icons.Album, null, tint = Olive) }
                    Spacer(Modifier.width(12.dp))
                    Column { Label(g.name); Label(g.detail, color = Dim, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (found.isNotEmpty()) item { Label(songs(found.size), Modifier.padding(20.dp, 12.dp), color = Olive, style = MaterialTheme.typography.bodyMedium) }
            itemsIndexed(found, { _, t -> t.id }) { i, t -> TrackRow(t, t.key == now, { keyboard.clearFocus(); Hub.play(found, i) }, { Nav.menu = TrackMenu(t) }) }
        }
    }
}

@Composable
fun QueueScreen(bottom: Dp) {
    val queue = Hub.queue
    val state = rememberLazyListState((Hub.index - 2).coerceAtLeast(0))
    // The list follows the finger at once; the player hears about the move when it ends.
    var moved by remember { mutableStateOf<List<QueueItem>?>(null) }
    LaunchedEffect(queue) { moved = null }
    val shown = moved ?: queue
    val order = rememberReorderableLazyListState(state) { from, to -> moved = (moved ?: Hub.queue).toMutableList().apply { add(to.index, removeAt(from.index)) } }
    val playing = queue.getOrNull(Hub.index)?.uid
    val left = queue.drop(Hub.index).sumOf { it.track.duration } - Hub.position
    Column {
        Header("Queue", if (queue.isEmpty()) null else "${songs(queue.size)}, ${totalTime(left)} left", back = false) {
            if (queue.isNotEmpty()) {
                IconBtn(Icons.Shuffle, if (Hub.shuffle) "Shuffle is on" else "Shuffle is off", tint = if (Hub.shuffle) Olive else Paper) { Hub.toggleShuffle() }
                ListMenu(queue.map { it.track }) { close -> DropdownMenuItem({ Text("Clear queue") }, { Hub.clearQueue(); close() }) }
            }
        }
        if (queue.isEmpty()) Empty("The queue is empty", "Tap any song and the rest of its list lines up here.")
        Box(Modifier.weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(bottom = bottom)) {
                itemsIndexed(shown, { _, q -> q.uid }) { i, q ->
                    ReorderableItem(order, q.uid) {
                        TrackRow(q.track, q.uid == playing, { if (q.uid == playing) Hub.toggle() else Hub.jump(i) },
                            { Nav.menu = TrackMenu(q.track, "Remove from queue") { Hub.remove(q.uid) } }) {
                            Icon(Icons.Handle, "Drag to reorder", Modifier.draggableHandle(onDragStopped = {
                                val from = Hub.queue.indexOfFirst { it.uid == q.uid }
                                val to = moved?.indexOfFirst { it.uid == q.uid } ?: -1
                                if (from >= 0 && to >= 0 && from != to) Hub.move(from, to) else moved = null
                            }).holdStill().size(44.dp).padding(11.dp), tint = if (q.uid == playing) InkOlive else Dim)
                        }
                    }
                }
            }
        }
    }
}

/** Logs in to a network share. It closes only once the folder has really been opened. */
@Composable
fun ConnectDialog(close: () -> Unit) {
    var server by rememberSaveable { mutableStateOf(Remote.lastServer) }
    var folder by rememberSaveable { mutableStateOf(Remote.lastFolder) }
    var user by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val connect: () -> Unit = {
        if (!busy) {
            busy = true
            problem = null
            scope.launch {
                problem = Remote.add(ShareAddress.parse(server, folder, user, password))
                busy = false
                if (problem == null) close()
            }
        }
    }
    AlertDialog(close, { TextButton(connect, enabled = !busy) { Text(if (busy) "Connecting" else "Connect") } }, dismissButton = { TextButton(close) { Text("Cancel") } },
        title = { Text("Add network folder") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                val next = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
                OutlinedTextField(server, { server = it; Remote.lastServer = it }, label = { Text("Server") }, placeholder = { Text("192.168.0.10") }, singleLine = true, keyboardOptions = next)
                OutlinedTextField(folder, { folder = it; Remote.lastFolder = it }, label = { Text("Folder") }, placeholder = { Text("Share/Music") }, singleLine = true, keyboardOptions = next)
                OutlinedTextField(user, { user = it }, label = { Text("Username (empty for guest)") }, singleLine = true, keyboardOptions = next)
                OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Password), keyboardActions = KeyboardActions { connect() })
                Text(problem ?: "The password is stored encrypted on this phone.", color = if (problem != null) Color(0xFFFFB4A0) else Dim, style = MaterialTheme.typography.bodyMedium)
            }
        })
}

@Composable
fun SettingsScreen(bottom: Dp) {
    val now = remember { mutableStateMapOf<String, Boolean>() }
    var local by remember { mutableStateOf(Store.prefs.getBoolean("local", true)) }
    var removing by remember { mutableStateOf<Source?>(null) }
    removing?.let { s ->
        AlertDialog({ removing = null }, { TextButton({ Remote.remove(s); removing = null }) { Text("Remove") } }, dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
            title = { Text("Remove ${s.label}?") }, text = { Text("Its songs leave the library. The files stay where they are.") })
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Settings") }
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Label("Network folders")
                Text(Remote.status ?: "Play music from a shared folder on your router, NAS or computer.", color = if (Remote.status != null) Olive else Dim, style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(8.dp)) {
                    Pill("Add folder", icon = Icons.Add) { Nav.connecting = true }
                    if (Remote.sources.isNotEmpty()) Pill("Rescan") { Remote.scan() }
                }
            }
        }
        items(Remote.sources, { it.id }) { s ->
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label(s.label)
                    val n = Library.data?.picked?.find { it.first == s.label }?.second?.all?.size ?: 0
                    Label(songs(n), color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
                IconBtn(Icons.Close, "Remove ${s.label}", tint = Dim) { removing = s }
            }
        }
        if (Remote.sources.isNotEmpty()) item {
            var held by remember { mutableStateOf<Long?>(null) }
            var clearing by remember { mutableStateOf(false) }
            LaunchedEffect(clearing) { held = withContext(Dispatchers.IO) { if (clearing) Remote.kept.clear(); Remote.kept.total() }; clearing = false }
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("Kept from the network" + (held?.let { ": ${it / 1_000_000} MB" } ?: ""))
                    Text("Songs you have played play again without using data.", color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
                Pill("Clear") { clearing = true }
            }
        }
        item {
            val flip = { v: Boolean -> local = v; Store.prefs.edit { putBoolean("local", v) }; Library.rescanSoon() }
            Row(Modifier.fillMaxWidth().clickable { flip(!local) }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("Music on this phone")
                    Text("Turn off to use network folders only.", color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
                Switch(local, flip)
            }
        }
        if (!local) return@LazyColumn
        item {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("Phone folders in the library")
                    Text("New music shows up by itself.", color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
                Pill("Rescan") { Library.rescanSoon(); Hub.message = "Rescanning" }
            }
        }
        items(Library.allFolders, { it.first }) { (path, count) ->
            val on = now[path] ?: Library.folderVisible(path)
            val flip = { v: Boolean -> now[path] = v; Store.setFolderVisible(path, v); Library.rescanSoon(400) }
            Row(Modifier.fillMaxWidth().clickable { flip(!on) }.heightIn(min = 60.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label(path.substringAfterLast('/'), color = if (on) Paper else Dim)
                    Label("${songs(count)} in ${path.substringBeforeLast('/', "storage")}", color = Dim, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.width(12.dp))
                Switch(on, flip)
            }
        }
    }
}
