package dev.onboard.simpletune.playback

import android.app.PendingIntent
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import dev.onboard.simpletune.MainActivity
import dev.onboard.simpletune.data.DiagLog
import dev.onboard.simpletune.data.Folder
import dev.onboard.simpletune.data.Library
import dev.onboard.simpletune.data.LibraryRepo
import dev.onboard.simpletune.data.PlayQueue
import dev.onboard.simpletune.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 再生サービス。Android Auto(MediaBrowser) / Google アシスタント / アプリ画面 すべてここ経由。
 * - Bluetooth 切断で一時停止(位置保持)、再接続で続きから再開
 * - キューは「ライブラリ全体をフォルダ名順に平坦化」したもの。曲を選ぶとその位置から順に演奏
 */
class PlaybackService : MediaLibraryService() {

    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager

    private var resumeOnReconnect = false
    private var noisyAt = 0L

    private val asc get() = Settings.sortAscending.value

    private companion object {
        const val BEHIND = 20
        const val AHEAD = 100
        const val SLACK = 20
        const val NOW_ID = "now"
        const val NOW_MAX = 30
        const val NOW_NEXT_WIDE = 14 // 再生画面(タイトル行)のファイル名の表示幅(全角換算)
        const val SUB_WIDE = 17 // サブ行のファイル名の表示幅(全角換算)
        const val HOST_ITEM_LIMIT = 20 // Android Auto ホストが 1 画面に表示する最大件数
        const val TAG = "SimpleTune"
    }

