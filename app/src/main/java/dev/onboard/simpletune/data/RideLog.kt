package dev.onboard.simpletune.data

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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

    /**
     * AA が「使えるメディアアプリ」を探すのと同じ問い合わせ(MediaBrowserService を持つサービス)を自分で行い、
     * 結果に自分が含まれるか、他のアプリ、自分のインストール情報を1行にする。
     */
    fun pmProbe(ctx: Context): String = try {
        val pm = ctx.packageManager
        val list = pm.queryIntentServices(android.content.Intent("android.media.browse.MediaBrowserService"), 0)
            .map { it.serviceInfo.packageName }.distinct()
        val self = ctx.packageName
        val pi = pm.getPackageInfo(self, 0)
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
        val installer = try {
            if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(self).installingPackageName else pm.getInstallerPackageName(self)
        } catch (e: Exception) { "?" }
        val enabled = pm.getComponentEnabledSetting(android.content.ComponentName(self, "dev.onboard.simpletune.playback.PlaybackService"))
        "pm: 自分=${if (self in list) "含む" else "★含まない"} 一覧=${list.joinToString(",") { it.substringAfterLast('.') }} " +
            "更新=${fmt.format(Date(pi.lastUpdateTime))} 初回=${fmt.format(Date(pi.firstInstallTime))} installer=$installer svcEnabled=$enabled"
    } catch (e: Exception) { "pm: 失敗 ${e.javaClass.simpleName}" }

    fun snapshot(ctx: Context, env: String): String {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val up = (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000
        val svc = DiagLog.probe?.invoke() ?: "service=not running"
        return "$svc ${pmProbe(ctx)} procUptime=${up}s availMem=${mi.availMem shr 20}MB lowMemory=${mi.lowMemory} | env: $env"
    }

    /** 「載」: 車に乗る前に押す。以後のログをここから詳しく残す起点にする。 */
    fun board(ctx: Context, env: String) {
        prefs(ctx).edit().putLong("rideStart", System.currentTimeMillis()).apply()
        DiagLog.log("RIDE", "載 乗車前 " + snapshot(ctx, env))
    }

    /** 「不」: 不具合を確認したら押す。状態を診断ログに記録する(端末ログの保存はしない)。 */
    fun bug(ctx: Context, env: String, onDone: (String) -> Unit) {
        // 運転中に許可ダイアログを出さないため、端末ログの保存はしない。診断ログに状態だけ残し、端末ログは帰宅後に adb で取る。
        DiagLog.log("RIDE", "不 不具合を確認 " + snapshot(ctx, env))
        Handler(Looper.getMainLooper()).post { onDone("不具合を記録しました(端末ログは帰宅後に adb で取得)") }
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
        var lines = 0L
        var kept = 0L
        var info = ""
        out.bufferedWriter().use { w ->
            w.write("# reason=$reason saved=${logcatTime.format(Date(now))} since=${logcatTime.format(Date(since))} READ_LOGS=$hasPerm\n")
            w.write("# " + probeText + "\n")
            // 1回目: 時刻指定。0行だった場合は、件数指定(直近30万行)でやり直す。
            // 許可ダイアログ(LogAccessDialog)の返事を待つ間、logcat は 0 行で終わる。許可が出るまで最大 90 秒、5 秒ごとに繰り返す。
            val attempts = listOf(listOf("-T", logcatTime.format(Date(since)))) +
                List(18) { listOf("-t", "300000") }
            for ((n, extra) in attempts.withIndex()) {
                val p = ProcessBuilder(listOf("logcat", "-d", "-b", "all", "-v", "threadtime") + extra)
                    .redirectErrorStream(true).start()
                val watchdog = ioScope.launch { delay(150_000); p.destroy() }
                var l0 = 0L
                var k0 = 0L
                var size = 0L
                p.inputStream.bufferedReader().useLines { seq ->
                    for (l in seq) {
                        l0++
                        if (keep.containsMatchIn(l)) {
                            k0++
                            size += l.length + 1
                            if (size > MAX_BYTES) break
                            w.write(l); w.write("\n")
                        }
                    }
                }
                val exit = try { p.waitFor() } catch (e: Exception) { -1 }
                watchdog.cancel()
                p.destroy()
                lines += l0; kept += k0
                if (n < 2 || l0 > 0) info += " 試行${n + 1}(${extra.joinToString(" ")}): ${l0}行 exit=$exit;"
                if (l0 > 0) break
                delay(5_000)
            }
            w.write("# $info\n")
        }
        trim(dir)
        val kb = out.length() / 1024
        val note = if (hasPerm) "" else "(READ_LOGS 未許可: 自アプリのログのみ)"
        return "保存 ${out.name} 抽出${kept}行/全${lines}行 ${kb}KB $note$info"
    }

    private fun trim(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        files.drop(KEEP_FILES).forEach { it.delete() }
    }

    fun listSaved(ctx: Context): String =
        File(ctx.filesDir, "saved").listFiles()?.sortedByDescending { it.lastModified() }
            ?.joinToString("\n") { "${it.name} ${it.length() / 1024}KB" }.orEmpty()
}
