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
        context.contentResolver.query(collection, projection, selection, null, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val iPath = c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)
            val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            while (c.moveToNext()) {
                val name = c.getString(iName) ?: continue
                val rel = (c.getString(iPath) ?: "").trim('/')
                val id = c.getLong(iId)
                val folder = folderFor(rel)
                val t = Track(id, ContentUris.withAppendedId(collection, id), name, c.getLong(iDur), folder)
                folder.tracks.add(t)
                tracks[t.mediaId] = t
            }
        }
        return Library(root, folders, tracks)
    }
}
