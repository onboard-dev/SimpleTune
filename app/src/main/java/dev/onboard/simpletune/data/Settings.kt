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

    /** Android Auto のタブに出すフォルダのパス(順序つき、最大20)。null/空=未設定(AA では「再生中」だけがタブに出る)。 */
    private val _tabFolders = MutableStateFlow<List<String>?>(null)
    /** 非表示にするフォルダのパス(配下も含めて、タブ・再生・検索から外す)。 */
    private val _excludedPaths = MutableStateFlow<Set<String>>(emptySet())

    /** true なら AA のタブを先頭4つに固定する(5つ目以降は保存したまま AA には出さない)。 */
    private val _limitTabs4 = MutableStateFlow(true)
    val limitTabs4: StateFlow<Boolean> = _limitTabs4

    /** 「タブを4つに固定」が ON のとき、AA が getRoot してから何秒後に 5 つ目以降のタブを追加するか(0=追加しない)。実験用。 */
    private val _tabsDelaySec = MutableStateFlow(5)
    val tabsDelaySec: StateFlow<Int> = _tabsDelaySec

    fun setTabsDelaySec(v: Int) {
        prefs.edit().putInt("tabsDelay", v).apply()
        _tabsDelaySec.value = v
    }

    val tabFolders: StateFlow<List<String>?> = _tabFolders
    val excludedPaths: StateFlow<Set<String>> = _excludedPaths

    fun init(context: Context) {
        prefs = context.getSharedPreferences("simpletune", Context.MODE_PRIVATE)
        _sortAscending.value = prefs.getBoolean("asc", true)
        _browsePath.value = prefs.getString("browse", null)
        _tabFolders.value = prefs.getString("tabs", null)?.split('\n')?.filter { it.isNotEmpty() }
        _excludedPaths.value = prefs.getStringSet("exc", emptySet())!!.toSet()
        _limitTabs4.value = prefs.getBoolean("tabs4", true)
        _tabsDelaySec.value = prefs.getInt("tabsDelay", 5)
    }

    fun setLimitTabs4(v: Boolean) {
        prefs.edit().putBoolean("tabs4", v).apply()
        _limitTabs4.value = v
    }

    fun setTabFolders(v: List<String>?) {
        prefs.edit().apply { if (v == null) remove("tabs") else putString("tabs", v.joinToString("\n")) }.apply()
        _tabFolders.value = v
    }

    fun setExcludedPaths(v: Set<String>) {
        prefs.edit().putStringSet("exc", v).apply()
        _excludedPaths.value = v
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
