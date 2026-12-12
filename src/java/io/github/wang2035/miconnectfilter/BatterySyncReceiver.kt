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
            // 融合中心诊断回传（milink 进程发）：落 prefs 供诊断导出看根因
            intent.getStringExtra("fusion_diag")?.let { diag ->
                ConfSync.prefs(context).edit()
                    .putString("fusion_diag", diag)
                    .putLong("fusion_diag_at", System.currentTimeMillis())
                    .apply()
                return
            }
            // 小米耳机 app 诊断/心跳回传（com.mi.earphone 进程发）：落 prefs
            // 供诊断导出，并凭 earphone_diag_at 新鲜度判定它是否已勾选作用域
            intent.getStringExtra("earphone_diag")?.let { diag ->
                ConfSync.prefs(context).edit()
                    .putString("earphone_diag", diag)
                    .putLong("earphone_diag_at", System.currentTimeMillis())
                    .apply()
                return
            }
            // 设置诊断/心跳回传（com.android.settings 进程发）：同上，
            // 凭 settings_diag_at 新鲜度判定注入是否命中
            intent.getStringExtra("settings_diag")?.let { diag ->
                val edit = ConfSync.prefs(context).edit()
                    .putString("settings_diag", diag)
                    .putLong("settings_diag_at", System.currentTimeMillis())
                // detail 判定行单独落盘：不被 installed 心跳覆盖
                intent.getStringExtra("settings_detail_diag")?.let { detail ->
                    edit.putString("settings_detail_diag", detail)
                        .putLong("settings_detail_diag_at", System.currentTimeMillis())
                }
                edit.apply()
                return
            }
            val mac = MacUtil.normalize(intent.getStringExtra("mac")) ?: return
            var changed = false
            val triple = intent.getStringExtra("triple")
            if (triple != null && BatteryStore.update3(context, mac, triple)) changed = true
            // 蓝牙进程权威连接态（v2.14）：落盘后随配置广播下发各显示进程
            val conn3 = intent.getStringExtra("conn3")
            if (conn3 != null && ConnStore.update(context, mac, conn3)) changed = true
            val disc = intent.getBooleanExtra("disc", false)
            if (changed || disc) {
                Thread { try { ConfSync.sync(context, force = disc) } catch (_: Throwable) {} }.start()
            }
        } catch (_: Throwable) {}
    }
}
