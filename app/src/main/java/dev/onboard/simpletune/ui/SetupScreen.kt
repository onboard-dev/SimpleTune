package dev.onboard.simpletune.ui

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import dev.onboard.simpletune.data.DiagLog
import dev.onboard.simpletune.data.RideLog

private enum class Level(val mark: String) { OK("✅"), TODO("⚠️"), UNKNOWN("❓") }

private class Check(
    val title: String,
    val level: Level,
    val detail: String,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null,
)

private tailrec fun Context.findOwner(): LifecycleOwner? = when (this) {
    is LifecycleOwner -> this
    is ContextWrapper -> baseContext.findOwner()
    else -> null
}

/** 設定画面を開く。端末/OSによって無いことがあるので、順に試して最後はアプリ情報へ。 */
private fun Context.openFirst(vararg intents: Intent) {
    for (i in intents) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
            // 次の候補へ
        }
    }
}

private fun Context.appDetails() = Intent(
    AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")
)

private fun isXiaomi(): Boolean =
    Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")

/** Xiaomi(MIUI/HyperOS)の「自動起動」(AppOps 10008)。取れなければ null。 */
private fun autostartAllowed(ctx: Context): Boolean? = try {
    val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    val m = AppOpsManager::class.java.getMethod(
        "checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java
    )
    val raw = m.invoke(ops, 10008, Process.myUid(), ctx.packageName) as Int
    when (raw) {
        AppOpsManager.MODE_ALLOWED -> true
        AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> false
        else -> null
    }
} catch (_: Throwable) {
    null
}

private fun buildChecks(ctx: Context): List<Check> {
    val pkg = ctx.packageName
    val pm = ctx.getSystemService(PowerManager::class.java)
    val list = ArrayList<Check>()

    // 1. 電池の最適化の除外 (省電力の制限なし)
    val ignoring = pm.isIgnoringBatteryOptimizations(pkg)
    list += Check(
        "電池の最適化を除外 (省電力の制限なし)",
        if (ignoring) Level.OK else Level.TODO,
        if (ignoring) "制限なし" else "バックグラウンドで止められる可能性があります。「設定する」で許可してください",
        if (ignoring) null else "設定する",
        if (ignoring) null else {
            {
                ctx.openFirst(
                    Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                    Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    ctx.appDetails(),
                )
            }
        },
    )

    // 2. 低電力モード
    val saver = pm.isPowerSaveMode
    list += Check(
        "低電力モードが OFF",
        if (saver) Level.TODO else Level.OK,
        if (saver) "低電力モードが ON です。バックグラウンド動作が制限されます" else "OFF",
        if (saver) "設定を開く" else null,
        if (saver) {
            { ctx.openFirst(Intent(AndroidSettings.ACTION_BATTERY_SAVER_SETTINGS), ctx.appDetails()) }
        } else null,
    )

    // 3. 未使用アプリの一時停止 (権限の自動削除)
    val revokeOff = if (Build.VERSION.SDK_INT >= 30) ctx.packageManager.isAutoRevokeWhitelisted else true
    list += Check(
        "「未使用の場合はアプリのアクティビティを一時停止する」が OFF",
        if (revokeOff) Level.OK else Level.TODO,
        if (revokeOff) "OFF(音楽・通知の許可が自動で外れません)" else "ON です。長く開かないと許可が外れます。画面でスイッチを OFF にしてください",
        if (revokeOff) null else "設定を開く",
        if (revokeOff) null else {
            {
                ctx.openFirst(
                    Intent(Intent.ACTION_AUTO_REVOKE_PERMISSIONS, Uri.parse("package:$pkg")),
                    ctx.appDetails(),
                )
            }
        },
    )

    // 4. 自動起動 (Xiaomi のみ)
    if (isXiaomi()) {
        val auto = autostartAllowed(ctx)
        list += Check(
            "自動起動を許可 (Xiaomi / HyperOS)",
            when (auto) { true -> Level.OK; false -> Level.TODO; null -> Level.UNKNOWN },
            when (auto) {
                true -> "許可"
                false -> "許可されていません。車の Android Auto から起動できないことがあります"
                null -> "状態を取得できません。「設定を開く」で確認してください(項目が無い場合は下の注記を参照)"
            },
            if (auto == true) null else "設定を開く",
            if (auto == true) null else {
                {
                    ctx.openFirst(
                        Intent().setClassName(
                            "com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"
                        ),
                        Intent("miui.intent.action.APP_PERM_EDITOR")
                            .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                            .putExtra("extra_pkgname", pkg),
                        ctx.appDetails(),
                    )
                }
            },
        )
    }

    // 5. 権限
    val audioPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE
    val audio = ContextCompat.checkSelfPermission(ctx, audioPerm) == PackageManager.PERMISSION_GRANTED
    list += Check(
        "音楽ファイルへのアクセス許可",
        if (audio) Level.OK else Level.TODO,
        if (audio) "許可" else "許可されていません",
        if (audio) null else "設定を開く",
        if (audio) null else { { ctx.openFirst(ctx.appDetails()) } },
    )
    if (Build.VERSION.SDK_INT >= 33) {
        val notif = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        list += Check(
            "通知の許可 (再生バー用)",
            if (notif) Level.OK else Level.TODO,
            if (notif) "許可" else "許可されていません",
            if (notif) null else "設定を開く",
            if (notif) null else { { ctx.openFirst(ctx.appDetails()) } },
        )
    }
    return list
}

