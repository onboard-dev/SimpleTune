package dev.onboard.simpletune.ui

import android.app.Application
import android.content.ComponentName
import android.media.AudioManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import dev.onboard.simpletune.data.LibraryRepo
import dev.onboard.simpletune.data.Settings
import dev.onboard.simpletune.playback.PlaybackService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PlayerUi(
    val isPlaying: Boolean = false,
    val mediaId: String? = null,
    val title: String = "",
    val positionMs: Long = 0,
    val durationMs: Long = 0,
)

class MainViewModel(private val app: Application) : AndroidViewModel(app) {

    private var controller: MediaController? = null
    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui

    private val audio = app.getSystemService(AudioManager::class.java)

    init {
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({ controller = future.get() }, MoreExecutors.directExecutor())

        viewModelScope.launch {
            while (isActive) {
                refresh()
                delay(250)
            }
        }
    }

    private fun refresh() {
        val c = controller ?: return
        val item = c.currentMediaItem
        val lib = LibraryRepo.library.value
        val fallbackDur = item?.mediaId?.let { lib?.tracksById?.get(it)?.durationMs } ?: 0L
        _ui.value = PlayerUi(
            isPlaying = c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING),
            mediaId = item?.mediaId,
            title = item?.mediaMetadata?.title?.toString().orEmpty(),
            positionMs = c.currentPosition.coerceAtLeast(0),
            durationMs = if (c.duration > 0) c.duration else fallbackDur,
        )
    }

    fun reload() {
        viewModelScope.launch { LibraryRepo.load(app) }
    }

    /** 表示設定を保存し、ライブラリを読み直す。tabs が null なら変更なし(タブ設定はそのまま)。 */
    fun applyFilter(tabs: List<String>?, excluded: Set<String>) {
        if (tabs != null) Settings.setTabFolders(tabs)
        Settings.setExcludedPaths(excluded)
        reload()
    }

    // ---- 再生操作 ----

    fun togglePlay() {
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
        } else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekTo(0)
            c.play()
        }
    }

    fun play() { controller?.let { if (it.playbackState == Player.STATE_IDLE) it.prepare(); it.play() } }
    fun pause() { controller?.pause() }
    fun next() { controller?.seekToNextMediaItem() }
    fun previous() { controller?.seekToPreviousMediaItem() }
    fun rewind() { controller?.seekBack() }
    fun fastForward() { controller?.seekForward() }
    fun seekTo(ms: Long) { controller?.seekTo(ms) }

    /** 曲またはフォルダ(mediaId)を指定して再生。サービス側が演奏順キューに展開する。 */
    fun playMediaId(id: String) {
        val c = controller ?: return
        c.setMediaItem(MediaItem.Builder().setMediaId(id).build())
        c.prepare()
        c.play()
    }

    fun volumeUp() = audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
    fun volumeDown() = audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)

    // ---- ブラウズ ----

    fun openFolder(path: String) = Settings.setBrowsePath(path)
    fun toggleSort() = Settings.setSortAscending(!Settings.sortAscending.value)

    /**
     * 音声コマンド。コマンドとして処理できたら null、
     * 曲名/フォルダ名の検索語だった場合はその語を返す。
     */
    fun handleVoice(text: String, goUp: () -> Unit): String? {
        when (VoiceCommands.parse(text)) {
            VoiceCommand.Play -> play()
            VoiceCommand.Pause -> pause()
            VoiceCommand.Next -> next()
            VoiceCommand.Previous -> previous()
            VoiceCommand.FastForward -> fastForward()
            VoiceCommand.Rewind -> rewind()
            VoiceCommand.FolderUp -> goUp()
            VoiceCommand.VolumeUp -> volumeUp()
            VoiceCommand.VolumeDown -> volumeDown()
            is VoiceCommand.Search -> return VoiceCommands.searchTerm(text)
        }
        return null
    }

    override fun onCleared() {
        controller?.release()
        controller = null
    }
}
