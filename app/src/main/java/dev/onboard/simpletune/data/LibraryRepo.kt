package dev.onboard.simpletune.data

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** アプリ/サービス共有のライブラリ保持。MediaStore からフォルダ構造を構築する。 */
object LibraryRepo {
    private val _library = MutableStateFlow<Library?>(null)
    val library: StateFlow<Library?> = _library
    private val mutex = Mutex()

    /** タブに出せるフォルダの最大数。AA がいくつまでタブとして出すかは実機/DHU で確認中。 */
    const val MAX_TABS = 20


    suspend fun load(context: Context): Library? = mutex.withLock {
        val app = context.applicationContext
        val lib = withContext(Dispatchers.IO) {
            try {
                scan(app)
            } catch (e: SecurityException) {
                null // 権限なし
            }
        }
        if (lib != null) _library.value = lib
        lib
    }

    suspend fun ensureLoaded(context: Context): Library? = _library.value ?: load(context)

    private fun scan(context: Context): Library {
        val root = Folder("", "", null)
        val folders = hashMapOf("" to root)
        val tracks = LinkedHashMap<String, Track>()

        fun folderFor(rel: String): Folder {
            folders[rel]?.let { return it }
            val idx = rel.lastIndexOf('/')
            val parent = folderFor(if (idx < 0) "" else rel.substring(0, idx))
            return Folder(rel.substring(idx + 1), rel, parent).also {
                parent.subfolders.add(it)
                folders[rel] = it
            }
        }

        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.DURATION,
        )
        val selection = "${MediaStore.Audio.Media.IS_RINGTONE}=0 AND " +
            "${MediaStore.Audio.Media.IS_NOTIFICATION}=0 AND ${MediaStore.Audio.Media.IS_ALARM}=0"
        class Row(val id: Long, val name: String, val rel: String, val durationMs: Long)
        val rows = ArrayList<Row>()
        context.contentResolver.query(collection, projection, selection, null, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (c.moveToNext()) {
                val name = c.getString(iName) ?: continue
                rows.add(Row(c.getLong(iId), name, (c.getString(iPath) ?: "").trim('/'), c.getLong(iDur)))
            }
        }

        val excluded = Settings.excludedPaths.value

        for (r in rows) {
            // 除外フォルダは、タブ・キュー・検索すべてに効くよう、ここで落とす
            if (excluded.any { r.rel == it || r.rel.startsWith("$it/") }) continue
            val folder = folderFor(r.rel)
            val t = Track(r.id, ContentUris.withAppendedId(collection, r.id), r.name, r.durationMs, folder)
            folder.tracks.add(t)
            tracks[t.mediaId] = t
        }
        // タブ: ユーザーが設定したフォルダ(存在するもの)だけ。未設定なら空(AA では「再生中」だけが出る)
        val tabs = Settings.tabFolders.value.orEmpty().mapNotNull { folders[it] }.take(if (Settings.limitTabs4.value) 4 else MAX_TABS)
        return Library(root, folders, tracks, tabs)
    }
}
