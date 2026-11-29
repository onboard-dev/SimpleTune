package dev.onboard.simpletune.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 昇順/降順、表示中フォルダ、最後に再生していた曲と位置の永続化。 */
object Settings {
    private lateinit var prefs: SharedPreferences
    private val _sortAscending = MutableStateFlow(true)
    private val _browsePath = MutableStateFlow<String?>(null)

    val sortAscending: StateFlow<Boolean> = _sortAscending
    val browsePath: StateFlow<String?> = _browsePath

    fun init(context: Context) {
        prefs = context.getSharedPreferences("simpletune", Context.MODE_PRIVATE)
        _sortAscending.value = prefs.getBoolean("asc", true)
        _browsePath.value = prefs.getString("browse", null)
    }

    fun setSortAscending(v: Boolean) {
        prefs.edit().putBoolean("asc", v).apply()
        _sortAscending.value = v
    }

    fun setBrowsePath(p: String) {
        prefs.edit().putString("browse", p).apply()
        _browsePath.value = p
    }

    /** 再生キューの範囲(再生を始めたフォルダのパス。ルートは空文字)。 */
    var scopePath: String
        get() = prefs.getString("scope", "") ?: ""
        set(v) { prefs.edit().putString("scope", v).apply() }

    val lastMediaId: String? get() = prefs.getString("lastId", null)
    val lastPositionMs: Long get() = prefs.getLong("lastPos", 0L)

    fun saveResume(mediaId: String, positionMs: Long) {
        prefs.edit().putString("lastId", mediaId).putLong("lastPos", positionMs).apply()
    }
}
