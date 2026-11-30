package dev.onboard.simpletune.data

import android.net.Uri

/** フォルダ名・ファイル名の自然順比較 (大文字小文字無視、数字は数値として比較)。ID3タグは使わない。 */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ie = i
                while (ie < a.length && a[ie].isDigit()) ie++
                var je = j
                while (je < b.length && b[je].isDigit()) je++
                val na = a.substring(i, ie).trimStart('0')
                val nb = b.substring(j, je).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ie
                j = je
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        val c = (a.length - i) - (b.length - j)
        return if (c != 0) c else a.compareTo(b)
    }

    fun order(asc: Boolean): Comparator<String> = if (asc) this else this.reversed()
}

class Folder(val name: String, val path: String, val parent: Folder?) {
    val subfolders = mutableListOf<Folder>()
    val tracks = mutableListOf<Track>()
    val mediaId get() = "d:$path"

    fun sortedSubfolders(asc: Boolean): List<Folder> =
        subfolders.sortedWith(compareBy(NaturalOrder.order(asc)) { it.name })

    fun sortedTracks(asc: Boolean): List<Track> =
        tracks.sortedWith(compareBy(NaturalOrder.order(asc)) { it.fileName })
}

class Track(
    val id: Long,
    val uri: Uri,
    val fileName: String,
    val durationMs: Long,
    val folder: Folder,
) {
    val name: String = fileName.substringBeforeLast('.', fileName)
    val mediaId: String = "t:" + (if (folder.path.isEmpty()) "" else folder.path + "/") + fileName
    internal val haystack: String = (folder.path + "/" + fileName).lowercase()
}

/** 演奏順に平坦化したキュー。 */
class PlayQueue(val tracks: List<Track>) {
    val indexById: Map<String, Int> = tracks.withIndex().associate { it.value.mediaId to it.index }
}

sealed class Hit {
    class FolderHit(val folder: Folder) : Hit()
    class TrackHit(val track: Track) : Hit()
}

class Library(
    val root: Folder,
    val foldersByPath: Map<String, Folder>,
    val tracksById: Map<String, Track>,
    /** Android Auto のタブになるフォルダ(ルート直下として見せる)。 */
    val tabs: List<Folder> = emptyList(),
) {
    private val ascQueue by lazy { PlayQueue(flatten(root, true)) }
    private val descQueue by lazy { PlayQueue(flatten(root, false)) }

    fun queue(asc: Boolean): PlayQueue = if (asc) ascQueue else descQueue

    private val scopedQueues = java.util.concurrent.ConcurrentHashMap<String, PlayQueue>()

    /** 指定フォルダ(再帰)だけの演奏キュー。再生を始めたフォルダの範囲で止まる。 */
    fun queueFor(folderPath: String, asc: Boolean): PlayQueue {
        val folder = foldersByPath[folderPath] ?: return queue(asc)
        return scopedQueues.getOrPut("$asc|$folderPath") { PlayQueue(flatten(folder, asc)) }
    }

    /** サブフォルダ(先)→ファイルの順で再帰的に平坦化。画面表示順と同じ。 */
    fun flatten(folder: Folder, asc: Boolean): List<Track> {
        val out = ArrayList<Track>()
        fun walk(f: Folder) {
            f.sortedSubfolders(asc).forEach { walk(it) }
            out.addAll(f.sortedTracks(asc))
        }
        walk(folder)
        return out
    }

    fun firstTrackIn(folder: Folder, asc: Boolean): Track? = flatten(folder, asc).firstOrNull()

    fun folderOfMediaId(id: String): Folder? =
        if (id.startsWith("d:")) foldersByPath[id.removePrefix("d:")] else null

    /** 部分一致検索 (空白区切りは AND)。フォルダ名・ファイル名・パスが対象。 */
    fun search(query: String, asc: Boolean, limit: Int = 300): List<Hit> {
        val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val hits = ArrayList<Hit>()
        foldersByPath.values
            .filter { it.path.isNotEmpty() && tokens.all { t -> it.path.lowercase().contains(t) } }
            .sortedWith(compareBy(NaturalOrder.order(asc)) { it.path })
            .forEach { hits.add(Hit.FolderHit(it)) }
        for (t in queue(asc).tracks) {
            if (hits.size >= limit) break
            if (tokens.all { t.haystack.contains(it) }) hits.add(Hit.TrackHit(t))
        }
        return hits.take(limit)
    }

    /** 音声検索用: 最良の1曲を返す。ファイル名一致を優先。 */
    fun bestTrackFor(query: String, asc: Boolean): Track? {
        val hits = search(query, asc)
        hits.firstOrNull { it is Hit.TrackHit }?.let { return (it as Hit.TrackHit).track }
        return (hits.firstOrNull() as? Hit.FolderHit)?.let { firstTrackIn(it.folder, asc) }
    }
}
