package dev.onboard.simpletune.data

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 車に乗る前の「載」と、不具合を見つけたときの「不」ボタン用の記録。
 * 「不」を押すと、端末ログ(logcat)から Android Auto の内部ログ(GH.* / CAR.*)と、プロセスの起動・終了、
 * メモリ不足による終了(lmkd)などを抜き出して、アプリ内ファイルに保存する。
 * 端末ログを読むには、PC から一度だけ次を実行しておく必要がある:
 *   adb shell pm grant dev.onboard.simpletune android.permission.READ_LOGS
 */
object RideLog {
    private const val KEEP_FILES = 12
    private const val MAX_BYTES = 40L * 1024 * 1024
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logcatTime = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val nameTime = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val keep = Regex(
        "GH\\.|CAR\\.|gearhead|simpletune|musicolet|krosbits|am_proc_start|am_proc_died|am_kill|killinfo|lmkd|" +
            "AdbDebuggingManager|MediaBrowser|MediaSession|MediaServiceConn|android\\.media\\.browse|" +
            "Unable to start service|onConnectionFailed|device_idle|WirelessShared|WifiBluetooth|am_foreground_service",
        RegexOption.IGNORE_CASE,
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("simpletune", Context.MODE_PRIVATE)

    fun snapshot(ctx: Context, env: String): String {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val up = (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000
        val svc = DiagLog.probe?.invoke() ?: "service=not running"
        return "$svc procUptime=${up}s availMem=${mi.availMem shr 20}MB lowMemory=${mi.lowMemory} | env: $env"
    }

    /** 「載」: 車に乗る前に押す。以後のログをここから詳しく残す起点にする。 */
    fun board(ctx: Context, env: String) {
        prefs(ctx).edit().putLong("rideStart", System.currentTimeMillis()).apply()
        DiagLog.log("RIDE", "載 乗車前 " + snapshot(ctx, env))
    }

    /** 「不」: 不具合を確認したら押す。状態を記録して、端末ログを保存する。 */
    fun bug(ctx: Context, env: String, onDone: (String) -> Unit) {
        DiagLog.log("RIDE", "不 不具合を確認 " + snapshot(ctx, env))
        saveLogcat(ctx, "bug", onDone)
    }

    fun saveLogcat(ctx: Context, reason: String, onDone: (String) -> Unit) {
        val app = ctx.applicationContext
        // プレイヤーはメインスレッドからしか読めないので、先にここ(呼び出し側=メイン)で状態を取っておく
        val probeText = try { DiagLog.probe?.invoke() } catch (e: Exception) { "probe失敗: ${e.javaClass.simpleName}" } ?: "service=not running"
        ioScope.launch {
            val msg = try { doSave(app, reason, probeText) } catch (e: Exception) { "保存に失敗: ${e.javaClass.simpleName} ${e.message}" }
            DiagLog.log("RIDE", msg)
            Handler(Looper.getMainLooper()).post { onDone(msg) }
        }
    }

    private suspend fun doSave(ctx: Context, reason: String, probeText: String): String {
        val now = System.currentTimeMillis()
        val rideStart = prefs(ctx).getLong("rideStart", 0L)
        val since = if (rideStart > 0 && now - rideStart < 8 * 3600_000L) rideStart - 60_000L else now - 3 * 3600_000L
        val hasPerm = ctx.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED
        val dir = File(ctx.filesDir, "saved").apply { mkdirs() }
        val out = File(dir, "ride-${nameTime.format(Date(now))}-$reason.txt")
        val p = ProcessBuilder("logcat", "-d", "-b", "all", "-v", "threadtime", "-T", logcatTime.format(Date(since)))
            .redirectErrorStream(true).start()
        val watchdog = ioScope.launch { delay(120_000); p.destroy() }
        var lines = 0L
        var kept = 0L
        out.bufferedWriter().use { w ->
            w.write("# reason=$reason saved=${logcatTime.format(Date(now))} since=${logcatTime.format(Date(since))} READ_LOGS=$hasPerm\n")
            w.write("# " + probeText + "\n")
            var size = 0L
            p.inputStream.bufferedReader().useLines { seq ->
                for (l in seq) {
                    lines++
                    if (keep.containsMatchIn(l)) {
                        kept++
                        size += l.length + 1
                        if (size > MAX_BYTES) break
                        w.write(l); w.write("\n")
                    }
                }
            }
        }
        watchdog.cancel()
        p.destroy()
        trim(dir)
        val kb = out.length() / 1024
        val note = if (hasPerm) "" else "(READ_LOGS 未許可: 自アプリのログのみ)"
        return "保存 ${out.name} 抽出${kept}行/全${lines}行 ${kb}KB $note"
    }

    private fun trim(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(KEEP_FILES).forEach { it.delete() }
    }

    fun listSaved(ctx: Context): String =
        File(ctx.filesDir, "saved").listFiles()?.sortedByDescending { it.lastModified() }
            ?.joinToString("\n") { "${it.name} ${it.length() / 1024}KB" }.orEmpty()
}
