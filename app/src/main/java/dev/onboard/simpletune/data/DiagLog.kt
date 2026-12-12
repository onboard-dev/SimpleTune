package dev.onboard.simpletune.data

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 診断ログ(アプリ内ファイル)。車の Android Auto で不具合が出たとき、あとから
 * 「サービスがいつ起動したか」「AA が接続してきたか」を調べるためのもの。
 * 容量を超えたら古い半分を捨てる。ID3 や曲名などの個人的な内容は書かない(パッケージ名・イベント名のみ)。
 */
object DiagLog {
    private const val TAG = "SimpleTune"
    private const val MAX_BYTES = 256 * 1024
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    /** サービスが生きている間だけ、現在の状態を文字列で返す関数を入れておく(不具合ボタン用)。 */
    @Volatile var probe: (() -> String)? = null

    fun init(context: Context) {
        file = File(context.applicationContext.filesDir, "diag.log")
        log("proc", "process start pid=${android.os.Process.myPid()}")
    }

    fun log(tag: String, msg: String) {
        Log.d(TAG, "$tag: $msg")
        val f = file ?: return
        synchronized(lock) {
            try {
                if (f.length() > MAX_BYTES) {
                    val text = f.readText()
                    f.writeText(text.substring(text.length / 2).substringAfter('\n'))
                }
                f.appendText("${fmt.format(Date())} $tag: $msg\n")
            } catch (_: Exception) {
                // ログ書き込みの失敗でアプリを止めない
            }
        }
    }

    /** 末尾 [maxLines] 行。 */
    fun read(maxLines: Int = 300): String = synchronized(lock) {
        try {
            file?.takeIf { it.exists() }?.readLines()?.takeLast(maxLines)?.joinToString("\n").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun clear() = synchronized(lock) { try { file?.writeText("") } catch (_: Exception) {} }
}