/** 診断ログ用: 各チェックの結果を 1 行にまとめる(プロセス起動時に記録する)。 */
fun envSummary(ctx: Context): String = buildChecks(ctx).joinToString(" | ") {
    "${it.title.substringBefore(' ').take(8)}=${it.level.name}"
}

/** 初期設定チェックと診断ログ。 */
@Composable
fun SetupDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var logText by remember { mutableStateOf(DiagLog.read(40)) }
    var saveStatus by remember { mutableStateOf("") }
    var savedList by remember { mutableStateOf(RideLog.listSaved(ctx)) }

    // 設定画面から戻ってきたら再判定する
    DisposableEffect(ctx) {
        val owner = ctx.findOwner()
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) { tick++; logText = DiagLog.read(40) }
        }
        owner?.lifecycle?.addObserver(obs)
        onDispose { owner?.lifecycle?.removeObserver(obs) }
    }
    val checks = remember(tick) { buildChecks(ctx) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(16.dp), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Text("初期設定チェック", style = MaterialTheme.typography.titleMedium)
                Text(
                    "機種変更のときは、⚠️ の項目を上から順に「設定する」で直してください。",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
                )
                LazyColumn(Modifier.weight(1f, fill = false).padding(top = 8.dp)) {
                    items(checks, key = { it.title }) { c ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(c.level.mark, Modifier.padding(end = 8.dp))
                                Text(c.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            }
                            Text(c.detail, style = MaterialTheme.typography.bodySmall)
                            if (c.action != null) {
                                OutlinedButton(onClick = c.action, modifier = Modifier.padding(top = 4.dp)) { Text(c.actionLabel ?: "設定する") }
                            }
                        }
                        HorizontalDivider()
                    }
                    item {
                        Text(
                            "※ Android Auto 側の設定(アプリでは確認・変更できません)\n" +
                                "・Android Auto の開発者設定で「提供元不明のアプリ」を ON\n" +
                                "・Xiaomi の「自動起動」は、セキュリティ → アプリ → 権限 → 自動起動 の画面で切り替える" +
                                "(ADB で設定しても、すぐ元に戻ることがあります)",
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 8.dp),
                        )
                        HorizontalDivider()
                        Text("診断ログ", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                        Text(
                            "Android Auto で不具合が出たときの記録です(サービスの起動・AA の接続・Bluetooth の自動再開)。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                            OutlinedButton(onClick = {
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_SUBJECT, "SimpleTune 診断ログ")
                                    .putExtra(Intent.EXTRA_TEXT, DiagLog.read(400))
                                ctx.startActivity(Intent.createChooser(send, "診断ログを共有").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }) { Text("共有") }
                            OutlinedButton(onClick = { DiagLog.clear(); logText = "" }) { Text("クリア") }
                            OutlinedButton(onClick = { logText = DiagLog.read(40) }) { Text("更新") }
                        }
                        OutlinedButton(
                            onClick = {
                                saveStatus = "保存中…(端末ログの許可画面が出たら許可)"
                                RideLog.saveLogcat(ctx, "manual") { msg -> saveStatus = msg; savedList = RideLog.listSaved(ctx) }
                            },
                            modifier = Modifier.padding(top = 8.dp),
                        ) { Text("ここまでのログを保存(AAの内部ログ含む)") }
                        Text("※ 端末ログの許可画面が出たら「許可」を押してください。許可されても他アプリ(AA)のログが入らないことがあります。確実なログは、帰宅後に PC から adb で取ります。", style = MaterialTheme.typography.bodySmall)
                        if (saveStatus.isNotEmpty()) Text(saveStatus, style = MaterialTheme.typography.bodySmall)
                        if (savedList.isNotEmpty()) Text("保存済み:\n$savedList", fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
                        Text(
                            logText.ifEmpty { "(記録なし)" },
                            fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("閉じる") }
                }
            }
        }
    }
}
