package dev.onboard.simpletune.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import dev.onboard.simpletune.data.RideLog
import dev.onboard.simpletune.data.Folder
import dev.onboard.simpletune.data.Hit
import dev.onboard.simpletune.data.Library
import dev.onboard.simpletune.data.LibraryRepo
import dev.onboard.simpletune.data.Settings
import dev.onboard.simpletune.data.Track
import java.util.Locale

private val audioPermission =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

private val requestedPermissions =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(audioPermission, Manifest.permission.POST_NOTIFICATIONS)
    else arrayOf(audioPermission)

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

@Composable
fun MainScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val lib by LibraryRepo.library.collectAsState()
    val asc by Settings.sortAscending.collectAsState()
    val browsePath by Settings.browsePath.collectAsState()
    val ui by vm.ui.collectAsState()

    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, audioPermission) == PackageManager.PERMISSION_GRANTED)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = ContextCompat.checkSelfPermission(ctx, audioPermission) == PackageManager.PERMISSION_GRANTED
    }
    LaunchedEffect(Unit) {
        val missing = requestedPermissions.filter {
            ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }
    LaunchedEffect(granted) { if (granted) vm.reload() }

    val library = lib
    if (library == null) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!granted) {
                    Text("音楽ファイルへのアクセス許可が必要です")
                    Button(onClick = { permLauncher.launch(requestedPermissions) }, modifier = Modifier.padding(top = 16.dp)) {
                        Text("許可する")
                    }
                } else {
                    Text("ライブラリを読み込み中…")
                }
            }
        }
        return
    }

    // 表示中フォルダ (未設定/消えていれば Music → ルート)
    val current: Folder = browsePath?.let { library.foldersByPath[it] }
        ?: library.foldersByPath["Music"] ?: library.root
    val subfolders = remember(current, asc, library) { current.sortedSubfolders(asc) }
    val tracks = remember(current, asc, library) { current.sortedTracks(asc) }

    var showSearch by remember { mutableStateOf(false) }
    var showFilter by remember { mutableStateOf(false) }
    var showSetup by remember { mutableStateOf(false) }
    var searchSeed by remember { mutableStateOf("") }

    fun goUp() { current.parent?.let { vm.openFolder(it.path) } }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (text != null) {
                val term = vm.handleVoice(text) { goUp() }
                if (term != null) {
                    searchSeed = term
                    showSearch = true
                }
            }
        }
    }
    fun startVoice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        try { voiceLauncher.launch(i) } catch (_: Exception) { /* 音声認識が無い端末 */ }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(current, ui.mediaId) {
        val idx = tracks.indexOfFirst { it.mediaId == ui.mediaId }
        if (idx >= 0) listState.animateScrollToItem(subfolders.size + idx)
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // ---- 上部: 現在のフォルダ / 上へ / 並び順 / 検索 / 音声 ----
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { goUp() }, enabled = current.parent != null) {
                    Icon(Icons.Default.ArrowUpward, contentDescription = "フォルダを1つ上へ")
                }
                Text(
                    text = current.path.ifEmpty { "/" },
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                )
                TextButton(onClick = { vm.toggleSort() }) { Text(if (asc) "A→Z" else "Z→A") }
                val tight = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)
                TextButton(
                    onClick = {
                        RideLog.board(ctx, envSummary(ctx))
                        android.widget.Toast.makeText(ctx, "乗車前の記録をしました", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    contentPadding = tight, modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) { Text("載") }
                TextButton(
                    onClick = {
                                                RideLog.bug(ctx, envSummary(ctx)) { msg ->
                            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    },
                    contentPadding = tight, modifier = Modifier.defaultMinSize(minWidth = 1.dp),
                ) { Text("不") }
                IconButton(onClick = { vm.reload() }) { Icon(Icons.Default.Refresh, "再読み込み") }
                IconButton(onClick = { showFilter = true }) { Icon(Icons.Default.Tune, "表示設定") }
                IconButton(onClick = { startVoice() }) { Icon(Icons.Default.Mic, "音声操作") }
                IconButton(onClick = { searchSeed = ""; showSearch = true }) { Icon(Icons.Default.Search, "検索") }
            }
            HorizontalDivider()

            // ---- 中央: フォルダ内一覧 ----
            LazyColumn(Modifier.weight(1f), state = listState) {
                items(subfolders, key = { "d:" + it.path }) { f ->
                    ListItem(
                        modifier = Modifier.clickable { vm.openFolder(f.path) },
                        leadingContent = { Icon(Icons.Default.Folder, null) },
                        headlineContent = { Text(f.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = {
                            IconButton(onClick = { vm.playMediaId(f.mediaId) }) {
                                Icon(Icons.Default.PlayArrow, "このフォルダを再生")
                            }
                        },
                    )
                }
                items(tracks, key = { it.mediaId }) { t ->
                    val playing = t.mediaId == ui.mediaId
                    ListItem(
                        modifier = Modifier.clickable { vm.playMediaId(t.mediaId) },
                        colors = if (playing) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                        else ListItemDefaults.colors(),
                        leadingContent = { Icon(if (playing) Icons.Default.PlayArrow else Icons.Default.MusicNote, null) },
                        headlineContent = {
                            Text(
                                t.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (playing) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        trailingContent = { Text(fmt(t.durationMs)) },
                    )
                }
                if (subfolders.isEmpty() && tracks.isEmpty()) {
                    item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Text("このフォルダは空です") } }
                }
            }

            // ---- 下部: 再生パネル ----
            HorizontalDivider()
            PlayerPanel(vm, ui, library, onShowFolder = { id ->
                library.tracksById[id]?.let { vm.openFolder(it.folder.path) }
            })
        }
    }

    if (showFilter) {
        FilterDialog(
            currentPath = current.path,
            initialTabs = Settings.tabFolders.value.orEmpty().filter { library.foldersByPath.containsKey(it) }.take(LibraryRepo.MAX_TABS),
            onApply = { tabs, exc -> showFilter = false; vm.applyFilter(tabs, exc) },
            onDismiss = { showFilter = false },
            onOpenSetup = { showFilter = false; showSetup = true },
        )
    }
    if (showSetup) SetupDialog(onDismiss = { showSetup = false })

    if (showSearch) {
        SearchDialog(
            library = library,
            asc = asc,
            initialQuery = searchSeed,
            onVoice = { startVoice() },
            onDismiss = { showSearch = false },
            onPlay = { hit ->
                showSearch = false
                vm.playMediaId(when (hit) { is Hit.FolderHit -> hit.folder.mediaId; is Hit.TrackHit -> hit.track.mediaId })
            },
            onOpenFolder = { hit ->
                showSearch = false
                vm.openFolder(when (hit) { is Hit.FolderHit -> hit.folder.path; is Hit.TrackHit -> hit.track.folder.path })
            },
        )
    }
}

@Composable
private fun PlayerPanel(vm: MainViewModel, ui: PlayerUi, library: Library, onShowFolder: (String) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val dur = ui.durationMs
    val frac = if (dur > 0) (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(
            text = ui.title.ifEmpty { "停止中" },
            modifier = Modifier.fillMaxWidth().clickable(enabled = ui.mediaId != null) { ui.mediaId?.let(onShowFolder) },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium,
        )
        // 進捗バー: タップ/ドラッグで任意の位置へジャンプ
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(fmt(((dragging ?: frac) * dur).toLong()), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = dragging ?: frac,
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { vm.seekTo((it * dur).toLong()) }
                    dragging = null
                },
                enabled = dur > 0,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            Text(fmt(dur), style = MaterialTheme.typography.labelMedium)
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { vm.volumeDown() }) { Icon(Icons.Default.VolumeDown, "音量ダウン") }
            IconButton(onClick = { vm.previous() }) { Icon(Icons.Default.SkipPrevious, "前の曲") }
            IconButton(onClick = { vm.rewind() }) { Icon(Icons.Default.FastRewind, "巻き戻し") }
            FilledIconButton(onClick = { vm.togglePlay() }, modifier = Modifier.size(56.dp)) {
                Icon(if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, if (ui.isPlaying) "停止" else "再生")
            }
            IconButton(onClick = { vm.fastForward() }) { Icon(Icons.Default.FastForward, "早送り") }
            IconButton(onClick = { vm.next() }) { Icon(Icons.Default.SkipNext, "次の曲") }
            IconButton(onClick = { vm.volumeUp() }) { Icon(Icons.Default.VolumeUp, "音量アップ") }
        }
    }
}

