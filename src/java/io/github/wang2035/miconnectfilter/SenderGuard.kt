package io.github.wang2035.miconnectfilter

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Build
import android.os.Process
import java.util.concurrent.ConcurrentHashMap

/**
 * 广播/Provider 发送方 UID 校验（防伪造硬化，2026-12-12 全面检查第 4/7 条）。
 * token 写死在开源代码里，任意应用都能伪造 CONFIG_SYNC / BATTERY_SYNC /
 * CONFIG_REQUEST 广播，或直接读背景图 Provider。这里在 token 之外再认发送方：
 * 只认白名单包的 UID + system(1000) + root(0，设置页用 su 跑 am broadcast 的
 * 冗余通道就是 root 发的，掐掉它等于自断一臂；能拿到 root 的也不需要伪造）。
 * 原则：宁可弱一点不能砖——SDK<34 拿不到发送方、UID 未知时放行；
 * 名单里某个包解析不到只影响那个包，不整体放行（旧版任一包解析不到就
 * 对所有发送方放行，等于校验形同虚设）；只有名单全部解析不到（包可见性
 * 整体坏了）才放行，避免把合法通道掐死。
 */
object SenderGuard {
    private val uidCache = ConcurrentHashMap<String, Pair<Int, Long>>()

    /** 包名 -> UID，缓存 10 分钟（审计修正：目标重装换 UID 后旧缓存
     *  会把合法发送方拒到进程重启、旧 UID 被复用则继承信任）；
     *  解析不到返回 null 且不缓存，下次重试。 */
    fun uidOf(ctx: Context, pkg: String): Int? {
        val now = System.currentTimeMillis()
        uidCache[pkg]?.let { (uid, at) ->
            if (now - at < 600_000L) return uid
        }
        val uid = try {
            ctx.packageManager.getPackageUid(pkg, 0)
        } catch (_: Throwable) {
            return null
        }
        uidCache[pkg] = uid to now
        return uid
    }

    /** uid 是否在允许名单：root/system 恒放行；解析不到的包只跳过它自己，
     *  其余包照常比对；全部解析不到才放行（可见性整体坏了，不砖）。 */
    fun uidAllowed(ctx: Context, uid: Int, allowedPkgs: Collection<String>, includeSelf: Boolean): Boolean {
        if (uid < 0 || uid == 0 || uid == Process.SYSTEM_UID) return true
        if (includeSelf && uid == Process.myUid()) return true
        var resolved = 0
        for (pkg in allowedPkgs) {
            val u = uidOf(ctx, pkg) ?: continue
            resolved++
            if (u == uid) return true
        }
        return resolved == 0
    }

    /** 广播发送方校验：API 34+ 才有 getSentFromUid，低版本保持只认 token。 */
    fun broadcastSenderOk(ctx: Context, receiver: BroadcastReceiver, allowedPkgs: Collection<String>): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val uid = try { receiver.sentFromUid } catch (_: Throwable) { return true }
        return uidAllowed(ctx, uid, allowedPkgs, includeSelf = false)
    }

    /**
     * 发送方自报包名与真实 UID 是否一致（用户自行加进作用域的应用拉配置用）：
     * 冒充别的包过不了这一关，自报自家包名则没有伪造收益。
     */
    fun broadcastSenderMatchesPackage(ctx: Context, receiver: BroadcastReceiver, claimedPkg: String?): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        if (claimedPkg.isNullOrBlank()) return false
        val uid = try { receiver.sentFromUid } catch (_: Throwable) { return true }
        if (uid < 0 || uid == 0 || uid == Process.SYSTEM_UID) return true
        val claimedUid = uidOf(ctx, claimedPkg) ?: return false
        return claimedUid == uid
    }
}
