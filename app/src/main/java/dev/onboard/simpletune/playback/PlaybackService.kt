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
        const val TAG = "SimpleTune"
    }

    override fun onCreate() {
        super.onCreate()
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
        session = MediaLibrarySession.Builder(this, player, LibraryCallback())
            .setSessionActivity(activityIntent)
            .build()

        audioManager = getSystemService(AudioManager::class.java)
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)

        scope.launch {
            val lib = LibraryRepo.ensureLoaded(this@PlaybackService)
            if (lib != null) restoreLastState(lib)
        }
        scope.launch { Settings.sortAscending.drop(1).collect { rebuildQueue() } }
        scope.launch {
            while (isActive) {
                delay(5_000)
                if (player.isPlaying) saveState()
            }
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
            val wasPlaying = player.playWhenReady || SystemClock.elapsedRealtime() - noisyAt < 3_000
            player.pause()
            saveState()
            // pause() のリスナーがフラグを下ろすので、フラグ設定は pause() の後
            if (wasPlaying) resumeOnReconnect = true
        }

        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.none { isBluetoothOutput(it) } || !resumeOnReconnect) return
            resumeOnReconnect = false
            // ルーティングが落ち着くのを少し待つ
            handler.postDelayed({
                if (player.mediaItemCount > 0) {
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

    private fun <T> pageOf(all: List<T>, page: Int, pageSize: Int): List<T> {
        val from = minOf(all.size.toLong(), page.toLong() * pageSize).toInt()
        val to = minOf(all.size.toLong(), from.toLong() + pageSize).toInt()
        return all.subList(from, to)
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            // 「おすすめ/最近」の要求には、「再生中」フォルダ(現在曲から後ろ)を返す
            if (params?.isRecent == true || params?.isSuggested == true) return@future LibraryResult.ofItem(nowRoot(), params)
            val root = awaitLibrary()?.root ?: Folder("", "", null)
            LibraryResult.ofItem(root.toMediaItem(), params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            val lib = awaitLibrary()
            if (mediaId == NOW_ID) return@future LibraryResult.ofItem(nowRoot(), null)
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
            if (parentId == NOW_ID) {
                awaitLibrary()
                val now = nowPlayingItems()
                return@future LibraryResult.ofItemList(ImmutableList.copyOf(now), params)
            }
            val folder = awaitLibrary()?.folderOfMediaId(parentId)
                ?: return@future LibraryResult.ofError<ImmutableList<MediaItem>>(LibraryResult.RESULT_ERROR_BAD_VALUE)
            val subfolders = folder.sortedSubfolders(asc)
            // Android Auto は先頭の項目の中身を「おすすめ」に使うので、ルートの先頭に「再生中」を置く
            val head = if (folder.path.isEmpty()) listOf(nowRoot()) else emptyList()
            val items = head + subfolders.map { it.toMediaItem() } + folder.sortedTracks(asc).map { it.toMediaItem() }
            LibraryResult.ofItemList(ImmutableList.copyOf(pageOf(items, page, pageSize)), params)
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
            LibraryResult.ofItemList(ImmutableList.copyOf(pageOf(hits, page, pageSize)), params)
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
            val lib = awaitLibrary()
            lib?.let { resumeItems(it) }
                ?: MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
        }
    }
}