@Composable
private fun SearchDialog(
    library: Library,
    asc: Boolean,
    initialQuery: String,
    onVoice: () -> Unit,
    onDismiss: () -> Unit,
    onPlay: (Hit) -> Unit,
    onOpenFolder: (Hit) -> Unit,
) {
    var query by remember { mutableStateOf(initialQuery) }
    val hits = remember(query, asc, library) { library.search(query, asc) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("曲名・フォルダ名の一部 (空白区切りでAND)") },
                    )
                    IconButton(onClick = onVoice) { Icon(Icons.Default.Mic, "音声入力") }
                    TextButton(onClick = onDismiss) { Text("閉じる") }
                }
                HorizontalDivider()
                if (query.isNotBlank()) {
                    Text("${hits.size} 件", modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = Color.Gray)
                }
                LazyColumn(Modifier.weight(1f)) {
                    items(hits) { hit ->
                        val (title, sub, isFolder) = when (hit) {
                            is Hit.FolderHit -> Triple(hit.folder.name, hit.folder.path, true)
                            is Hit.TrackHit -> Triple(hit.track.name, hit.track.folder.path, false)
                        }
                        ListItem(
                            leadingContent = { Icon(if (isFolder) Icons.Default.Folder else Icons.Default.MusicNote, null) },
                            headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingContent = {
                                Row {
                                    IconButton(onClick = { onOpenFolder(hit) }) { Icon(Icons.Default.FolderOpen, "フォルダを表示") }
                                    IconButton(onClick = { onPlay(hit) }) { Icon(Icons.Default.PlayArrow, "再生") }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 表示設定。
 * - タブに出すフォルダ(最大 MAX_TABS): 今開いているフォルダを追加 / ✕ で外す。Android Auto のタブになる
 * - 除外するフォルダ: 配下ごとタブ・再生・検索から外す (今開いているフォルダを追加 / ✕ で戻す)
 */
@Composable
private fun FilterDialog(
    currentPath: String,
    initialTabs: List<String>,
    onApply: (tabs: List<String>?, excluded: Set<String>) -> Unit,
    onDismiss: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    var tabs by remember { mutableStateOf(initialTabs) }
    var excluded by remember { mutableStateOf(Settings.excludedPaths.value) }
    var fixed4 by remember { mutableStateOf(Settings.limitTabs4.value) }
    var tabsDelay by remember { mutableStateOf(Settings.tabsDelaySec.value) }
    val label = currentPath.ifEmpty { "/" }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(16.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("表示設定", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onOpenSetup) { Text("初期設定チェック・診断ログ") }
                }
                LazyColumn(Modifier.weight(1f, fill = false).padding(top = 8.dp)) {
                    item {
                        Text(
                            "タブに出すフォルダ (最大${LibraryRepo.MAX_TABS}つ・${tabs.size}つ選択中)",
                            style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    items(tabs, key = { "t:$it" }) { p ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Folder, null, Modifier.padding(end = 8.dp))
                            Text(p, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            IconButton(onClick = { tabs = tabs - p }) { Icon(Icons.Default.Close, "タブから外す") }
                        }
                    }
                    if (tabs.isEmpty()) item { Text("なし(Android Auto では「再生中」だけを表示)", style = MaterialTheme.typography.bodySmall) }
                    item {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("タブを4つに固定", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "ONにすると先頭4つだけを Android Auto に出す(5つ目以降は保存したまま非表示)。AA が不安定なときの切り分け用",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            androidx.compose.material3.Switch(checked = fixed4, onCheckedChange = { fixed4 = it })
                        }
                        if (fixed4) {
                            Text(
                                "5個以上のタブの挿入タイミング(AA が getRoot してから)。「なし」は5つ目以降を出さない",
                                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (sec in listOf(0, 5, 10, 15)) {
                                    androidx.compose.material3.FilterChip(
                                        selected = tabsDelay == sec, onClick = { tabsDelay = sec },
                                        label = { Text(if (sec == 0) "なし" else "${sec}秒") },
                                    )
                                }
                            }
                        }
                    }
                    item {
                        TextButton(
                            onClick = { tabs = tabs + currentPath },
                            enabled = currentPath.isNotEmpty() && currentPath !in tabs && tabs.size < LibraryRepo.MAX_TABS,
                        ) { Text("今開いているフォルダをタブに追加: $label", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        Text("除外するフォルダ", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(vertical = 8.dp))
                        TextButton(
                            onClick = { excluded = excluded + currentPath },
                            enabled = currentPath.isNotEmpty() && currentPath !in excluded,
                        ) { Text("今開いているフォルダを除外: $label", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                    items(excluded.sorted(), key = { "e:$it" }) { p ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(p, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            IconButton(onClick = { excluded = excluded - p }) { Icon(Icons.Default.Close, "除外を解除") }
                        }
                    }
                    if (excluded.isEmpty()) item { Text("なし", style = MaterialTheme.typography.bodySmall) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("キャンセル") }
                    TextButton(onClick = {
                        // 変更が無ければタブ設定には触れない。空にしたら未設定(「再生中」だけ表示)
                        if (fixed4 != Settings.limitTabs4.value) Settings.setLimitTabs4(fixed4)
                        if (tabsDelay != Settings.tabsDelaySec.value) Settings.setTabsDelaySec(tabsDelay)
                        onApply(if (tabs == initialTabs) null else tabs, excluded)
                    }) { Text("適用") }
                }
            }
        }
    }
}
