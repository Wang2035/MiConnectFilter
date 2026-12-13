package io.github.wang2035.miconnectfilter

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 崩溃留痕：v2.2 装机闪退却拿不到 logcat，根因只能靠猜。装一个
 * UncaughtExceptionHandler 把堆栈写进应用私有目录，下次打开界面弹窗
 * 展示、诊断导出也带上——再崩也有证据，不盲修。写完仍交给系统原
 * handler 处理（进程照常退出，不掩盖崩溃）。
 */
object CrashLog {
    private const val FILE = "last_crash.txt"
    @Volatile private var installed = false

    @Synchronized
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val ver = try {
                    appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
                } catch (_: Throwable) { "?" }
                File(appCtx.filesDir, FILE).writeText(
                    "version=$ver time=${System.currentTimeMillis()} thread=${thread.name}\n$sw"
                        .take(6000)
                )
            } catch (_: Throwable) {}
            if (prev != null) prev.uncaughtException(thread, e)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    fun read(ctx: Context): String? = try {
        val f = File(ctx.filesDir, FILE)
        if (f.exists()) f.bufferedReader().use { r ->
            val buf = CharArray(6000); val n = r.read(buf)
            if (n <= 0) null else String(buf, 0, n)
        } else null
    } catch (_: Throwable) { null }

    private const val ERROR_FILE = "last_error.txt"
    @Volatile private var lastNonFatalAt = 0L

    /**
     * 非致命异常留痕：异步回调里捕获到的异常写进私有目录，诊断导出
     * 带上——不闪退也不装没事，下次导出能看到卡在哪（v2.13 导出
     * 闪退后加）。不走 last_crash 弹窗，免得没崩也弹「上次崩溃」。
     */
    fun recordNonFatal(ctx: Context, where: String, t: Throwable) {
        // 诊断关时不记非致命留痕（v2.31 关=停新记录）；致命崩溃照记
        try {
            if (!ConfSync.safeBool(ConfSync.prefs(ctx), "debug", false)) return
        } catch (_: Throwable) {
            return // 读不到开关默认不写，守住关诊断不记录
        }
        // 限频：热路径连环异常不许主线程反复写文件
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastNonFatalAt < 5_000L) return
        lastNonFatalAt = nowMs
        try {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            File(ctx.applicationContext.filesDir, ERROR_FILE).writeText(
                "where=$where time=${System.currentTimeMillis()} " +
                    "thread=${Thread.currentThread().name}\n$sw".take(6000),
            )
        } catch (_: Throwable) {}
        try {
            android.util.Log.w("MiConnectFilter", "nonfatal at $where", t)
        } catch (_: Throwable) {}
    }

    fun readNonFatal(ctx: Context): String? = try {
        val f = File(ctx.filesDir, ERROR_FILE)
        if (f.exists()) f.bufferedReader().use { r ->
            val buf = CharArray(6000); val n = r.read(buf)
            if (n <= 0) null else String(buf, 0, n)
        } else null
    } catch (_: Throwable) { null }

    fun clear(ctx: Context) {
        try { File(ctx.filesDir, FILE).delete() } catch (_: Throwable) {}
        try { File(ctx.filesDir, ERROR_FILE).delete() } catch (_: Throwable) {}
    }
}
