package io.github.wang2035.miconnectfilter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap

/** 目标进程启动时会发来 CONFIG_REQUEST，这里把当前配置广播回去（解决进程晚启动错过配置）。 */
class ConfigRequestReceiver : BroadcastReceiver() {

    companion object {
        /** 同一请求方 5 秒内只回一次：拉取回复走 force 广播（不被去重吞），
         *  没有节流的话任意应用刷 CONFIG_REQUEST 就能刷出广播风暴。 */
        private val lastReplyAt = ConcurrentHashMap<String, Long>()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        try {
            if (intent?.action != ConfigBus.REQUEST_ACTION) return
            if (intent.getStringExtra("token") != ConfigBus.TOKEN) return
            val from = intent.getStringExtra("from")
            // 发送方 UID 校验：目标进程直接认；用户自行加进作用域的应用（如设置）
            // 认「自报包名与真实 UID 一致」，冒充别的包过不了
            val isTarget = SenderGuard.broadcastSenderOk(context, this, HookApps.PACKAGES)
            if (!isTarget && !SenderGuard.broadcastSenderMatchesPackage(context, this, from)) return
            val key = from ?: "?"
            val now = System.currentTimeMillis()
            val last = lastReplyAt[key] ?: 0L
            if (now - last < 5_000L) return
            lastReplyAt[key] = now
            Thread {
                try {
                    // force：拉取回复不许被 10 秒去重吞掉——新起的进程正等这份配置，
                    // 内容没变也要发（旧版去重把拉取兜底堵死，milink 进程拿不到配置）
                    // 耳机 app 主动来拉 = 已勾选且在运行，回复名单带上它；
                    // 平时同步广播按心跳新鲜度跳过未启用的耳机 app
                    ConfSync.sendConfigBroadcast(
                        context, force = true,
                        includeEarphone = from == Targets.EARPHONE,
                        includeSettings = from == Targets.SETTINGS,
                    )
                    // 用户自行加进作用域的应用不在固定目标名单里，定向补发一份；
                    // 白名单不给非作用域应用（它只需要电量三值做显示补值）
                    if (!from.isNullOrBlank() && from !in HookApps.PACKAGES) {
                        ConfSync.sendConfigBroadcastTo(context, from, redactWhitelist = true)
                    }
                } catch (_: Throwable) {}
            }.start()
        } catch (_: Throwable) {}
    }
}