    override fun onCreate() {
        super.onCreate()
        DiagLog.log("service", "onCreate pid=${android.os.Process.myPid()} library=${LibraryRepo.library.value != null}")
        DiagLog.log("service", dev.onboard.simpletune.data.RideLog.pmProbe(this))
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                DiagLog.log("player", "playWhenReady=$playWhenReady reason=$reason")
                when {
                    playWhenReady -> resumeOnReconnect = false
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ->
                        noisyAt = SystemClock.elapsedRealtime()
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ->
                        resumeOnReconnect = false
                }
                if (!playWhenReady) saveState()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                saveState()
                handler.post {
                    slideWindow()
                    notifyNowChanged()
                }
            }
        })

        val activityIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaLibrarySession.Builder(this, nowNextPlayer(player), LibraryCallback())
            .setSessionActivity(activityIntent)
            // AA が「再生専用」扱いにする不具合の切り分け(v1.0.8): セッション名をパッケージ名にする(Auxio と同じ)
            .setId(packageName)
            .build()

        DiagLog.probe = {
            val ctrls = session?.connectedControllers?.joinToString(",") { it.packageName } ?: "none"
            "service=alive controllers=[$ctrls] playWhenReady=${player.playWhenReady} state=${player.playbackState} items=${player.mediaItemCount}"
        }
        audioManager = getSystemService(AudioManager::class.java)
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)

        scope.launch {
            val lib = LibraryRepo.ensureLoaded(this@PlaybackService)
            if (lib != null) restoreLastState(lib)
        }
        scope.launch { Settings.sortAscending.drop(1).collect { rebuildQueue() } }
        // 表示設定(対象/除外フォルダ)でライブラリが変わったら、AA のタブ一覧を更新させる
        scope.launch { LibraryRepo.library.drop(1).collect { session?.notifyChildrenChanged("d:", 1, null) } }
        scope.launch {
            while (isActive) {
                delay(5_000)
                if (player.isPlaying) saveState()
            }
        }
    }

    /** 表示幅(全角=1、半角=0.5)で [maxWide] 文字分に切り詰める。折り返し防止用。 */
    private fun crop(text: String, maxWide: Int = NOW_NEXT_WIDE): String {
        var w = 0.0
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val cw = if (cp < 0x80 || cp in 0xFF61..0xFF9F) 0.5 else 1.0 // ASCII/半角カナは半角幅
            if (w + cw > maxWide) break
            w += cw
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    /**
     * 再生画面(Android Auto/通知)に出すメタデータを「今 / 次 / 次の次」にする。
     * 曲名(1行目)="🟦 再生中" + 改行 + "🟥 次の曲"、アーティスト(2行目)="🟩 次の次の曲"。
     * ファイル名は全角14文字分(サブ行は17文字分)で切る。曲が変わるとメタデータ変更イベントでセッションが再取得する。
     * 行数・折り返し・改行の扱いは AA 側が決める(実験的)。
     */
    private fun nowNextPlayer(p: ExoPlayer): Player = object : ForwardingPlayer(p) {
        override fun getMediaMetadata(): MediaMetadata {
            val base = super.getMediaMetadata()
            val cur = p.currentMediaItemIndex
            if (cur < 0 || p.mediaItemCount == 0) return base
            fun titleAt(i: Int) = if (i in 0 until p.mediaItemCount)
                p.getMediaItemAt(i).mediaMetadata.title?.toString().orEmpty() else ""
            val now = titleAt(cur).ifEmpty { base.title?.toString().orEmpty() }
            val n1 = titleAt(cur + 1)
            val n2 = titleAt(cur + 2)
            val title = "🟦 ${crop(now)}" + if (n1.isEmpty()) "" else "\n🟥 ${crop(n1)}"
            return base.buildUpon()
                .setTitle(title)
                .setArtist(if (n2.isEmpty()) "" else "🟩 ${crop(n2, SUB_WIDE)}")
                .setAlbumTitle("")
                .build()
        }
    }

    // ---- Bluetooth: 切断で停止(位置保持)、再接続で続きから ----

    private fun isBluetoothOutput(d: AudioDeviceInfo): Boolean {
        if (!d.isSink) return false
        if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
        return Build.VERSION.SDK_INT >= 31 &&
            (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET || d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.none { isBluetoothOutput(it) }) return
            DiagLog.log("bt", "output removed playWhenReady=${player.playWhenReady}")
            val wasPlaying = player.playWhenReady || SystemClock.elapsedRealtime() - noisyAt < 3_000
            player.pause()
            saveState()
            // pause() のリスナーがフラグを下ろすので、フラグ設定は pause() の後
            if (wasPlaying) resumeOnReconnect = true
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.none { isBluetoothOutput(it) }) return
            DiagLog.log("bt", "output added resumeOnReconnect=$resumeOnReconnect items=${player.mediaItemCount}")
            DiagLog.log("bt", dev.onboard.simpletune.data.RideLog.pmProbe(this@PlaybackService))
            if (!resumeOnReconnect) return
            resumeOnReconnect = false
            // ルーティングが落ち着くのを少し待つ
            handler.postDelayed({
                if (player.mediaItemCount > 0) {
                    DiagLog.log("bt", "auto resume play()")
                    player.prepare()
                    player.play()
                }
            }, 1_500)
        }
    }

    // ---- 状態の保存/復元 ----

    private fun saveState() {
        val id = player.currentMediaItem?.mediaId ?: return
        Settings.saveResume(id, player.currentPosition)
    }

    private fun resumeItems(lib: Library): MediaItemsWithStartPosition? {
        val id = Settings.lastMediaId ?: return null
        val q = lib.queueFor(Settings.scopePath, asc).takeIf { id in it.indexById }
            ?: lib.tracksById[id]?.let { lib.queueFor(it.folder.path, asc) } ?: return null
        val idx = q.indexById[id] ?: return null
        val (items, start) = window(q, idx)
        return MediaItemsWithStartPosition(items, start, Settings.lastPositionMs)
    }

    // ---- キューの窓: 演奏順は全体だが、プレイヤーには現在曲の前後だけ載せる ----

    private fun window(q: PlayQueue, idx: Int): Pair<List<MediaItem>, Int> {
        val s = maxOf(0, idx - BEHIND)
        val e = minOf(q.tracks.size, idx + AHEAD + 1)
        return q.tracks.subList(s, e).map { it.toMediaItem() } to (idx - s)
    }

    /** 現在曲が進んだら、窓の前後を足し引きして現在曲の周辺を保つ。 */
    private fun slideWindow() {
        val n = player.mediaItemCount
        if (n == 0) return
        val q = LibraryRepo.library.value?.queueFor(Settings.scopePath, asc) ?: return
        val first = q.indexById[player.getMediaItemAt(0).mediaId] ?: return
        val cur = q.indexById[player.currentMediaItem?.mediaId ?: return] ?: return
        val wantStart = maxOf(0, cur - BEHIND)
        val wantEnd = minOf(q.tracks.size, cur + AHEAD + 1)
        var start = first
        var end = first + n
        if (start < wantStart - SLACK) {
            player.removeMediaItems(0, wantStart - start)
            start = wantStart
        }
        if (end > wantEnd + SLACK) {
            player.removeMediaItems(player.mediaItemCount - (end - wantEnd), player.mediaItemCount)
            end = wantEnd
        }
        if (end < wantEnd) player.addMediaItems(q.tracks.subList(end, wantEnd).map { it.toMediaItem() })
        if (start > wantStart) player.addMediaItems(0, q.tracks.subList(wantStart, start).map { it.toMediaItem() })
    }

    private fun restoreLastState(lib: Library) {
        if (player.mediaItemCount > 0) return
        val r = resumeItems(lib) ?: return
        player.setMediaItems(r.mediaItems, r.startIndex, r.startPositionMs)
        player.prepare()
    }

    /** 昇順/降順が切り替わったらキューを並べ直し、再生中の曲と位置は維持する。 */
    private fun rebuildQueue() {
        val id = player.currentMediaItem?.mediaId ?: return
        val lib = LibraryRepo.library.value ?: return
        val q = lib.queueFor(Settings.scopePath, asc)
        val idx = q.indexById[id] ?: return
        val (items, start) = window(q, idx)
        player.setMediaItems(items, start, player.currentPosition)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        DiagLog.log("service", "onDestroy")
        DiagLog.probe = null
        saveState()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    // ---- ライブラリ/再生コールバック ----

    private fun nowRoot(): MediaItem = MediaItem.Builder()
        .setMediaId(NOW_ID)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle("再生中").setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
        )
        .build()

    /** 現在曲から後ろの曲(キューの代わり)。プレイヤーが空なら最後に再生した曲から。 */
    private fun nowPlayingItems(): List<MediaItem> {
        val n = player.mediaItemCount
        if (n > 0) {
            val from = player.currentMediaItemIndex
            return (from until minOf(n, from + NOW_MAX)).map { player.getMediaItemAt(it) }
        }
        val lib = LibraryRepo.library.value ?: return emptyList()
        val id = Settings.lastMediaId ?: return emptyList()
        val q = lib.queueFor(Settings.scopePath, asc)
        val i = q.indexById[id] ?: return emptyList()
        return q.tracks.subList(i, minOf(q.tracks.size, i + NOW_MAX)).map { it.toMediaItem() }
    }

    /** 曲が変わるたびに「おすすめ」(再生中フォルダ)を入れ直す。 */
    private fun notifyNowChanged() {
        session?.notifyChildrenChanged(NOW_ID, nowPlayingItems().size, null)
    }

    private suspend fun awaitLibrary(): Library? =
        withTimeoutOrNull(15_000) { LibraryRepo.ensureLoaded(this@PlaybackService) }

    /**
     * 仮想フォルダ(表示上限を超えた「続き」): 全項目のうち [from, to) の範囲。
     * [search]=false なら key はフォルダパス (`g:`)、true なら検索クエリ (`s:`)。
     */
    private class GroupId(val search: Boolean, val key: String, val from: Int, val to: Int)

    private fun groupId(search: Boolean, key: String, from: Int, to: Int) =
        "${if (search) "s" else "g"}:$key|$from|$to"

    private fun parseGroupId(id: String): GroupId? {
        val search = when {
            id.startsWith("g:") -> false
            id.startsWith("s:") -> true
            else -> return null
        }
        val parts = id.substring(2).split('|')
        if (parts.size < 3) return null
        val to = parts[parts.size - 1].toIntOrNull() ?: return null
        val from = parts[parts.size - 2].toIntOrNull() ?: return null
        return GroupId(search, parts.dropLast(2).joinToString("|"), from, to)
    }

    /** all[from, to) が表示上限以内ならそのまま、超えるなら先頭を見せて残りを「続き」にする(多段)。 */
    private fun layoutGroups(search: Boolean, key: String, all: List<MediaItem>, from: Int, to: Int): List<MediaItem> {
        val n = to - from
        if (n <= HOST_ITEM_LIMIT) return all.subList(from, to)
        // 先頭の (上限-1) 件はそのまま見せ、最後の1枠を「続き」(残り全部の仮想フォルダ)にする。
        // 続きを開いたときも同じ規則で再帰的に分割される。
        val shown = HOST_ITEM_LIMIT - 1
        val s = from + shown
        val a = all[s].mediaMetadata.title ?: ""
        val b = all[to - 1].mediaMetadata.title ?: ""
        return all.subList(from, s) + groupItem(groupId(search, key, s, to), "続き: $a 〜 $b")
    }

    private fun groupItem(id: String, title: String): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()
        )
        .build()

    // ---- 実験: 「タブを4つに固定」ON のとき、5 つ目以降は AA の getRoot から一定時間後に、こっそり追加する ----
    @Volatile private var tabsExpanded = false
    private var lastGearRoot = 0L
    private var expandJob: kotlinx.coroutines.Job? = null

    private fun visibleTabs(lib: Library): List<Folder> =
        if (Settings.limitTabs4.value && !tabsExpanded) lib.tabs.take(4) else lib.tabs

    private fun scheduleTabExpansion() {
        val now = android.os.SystemClock.elapsedRealtime()
        val fresh = now - lastGearRoot > 30_000L // 30 秒以内の連続 getRoot は同じ接続とみなす
        lastGearRoot = now
        val delaySec = Settings.tabsDelaySec.value
        if (!Settings.limitTabs4.value || delaySec <= 0 || !fresh) return
        tabsExpanded = false
        expandJob?.cancel()
        val total = LibraryRepo.library.value?.tabs?.size ?: 0
        DiagLog.log("tabs", "getRoot: 4タブで返し、${delaySec}秒後に${total}タブへ増やす")
        expandJob = scope.launch {
            delay(delaySec * 1000L)
            tabsExpanded = true
            val n = LibraryRepo.library.value?.tabs?.size ?: 0
            DiagLog.log("tabs", "${delaySec}秒経過: タブを${n}個に増やして notifyChildrenChanged")
            session?.notifyChildrenChanged("d:", n, null)
        }
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            DiagLog.log(
                "conn",
                "connect pkg=${controller.packageName} uid=${controller.uid} " +
                    "auto=${session.isAutoCompanionController(controller)} notif=${session.isMediaNotificationController(controller)}"
            )
            if (controller.packageName.contains("gearhead")) {
                DiagLog.log("conn", dev.onboard.simpletune.data.RideLog.pmProbe(this@PlaybackService))
            }
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).build()
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            DiagLog.log("conn", "disconnect pkg=${controller.packageName}")
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            DiagLog.log("browse", "getRoot pkg=${browser.packageName} recent=${params?.isRecent} suggested=${params?.isSuggested}")
            if (browser.packageName.contains("gearhead")) scheduleTabExpansion()
            // 「おすすめ/最近」の要求には、「再生中」フォルダ(現在曲から後ろ)を返す
            if (params?.isRecent == true || params?.isSuggested == true) return@future LibraryResult.ofItem(nowRoot(), params)
            // レガシー(AA)経由の onGetRoot は media3 がメインスレッドで future.get() するため、
            // ここで IO のロード完了を待つとメインスレッドへ戻れずデッドロック(ANR)になる。待たずに返す。
            LibraryResult.ofItem(Folder("", "", null).toMediaItem(), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            val lib = awaitLibrary()
            if (mediaId == NOW_ID) return@future LibraryResult.ofItem(nowRoot(), null)
            if (parseGroupId(mediaId) != null) return@future LibraryResult.ofItem(groupItem(mediaId, "…"), null)
            val item = lib?.tracksById?.get(mediaId)?.toMediaItem()
                ?: lib?.folderOfMediaId(mediaId)?.toMediaItem()
            if (item != null) LibraryResult.ofItem(item, null)
            else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            try {
            DiagLog.log("browse", "getChildren pkg=${browser.packageName} parent=$parentId")
            if (parentId == NOW_ID) {
                awaitLibrary()
                val now = nowPlayingItems()
                return@future LibraryResult.ofItemList(ImmutableList.copyOf(now), params)
            }
            val lib = awaitLibrary()
            val group = parseGroupId(parentId)
            if (group != null && group.search) {
                val hits = lib?.search(group.key, asc)?.map { it.toMediaItem() } ?: emptyList()
                val part = if (page == 0 && group.to <= hits.size) layoutGroups(true, group.key, hits, group.from, group.to) else emptyList()
                return@future LibraryResult.ofItemList(ImmutableList.copyOf(part), params)
            }
            val folder = lib?.foldersByPath?.get(group?.key ?: parentId.removePrefix("d:").takeIf { parentId.startsWith("d:") })
                ?: return@future LibraryResult.ofError<ImmutableList<MediaItem>>(LibraryResult.RESULT_ERROR_BAD_VALUE)
            // ルートは「タブに出すフォルダ」(設定)だけを並べる。それ以外は通常のフォルダ内容
            val all = if (group == null && folder.path.isEmpty()) {
                visibleTabs(lib).map { it.toMediaItem() }
            } else {
                folder.sortedSubfolders(asc).map { it.toMediaItem() } +
                    folder.sortedTracks(asc).map { it.toMediaItem() }
            }
            // Android Auto のホストは 1 画面 20 件までしか表示しない(超過分は切り捨て)ので、
            // 20 件を超える場合は順序を保ったまま仮想フォルダ(「A 〜 B」)に分割する
            val laidOut = layoutGroups(false, folder.path, all, group?.from ?: 0, group?.to ?: all.size)
            // タブが未設定のときだけ、ルートに「再生中」を出す(設定済みならユーザーが選んだタブだけ)
            val head = if (group == null && folder.path.isEmpty() && visibleTabs(lib).isEmpty()) listOf(nowRoot()) else emptyList()
            val result = if (page == 0) head + laidOut else emptyList()
            DiagLog.log("browse", "getChildren parent=$parentId -> ${result.size}/${all.size}")
            LibraryResult.ofItemList(ImmutableList.copyOf(result), params)
            } catch (e: Throwable) {
                Log.e(TAG, "onGetChildren failed parent=$parentId", e)
                LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            val n = awaitLibrary()?.search(query, asc)?.size ?: 0
            session.notifySearchResultChanged(browser, query, n, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val hits = awaitLibrary()?.search(query, asc)?.map { it.toMediaItem() } ?: emptyList()
            // 検索結果も 1 画面 20 件までしか表示されないので、超える分は「続き」にする
            val part = if (page == 0) layoutGroups(true, query, hits, 0, hits.size) else emptyList()
            LibraryResult.ofItemList(ImmutableList.copyOf(part), params)
        }

        /**
         * 曲/フォルダ/音声検索("〇〇を再生")のいずれで来ても、
         * 「ライブラリ全体の演奏順キュー + 開始位置」に展開する。
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            val empty = MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
            val lib = awaitLibrary() ?: return@future empty
            val first = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                ?: return@future empty
            val query = first.requestMetadata.searchQuery
            // 再生範囲: 曲→その曲のフォルダ / フォルダ→そのフォルダ(再帰)
            var scopeFolder: Folder? = null
            val target = when {
                !query.isNullOrBlank() -> lib.bestTrackFor(query, asc)
                first.mediaId.startsWith("t:") -> lib.tracksById[first.mediaId]
                first.mediaId.startsWith("d:") -> lib.folderOfMediaId(first.mediaId)?.let {
                    scopeFolder = it
                    lib.firstTrackIn(it, asc)
                }
                else -> null
            } ?: return@future empty
            val scopePath = (scopeFolder ?: target.folder).path
            Settings.scopePath = scopePath
            val q = lib.queueFor(scopePath, asc)
            val idx = q.indexById[target.mediaId] ?: return@future empty
            val pos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs
            val (items, start) = window(q, idx)
            MediaItemsWithStartPosition(items, start, pos)
        }

        /** Bluetooth機器のメディアボタン再生などでプロセスが死んでいた場合の再開。 */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            DiagLog.log("conn", "playbackResumption pkg=${controller.packageName}")
            val lib = awaitLibrary()
            lib?.let { resumeItems(it) }
                ?: MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
        }
    }
}
