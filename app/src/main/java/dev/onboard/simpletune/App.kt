package dev.onboard.simpletune

import android.app.Application
import dev.onboard.simpletune.data.DiagLog
import dev.onboard.simpletune.data.Settings

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
        DiagLog.init(this)
        // プロセス起動時の端末設定の状態を記録(車で不具合が出たとき、その時点の設定を後から確認できる)
        DiagLog.log("env", try { dev.onboard.simpletune.ui.envSummary(this) } catch (e: Throwable) { "failed: $e" })
    }
}
