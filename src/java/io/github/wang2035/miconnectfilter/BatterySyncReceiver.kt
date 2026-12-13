package io.github.wang2035.miconnectfilter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 蓝牙进程里的 hook 读到框架电量（BluetoothDevice.getBatteryLevel）后回传到这里：
 * 落盘到 BatteryStore 并同步给全部进程，断联后各显示端用存的值顶框架读数。
 */
class BatterySyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            if (intent?.action != ConfigBus.BATTERY_ACTION) return
            if (intent.getStringExtra("token") != ConfigBus.TOKEN) return
            // 发送方 UID 校验：只认目标进程/system/root，防任意应用伪造电量回传
            if (!SenderGuard.broadcastSenderOk(context, this, HookApps.PACKAGES)) return
            // 诊断关时只更新心跳不存内容（v2.31）：关=停新记录，
            // 存量查看/导出不受影响；清除后不立刻再生
            val debugOn = ConfSync.safeBool(ConfSync.prefs(context), "debug", false)
            // 融合中心诊断回传（milink 进程发）：落 prefs 供诊断导出看根因
            intent.getStringExtra("host_diag")?.let { diag ->
                val e = ConfSync.prefs(context).edit()
                    .putLong("host_diag_at", System.currentTimeMillis())
                if (debugOn) e.putString("host_diag", diag.take(2000))
                e.apply()
                return
            }
            intent.getStringExtra("fusion_diag")?.let { diag ->
                val e = ConfSync.prefs(context).edit()
                    .putLong("fusion_diag_at", System.currentTimeMillis())
                if (debugOn) e.putString("fusion_diag", diag.take(2000))
                e.apply()
                return
            }
            // 小米耳机 app 诊断/心跳回传（com.mi.earphone 进程发）：落 prefs
            // 供诊断导出，并凭 earphone_diag_at 新鲜度判定它是否已勾选作用域
            intent.getStringExtra("earphone_diag")?.let { diag ->
                val e = ConfSync.prefs(context).edit()
                    .putLong("earphone_diag_at", System.currentTimeMillis())
                if (debugOn) e.putString("earphone_diag", diag.take(2000))
                e.apply()
                return
            }
            // 设置诊断/心跳回传（com.android.settings 进程发）：同上，
            // 凭 settings_diag_at 新鲜度判定注入是否命中
            intent.getStringExtra("settings_diag")?.let { diag ->
                val edit = ConfSync.prefs(context).edit()
                    .putLong("settings_diag_at", System.currentTimeMillis())
                if (debugOn) edit.putString("settings_diag", diag.take(2000))
                // detail 判定行单独落盘：不被 installed 心跳覆盖
                intent.getStringExtra("settings_detail_diag")?.let { detail ->
                    if (debugOn) edit.putString("settings_detail_diag", detail.take(2000))
                    edit.putLong("settings_detail_diag_at", System.currentTimeMillis())
                }
                edit.apply()
                return
            }
            val mac = MacUtil.normalize(intent.getStringExtra("mac")) ?: return
            val triple = intent.getStringExtra("triple")
            val conn3 = intent.getStringExtra("conn3")
            val disc = intent.getBooleanExtra("disc", false)
            // commit 落盘移后台（审计修正）：onReceive 主线程两次 commit
            // 回传密集时卡主线程
            val pending = goAsync()
            val appCtx = context.applicationContext
            // 单线程串行（v2.36）：旧版每广播新线程，旧三值可后提交覆盖新值
            try {
                serialExecutor.execute {
                try {
                    var changed = false
                    if (triple != null && BatteryStore.update3(appCtx, mac, triple)) {
                        changed = true
                    }
                    // 蓝牙进程权威连接态（v2.14）：落盘后随配置广播下发
                    if (conn3 != null && ConnStore.update(appCtx, mac, conn3)) {
                        changed = true
                    }
                    if (changed || disc) {
                        ConfSync.syncAsync(appCtx, force = disc)
                    }
                } catch (_: Throwable) {
                } finally {
                    try { pending.finish() } catch (_: Throwable) {}
                }
                }
            } catch (_: Throwable) {
                try { pending.finish() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    companion object {
        private val serialExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "mcf-batt-sync").apply { isDaemon = true }
        }
    }
}
