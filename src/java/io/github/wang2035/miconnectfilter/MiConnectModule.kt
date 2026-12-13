package io.github.wang2035.miconnectfilter

import android.app.Activity
import android.app.Notification
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Outline
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 妙享快连（LSPosed / libxposed API 101-102，Zygote 注入）。
 *
 * 作用域 5 个包（scope.list 限定）：com.xiaomi.bluetooth（实证弹窗宿主 +
 * 电量捕获/通知卡补值，过滤六层全留）、com.milink.service（融合中心电量
 * 显示侧 + 兜底过滤层）、com.xiaomi.mi_connect_service（兜底过滤层）、
 * com.android.bluetooth（蓝牙栈，只留 startActivity 兜底）、com.mi.earphone
 * （小米耳机 app，只做断联电量显示，过滤层不进；用户取消勾选则不注入，
 * 模块侧也不对它发广播/重启，见 ConfSync.earphoneEnabled）。v2.0 起按进程
 * 瘦身：窗口/广播/类发现等热路径或有害层只在宿主进程装。
 *
 * 过滤层（宿主进程六层）：startActivity、notify、Activity.onCreate、
 * WindowManager addView、广播分发、运行时类发现（ScanCallback/fastconnect）。
 * 判定严格白名单写死：不在名单的小米耳机弹窗都拦，包括已配对的；
 * 非弹窗的已配对流程（开盖动画/降噪卡/流转）放行。
 *
 * 配置三路：/data/local/tmp/miconnectfilter.conf 文件、CONFIG_SYNC 广播
 * （带序号防旧覆盖新）、进程启动主动拉取 + 私有目录缓存。
 *
 * 不确定就放行：任何异常、提取不到设备信息、判定为 PASS 的，一律 proceed 原流程。
 */
class MiConnectModule : XposedModule() {

    companion object {
        private const val TAG = "MiConnectFilter"
        private val TARGETS = Targets.PACKAGES
        private val CONF_FILE = File("/data/local/tmp/miconnectfilter.conf")
        private val LOG_FILE = File("/data/local/tmp/miconnectfilter.log")
    }

    /** 本进程启动时刻：seen 会话边界（v2.33），缓存 conn3 早于它的是
     *  上一进程的会话，不许继承 seen。 */
    private val processStartMs = System.currentTimeMillis()

    @Volatile private var config: FilterConfig = FilterConfig()

    /** 广播通道收到的配置（进程内内存，不依赖文件/SELinux）；收到过就优先于文件。 */
    @Volatile private var busConfig: FilterConfig? = null
    @Volatile private var busRegistered = false
    private val busLock = Any()

    /** 目标进程的 Application 上下文与身份，供私有缓存与日志标注。 */
    @Volatile private var appContext: Context? = null
    @Volatile private var targetPackage: String = ""
    @Volatile private var configSource: String = "default"
    /** 已接受的最大配置序号：迟到的旧广播（seq 更小）直接丢弃。 */
    @Volatile private var lastConfigSeq = 0L
    @Volatile private var pullSent = false
    @Volatile private var lastPullMs = 0L
    @Volatile private var pullCount = 0

    /** 事件采集去重：同 site+设备+判定 5 秒内只记一条，防扫描回调刷屏。 */
    private val lastEvent = ConcurrentHashMap<String, Long>()
    @Volatile private var lastRead = 0L
    @Volatile private var lastConfStamp = ""
    @Volatile private var hooked = false

    /** 最近 2 分钟内在本进程出现过的设备（来自广播/Intent/通知），供悬浮窗层按名字找回 MAC。 */
    private data class Recent(val mac: String?, val name: String?, val bonded: Boolean?, val at: Long)
    private val recent = ConcurrentHashMap<String, Recent>()

    /** 已被隐藏的悬浮窗（弱引用集合），updateViewLayout 时保持隐藏，防止应用改回尺寸又显示出来。 */
    private val blockedViews: MutableSet<View> =
        Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    // ------------------------------------------------------------ 弹窗背景图
    // 设置页可给「全部设备」或某台设备单独存一张图，经 BgProvider 暴露为
    // content://.../bg/<key>；hook 按弹窗设备 MAC 从 config.bgMap 挑 key、
    // 按版本号拉取字节并缓存。贴图方式是把弹窗卡片的 background 换成按原
    // 圆角裁剪的图片（OPPO 个性化弹窗同款，图填满卡片内部、内容照常在上层）。
    // 弹窗有两种载体：Activity（onCreate 层）和独立窗口/Dialog（WindowManager
    // addView 层）——v1.23 只够到 Activity 的空壳，图全垫在了窗外；两层都接。
    // 拉不到/解码失败一律静默放弃，绝不影响弹窗本身。

    private val bgLock = Any()
    private val bgCache = LinkedHashMap<String, ByteArray>()
    private val bgCacheVer = HashMap<String, Long>()
    private val bgMissing = HashSet<String>()
    private val bgMissingAt = HashMap<String, Long>()

    /** 多 key 聚合预算硬顶（v2.25，调用方须持 bgLock）：预热会把全部
     *  key 的帧包/字节/GIF 帧都拉进内存，旧版每 key 各自一份预算、
     *  聚合无顶，key 多时蓝牙进程 OOM。字节总量 ≤160MB、GIF 帧像素
     *  ≤24M、poster ≤4 张，超了从最旧 key 淘汰（保留刚存的 keepKey）。 */
    private fun trimBgCachesLocked(keepKey: String) {
        try {
            val byteSizes = LinkedHashMap<String, Long>()
            for ((k, v) in bgCache) byteSizes[k] = v.size.toLong()
            for (k in BgBudget.evictKeys(byteSizes, 128L * 1024 * 1024, keepKey)) {
                bgCache.remove(k)
            }
            val gifPx = LinkedHashMap<String, Long>()
            for ((k, frames) in bgGifFrames) {
                gifPx[k] = frames.sumOf { it.width.toLong() * it.height }
            }
            val keepGif = gifPx.keys.lastOrNull { it.startsWith("$keepKey:") } ?: ""
            for (k in BgBudget.evictKeys(gifPx, 24_000_000L, keepGif)) {
                bgGifFrames.remove(k)
                bgGifDelays.remove(k)
            }
            // poster 按像素封顶（4 张 2048 方图可达 67MB）+ 只保 exact 版本
            val posterPx = LinkedHashMap<String, Long>()
            for ((k, v) in bgVideoPoster) posterPx[k] = v.width.toLong() * v.height
            val keepPoster = posterPx.keys.lastOrNull { it.startsWith("$keepKey:") } ?: ""
            for (k in BgBudget.evictKeys(posterPx, 8_000_000L, keepPoster)) {
                bgVideoPoster.remove(k)
            }
            while (bgVideoPoster.size > 4) {
                val eldest = bgVideoPoster.keys.firstOrNull { it != keepPoster } ?: break
                bgVideoPoster.remove(eldest)
            }
            val staticPx = LinkedHashMap<String, Long>()
            for ((k, v) in bgStaticBitmaps) staticPx[k] = v.width.toLong() * v.height
            val keepStatic = staticPx.keys.lastOrNull { it.startsWith("$keepKey:") } ?: ""
            for (k in BgBudget.evictKeys(staticPx, 12_000_000L, keepStatic)) {
                bgStaticBitmaps.remove(k)
            }
        } catch (_: Throwable) {}
    }

    private fun markBgMissing(key: String) {
        bgMissing.add(key)
        bgMissingAt[key] = SystemClock.elapsedRealtime()
    }

    private fun clearBgMissing(key: String) {
        bgMissing.remove(key)
        bgMissingAt.remove(key)
    }
    private val bgInFlight = HashMap<String, Long>()
    /** GIF 帧缓存："key:ver" -> 帧位图/帧时长（拉取线程里解好，贴图时直接用）。 */
    private val bgGifFrames = LinkedHashMap<String, List<android.graphics.Bitmap>>()
    private val bgVideoPoster = LinkedHashMap<String, android.graphics.Bitmap>()
    private val bgGifDelays = HashMap<String, IntArray>()
    /** 视频帧包缓存："key:ver" -> 懒解码帧源（只存 JPEG 字节，画到哪帧解哪帧，省 CPU/内存）。 */
    private val bgLazyFrames = HashMap<String, LazyFrames>()
    private val bgBundleVer = HashMap<String, Long>()
    @Volatile private var pendingBgRoot: WeakReference<View>? = null
    @Volatile private var pendingBgMac: String? = null
    @Volatile private var pendingBgExtraMacs: List<String> = emptyList()
    @Volatile private var pendingBgCtx: Context? = null
    @Volatile private var lastBgRoot: WeakReference<View>? = null
    @Volatile private var lastBgMac: String? = null
    /** 最近一次弹窗的地址表：窗口层兜底/异步回调只有 mac 时靠它认单台背景（v2.24）。 */
    @Volatile private var lastBgExtraMacs: List<String> = emptyList()
    /** 已贴好背景的窗口根 -> "key:ver"，防重复贴、版本变了重贴。 */
    private val bgRootTokens: MutableMap<View, String> =
        Collections.synchronizedMap(WeakHashMap())
    private val cardBgTokens: MutableMap<View, String> =
        Collections.synchronizedMap(WeakHashMap())
    /** 每根当前贴图重试链代际：新链启动作废旧链，防多条链并行扫树/
     *  重启背景抢主线程（v2.32，配置连发时曾叠出多条 15 秒重试链）。 */
    private val bgDecorateGen: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap())
    /** 配置到达触发重贴的节流（背景配置没变时）：开盖期间 conn3 更新
     *  连发配置，每份都重贴+预热是动画卡顿主因之一（v2.32）。 */
    private val lastConfigDecorateAt: MutableMap<View, Long> =
        Collections.synchronizedMap(WeakHashMap())
    /** 配置读-改-写锁：广播合并/reportTriple/reportConnState/refresh
     *  在不同线程整表赋值，旧快照覆盖新 battery3/conn3（审计修正）。 */
    private val configLock = Any()
    /** 配置落盘 latest-wins 合并写：两路写者（广播/persistPrivateCache）
     *  共用单写者，旧值不许后落盘回滚，tmp+rename 防交错截断。 */
    private val confWritePending =
        java.util.concurrent.atomic.AtomicReference<Pair<File, String>?>(null)
    private val confWriteRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun scheduleConfWrite(file: File, rendered: String) {
        confWritePending.set(file to rendered)
        if (!confWriteRunning.compareAndSet(false, true)) return
        Thread {
            try {
                while (true) {
                    val job = confWritePending.getAndSet(null) ?: break
                    try {
                        val tmp = File(job.first.parentFile, job.first.name + ".tmp")
                        tmp.writeText(job.second)
                        if (!tmp.renameTo(job.first)) {
                            job.first.writeText(job.second)
                            try { tmp.delete() } catch (_: Throwable) {}
                        }
                    } catch (_: Throwable) {}
                }
            } finally {
                confWriteRunning.set(false)
                // 收尾窗口内又有新写：补跑一轮防丢
                confWritePending.get()?.let { scheduleConfWrite(it.first, it.second) }
            }
        }.apply { isDaemon = true; name = "mcf-conf-write" }.start()
    }

    /** 背景拉取有界并发（审计修正）：旧版每 key 一条 Thread 全量下载
     *  +解码，预热多 key 与播放抢 CPU。 */
    private val bgFetchExec = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "mcf-bg-fetch").apply { isDaemon = true }
    }
    /** 静态图预解码缓存 key:ver（拉取线程解，贴图主线程只取）。 */
    private val bgStaticBitmaps = LinkedHashMap<String, android.graphics.Bitmap>()
    /** 等待拉取完成的弹窗根（多载体/多设备不互相覆盖）。 */
    private val pendingBgRoots = ArrayList<Triple<WeakReference<View>, String?, List<String>>>()
    @Volatile private var pendingBgCtx2: Context? = null
    /** 背景清理串行执行器。 */
    private val bgCleanupExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "mcf-bg-cleanup").apply { isDaemon = true }
    }
    private val configDecorateHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var configDecorateTrailing: Runnable? = null

    private fun applyPopupBackground(activity: Activity, probe: Probe) {
        try {
            val root = activity.window?.decorView ?: return
            decorateRoot(root, probe.mac, activity.applicationContext, probe.allMacs + probe.macCandidates)
            applyFontColorForRoot(root)
        } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ 弹窗字体颜色
    // 字体颜色跟着背景走（BgOpt.fontColor，每个背景一份）：0=系统（不改）1=白字 2=黑字。
    // 只对真正贴了自定义背景的弹窗生效——没贴背景的弹窗一个字都不碰。
    // 只改 TextView 的文字/提示色，不动图标与背景；弹窗内容常在窗口加上后才
    // 填充，每个根再补三次延时重刷兜底。系统模式不进这里，零干预。

    private val fontAppliedRoots: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap())

    /** 已贴背景的窗口根 -> 该背景的字体颜色档。 */
    private val bgFontByRoot: MutableMap<View, Int> =
        Collections.synchronizedMap(WeakHashMap())

    private fun applyFontColorForRoot(root: View) {
        val mode = synchronized(bgFontByRoot) { bgFontByRoot[root] } ?: return
        applyFontColor(root, mode)
    }

    private fun applyFontColor(root: View, mode: Int) {
        if (mode != FilterConfig.FONT_WHITE && mode != FilterConfig.FONT_BLACK) return
        val color = if (mode == FilterConfig.FONT_WHITE) {
            android.graphics.Color.WHITE
        } else {
            android.graphics.Color.BLACK
        }
        try {
            setTextColors(root, color)
            val prev = synchronized(fontAppliedRoots) { fontAppliedRoots.put(root, mode) }
            if (prev != mode) {
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                for (delay in longArrayOf(250L, 700L, 1500L)) {
                    handler.postDelayed(
                        { try { setTextColors(root, color) } catch (_: Throwable) {} },
                        delay,
                    )
                }
            }
        } catch (_: Throwable) {}
    }

    private fun setTextColors(view: View, color: Int) {
        if (view is android.widget.TextView) {
            try { view.setTextColor(color) } catch (_: Throwable) {}
            try { view.setHintTextColor(color) } catch (_: Throwable) {}
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                try { setTextColors(view.getChildAt(i), color) } catch (_: Throwable) {}
            }
        }
    }

    private fun decorateRoot(root: View, mac: String?, appCtx: Context, extraMacs: List<String> = emptyList()) {
        try {
            refreshConfig()
            lastBgRoot = WeakReference(root)
            lastBgMac = mac
            if (extraMacs.isNotEmpty()) lastBgExtraMacs = extraMacs
            val bgKeys = config.bgKeysFor(mac, extraMacs)
            // 已贴好同 key/版本/选项且背景还在：只补 start 直接返回，
            // 不重启重试链、不刷字体（审计修正，窗口层重复调用防抖）
            val firstKey = bgKeys.firstOrNull()
            if (firstKey != null) {
                val ver0 = config.bgMap[firstKey] ?: 0L
                val token0 = "$firstKey:$ver0:${config.bgOptFor(firstKey).render()}"
                if (bgRootTokens[root] == token0) {
                    val card0 = findCardIn(root)
                    val bg0 = card0?.background as? ClippedBgDrawable
                    if (bg0 != null) {
                        bg0.startIfAnimated()
                        return
                    }
                }
            }
            val sel = when {
                bgKeys.isEmpty() -> "none"
                bgKeys[0] == FilterConfig.BG_ALL_KEY -> "all"
                else -> "specific"
            }
            // 新贴图链作废同根旧重试链（v2.32，短路返回不递增）
            val gen = synchronized(bgDecorateGen) {
                val g = (bgDecorateGen[root] ?: 0) + 1
                bgDecorateGen[root] = g
                g
            }
            if (config.debug) {
                log("BGDECIDE", null, "sel=$sel key=${bgKeys.firstOrNull() ?: "-"} mac=${mac ?: "-"} extra=${extraMacs.joinToString(",")} bgMap=${config.bgMap.keys.joinToString(",")} pkg=$targetPackage")
                lg("bg decide sel=$sel key=${bgKeys.firstOrNull() ?: "-"} mac=${mac ?: "-"} extra=$extraMacs bgMap=${config.bgMap.keys}")
            }
            // 候选按序尝试：专属图拉不到（已删/拉取失败）就回退「全部设备」图，
            // 不再像旧版那样卡在失效的专属 key 上、把 all 也挡死。
            for (key in bgKeys) {
                val ver = config.bgMap[key] ?: continue
                if (ver <= 0L) continue
                val bundleReady = synchronized(bgLock) {
                    val lf = bgLazyFrames["$key:$ver"]
                    if (bgBundleVer[key] == ver && lf != null) {
                        val f = lf.file
                        if (f != null && f.exists()) {
                            true
                        } else {
                            // 缓存文件被系统清掉：丢掉失效帧源，回落到重新拉取
                            lf.close()
                            bgLazyFrames.remove("$key:$ver")
                            bgBundleVer.remove(key)
                            false
                        }
                    } else {
                        false
                    }
                }
                if (bundleReady) {
                    // 帧包走文件懒帧源：buildBgContent 优先取懒帧，bytes 只是占位
                    decorateWithBytes(root, ByteArray(0), key, ver, 0, gen)
                    return
                }
                val ready = synchronized(bgLock) {
                    if (bgCacheVer[key] == ver && key !in bgMissing) bgCache[key] else null
                }
                if (ready != null) {
                    decorateWithBytes(root, ready, key, ver, 0, gen)
                    return
                }
                val knownMissing = synchronized(bgLock) {
                    if (key in bgMissing && bgCacheVer[key] == ver) {
                        val at = bgMissingAt[key]
                        if (at != null && SystemClock.elapsedRealtime() - at < 15_000L) {
                            true
                        } else {
                            // 失败已超 15 秒：清掉闩锁，这次弹窗重新拉一次
                            bgMissing.remove(key)
                            bgMissingAt.remove(key)
                            false
                        }
                    } else {
                        false
                    }
                }
                if (knownMissing) continue
                log("BGFETCH", null, "start key=$key ver=$ver pkg=$targetPackage")
                lg("bgfetch start key=$key ver=$ver pkg=$targetPackage")
                pendingBgRoot = WeakReference(root)
                pendingBgMac = mac
                pendingBgExtraMacs = extraMacs.ifEmpty { lastBgExtraMacs }
                pendingBgCtx = appCtx
                // 多根等待表（审计修正）：单槽 pending 会被后来的弹窗覆盖
                synchronized(pendingBgRoots) {
                    pendingBgRoots.removeAll { it.first.get() === root || it.first.get() == null }
                    pendingBgRoots.add(
                        Triple(WeakReference(root), mac, extraMacs.ifEmpty { lastBgExtraMacs }))
                    while (pendingBgRoots.size > 4) pendingBgRoots.removeAt(0)
                }
                pendingBgCtx2 = appCtx
                fetchBgBytes(appCtx, key, ver)
                return
            }
        } catch (_: Throwable) {}
    }

    /** 配置一到就预热背景：本地有缓存包直接解析、没有就后台拉，弹窗出现时立即有背景。 */
    private fun prewarmBg(ctx: Context) {
        try {
            for ((key, ver) in config.bgMap) {
                val ready = synchronized(bgLock) {
                    (bgLazyFrames["$key:$ver"] != null && bgBundleVer[key] == ver) ||
                        (bgCache.containsKey(key) && bgCacheVer[key] == ver) ||
                        // 失败闩锁新鲜期内不重拉：旧版每次配置广播都重下最大 256MB
                        (key in bgMissing && bgCacheVer[key] == ver &&
                            SystemClock.elapsedRealtime() - (bgMissingAt[key] ?: 0L) < 15_000L)
                }
                if (!ready) fetchBgBytes(ctx, key, ver)
            }
        } catch (_: Throwable) {}
    }

    /** 拉取完成通知全部等待根并清空等待表。 */
    private fun drainPendingBg() {
        val roots = synchronized(pendingBgRoots) {
            val copy = ArrayList(pendingBgRoots)
            pendingBgRoots.clear()
            copy
        }
        val c = pendingBgCtx2 ?: pendingBgCtx ?: return
        for ((ref, mac, extra) in roots) {
            val r = ref.get() ?: continue
            try { decorateRoot(r, mac, c, extra) } catch (_: Throwable) {}
        }
        if (roots.isEmpty()) {
            val r = pendingBgRoot?.get()
            if (r != null) {
                try { decorateRoot(r, pendingBgMac, c, pendingBgExtraMacs) } catch (_: Throwable) {}
            }
        }
    }

    private fun fetchBgBytes(ctx: Context, key: String, version: Long) {
        synchronized(bgLock) {
            // inFlight 带版本（审计修正）：旧版拉取中换新版不许被吞
            val cur = bgInFlight[key]
            if (cur != null && cur >= version) return
            bgInFlight[key] = version
        }
        bgFetchExec.execute {
            try {
                // 本进程缓存里已有同版本帧包（进程重启后包还在）：直接解析，省掉整包重传
                val permPre = java.io.File(ctx.cacheDir, "mcf_bg_${key}_$version.zip")
                if (permPre.isFile && permPre.length() > 0L) {
                    val cached = try { parseBundleFile(permPre) } catch (_: Throwable) { null }
                    if (cached != null) {
                        if (config.bgMap[key] != version) {
                            // 拉取期间已换新版：旧版不装缓存不盖 bundleVer
                            cached.close()
                            drainPendingBg()
                            return@execute
                        }
                        synchronized(bgLock) {
                            val mapKey = "$key:$version"
                            bgLazyFrames[mapKey]?.close()
                            bgLazyFrames[mapKey] = cached
                            bgBundleVer[key] = version
                            clearBgMissing(key)
                        }
                        try { if (!LazyFrames.anyPlaying()) cached.prefetch(0) } catch (_: Throwable) {}
                        lg("bg bundle from cache key=$key frames=${cached.size} pkg=$targetPackage")
                        log("BGFETCH", null, "bundle cached key=$key frames=${cached.size} pkg=$targetPackage")
                        drainPendingBg()
                        return@execute
                    }
                }
                // 流式下载到本进程缓存文件再分流：原画质帧包可达上百 MB，
                // 整包读进内存会爆，超过上限还会被截断成坏包
                val dlTmp = java.io.File(ctx.cacheDir, "mcf_bg_dl_${key}_$version.tmp")
                var dlTotal = 0L
                val head = ByteArray(8)
                var headLen = 0
                // 期望长度（提供方文件大小）：传输中途断了能当场发现并重试一次，
                // 别把截断的坏包当成功（坏包解析失败再叠加失败闩锁，就是「只有重导才显示」）
                val expectedLen = try {
                    ctx.contentResolver.openAssetFileDescriptor(
                        Uri.parse(ConfigBus.bgUri(key)), "r",
                    )?.use { it.length } ?: -1L
                } catch (_: Throwable) {
                    -1L
                }
                var dlOk = false
                if (expectedLen > 256L * 1024 * 1024) {
                    // 已知超限直接判失败，不读满 256MB 再重下第二遍
                    synchronized(bgLock) {
                        if (config.bgMap[key] == version) {
                            markBgMissing(key)
                            bgCacheVer[key] = version
                        }
                    }
                    drainPendingBg()
                    return@execute
                }
                for (attempt in 0..1) {
                    dlTotal = 0L
                    headLen = 0
                    val okOnce = try {
                        ctx.contentResolver.openInputStream(
                            Uri.parse(ConfigBus.bgUri(key)),
                        )?.use { ins ->
                            java.io.FileOutputStream(dlTmp).use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n <= 0) break
                                    if (headLen < head.size) {
                                        val c = minOf(n, head.size - headLen)
                                        System.arraycopy(buf, 0, head, headLen, c)
                                        headLen += c
                                    }
                                    out.write(buf, 0, n)
                                    dlTotal += n
                                    if (dlTotal > 256L * 1024 * 1024) {
                                        throw java.io.IOException("bg too large")
                                    }
                                }
                            }
                            true
                        } ?: false
                    } catch (_: Throwable) {
                        false
                    }
                    if (okOnce && (expectedLen <= 0L || dlTotal == expectedLen)) {
                        dlOk = true
                        break
                    }
                    log(
                        "BGFETCH", null,
                        "retry key=$key attempt=$attempt got=$dlTotal want=$expectedLen pkg=$targetPackage",
                    )
                }
                var bytes: ByteArray? = null
                if (dlOk && dlTotal > 0L && headLen >= 2 &&
                    head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
                ) {
                    // 视频帧包：转正到缓存文件，ZipFile 随机访问逐帧读，内存只留解码缓存
                    val perm = java.io.File(ctx.cacheDir, "mcf_bg_${key}_$version.zip")
                    try { dlTmp.copyTo(perm, overwrite = true) } catch (_: Throwable) {}
                    val parsed = parseBundleFile(perm)
                    if (config.bgMap[key] != version) {
                        parsed?.close()
                        try { dlTmp.delete() } catch (_: Throwable) {}
                        drainPendingBg()
                        return@execute
                    }
                    synchronized(bgLock) {
                        val mapKey = "$key:$version"
                        val old = bgLazyFrames[mapKey]
                        if (parsed != null) {
                            if (old != null && old !== parsed) {
                                old.close()
                                old.file?.let {
                                    if (it.absolutePath != perm.absolutePath) {
                                        try { it.delete() } catch (_: Throwable) {}
                                    }
                                }
                            }
                            bgLazyFrames[mapKey] = parsed
                            bgBundleVer[key] = version
                            clearBgMissing(key)
                            try { if (!LazyFrames.anyPlaying()) parsed.prefetch(0) } catch (_: Throwable) {}
                            log(
                                "BGFETCH", null,
                                "bundle ok key=$key frames=${parsed.size} bytes=$dlTotal pkg=$targetPackage",
                            )
                        } else {
                            markBgMissing(key)
                            log(
                                "BGFETCH", null,
                                "bundle parse failed key=$key bytes=$dlTotal pkg=$targetPackage",
                            )
                            try { perm.delete() } catch (_: Throwable) {}
                        }
                        bgCacheVer[key] = version
                    }
                    try {
                        ctx.cacheDir.listFiles()?.forEach { f ->
                            if (f.name.startsWith("mcf_bg_${key}_") && f.name != perm.name) {
                                try { f.delete() } catch (_: Throwable) {}
                            }
                        }
                    } catch (_: Throwable) {}
                    lg("bg bundle fetched key=$key version=$version bytes=$dlTotal pkg=$targetPackage")
                } else {
                    // 非帧包整包进内存：128MB 封顶，超了当拉取失败，不爆宿主进程
                    bytes = if (dlOk && dlTotal in 1..128L * 1024 * 1024) {
                        try { dlTmp.readBytes() } catch (_: Throwable) { null }
                    } else {
                        null
                    }
                    if (config.bgMap[key] != version) {
                        try { dlTmp.delete() } catch (_: Throwable) {}
                        drainPendingBg()
                        return@execute
                    }
                    synchronized(bgLock) {
                        if (bytes != null && bytes.isNotEmpty()) {
                            bgCache[key] = bytes
                            trimBgCachesLocked(key)
                            clearBgMissing(key)
                        } else {
                            bgCache.remove(key)
                            markBgMissing(key)
                        }
                        bgCacheVer[key] = version
                    }
                }
                try { dlTmp.delete() } catch (_: Throwable) {}
                // 原视频：先抓一张海报帧兜底（解码器出帧前先有图可画，解码失败也不空）
                if (bytes != null && bytes.size >= 8 &&
                    bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
                ) {
                    try {
                        val r = android.media.MediaMetadataRetriever()
                        try {
                            r.setDataSource(mediaDataSourceFor(bytes))
                            val rot = r.extractMetadata(
                                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
                            )?.toIntOrNull() ?: 0
                            var poster = r.getFrameAtTime(
                                0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST,
                            )
                            if (poster != null && rot != 0) {
                                val m = android.graphics.Matrix().apply {
                                    postRotate(rot.toFloat())
                                }
                                poster = android.graphics.Bitmap.createBitmap(
                                    poster, 0, 0, poster.width, poster.height, m, true,
                                )
                            }
                            if (poster != null) {
                                // 海报帧原尺寸可达 4K（~33MB/张）：压到长边 ≤2048 再缓存
                                val pm = maxOf(poster.width, poster.height)
                                if (pm > 2048) {
                                    val sc = 2048f / pm
                                    poster = android.graphics.Bitmap.createScaledBitmap(
                                        poster,
                                        (poster.width * sc).toInt().coerceAtLeast(1),
                                        (poster.height * sc).toInt().coerceAtLeast(1),
                                        true,
                                    )
                                }
                                synchronized(bgLock) {
                                    bgVideoPoster["$key:$version"] = poster
                                    trimBgCachesLocked(key)
                                }
                                lg("bg video poster key=$key ${poster.width}x${poster.height}")
                            }
                        } finally {
                            try { r.release() } catch (_: Throwable) {}
                        }
                    } catch (t: Throwable) {
                        lg("bg video poster failed key=$key: ${t.message}")
                    }
                }
                // GIF 在拉取线程里先解成帧（自有播放器要逐帧控制模式/速度），
                // 别等到贴图时在主线程解码卡弹窗。
                if (bytes != null && GifDecoder.isGif(bytes)) {
                    try {
                        // 边解边按总像素预算抽稀（24M 像素≈96MB 位图），
                        // 不先全量保留 120 帧再抽，宿主进程峰值内存可控
                        val frames = GifDecoder.decode(bytes, maxTotalPx = 24_000_000L)
                        if (frames.size >= 2) {
                            val bitmaps = frames.map { f ->
                                android.graphics.Bitmap.createBitmap(
                                    f.pixels, f.width, f.height,
                                    android.graphics.Bitmap.Config.ARGB_8888,
                                )
                            }
                            synchronized(bgLock) {
                                bgGifFrames["$key:$version"] = bitmaps
                                bgGifDelays["$key:$version"] =
                                    IntArray(frames.size) { frames[it].delayMs }
                                trimBgCachesLocked(key)
                            }
                            log("BGGIF", null, "key=$key frames=${frames.size} pkg=$targetPackage")
                            lg("bg gif decoded key=$key frames=${frames.size}")
                        }
                    } catch (t: Throwable) {
                        lg("bg gif decode failed key=$key: ${t.message}")
                    }
                }
                // 静态图在拉取线程预解码（审计修正）：贴图主线程不再解码，
                // 重试轮次也不重解
                if (bytes != null && bytes.size >= 4 &&
                    ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) ||
                        (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()))
                ) {
                    try {
                        decodeSampled(bytes)?.let { bmp ->
                            synchronized(bgLock) {
                                bgStaticBitmaps["$key:$version"] = bmp
                                trimBgCachesLocked(key)
                            }
                        }
                    } catch (_: Throwable) {}
                }
                lg("bg fetched key=$key version=$version bytes=${bytes?.size ?: -1} pkg=$targetPackage")
                if (bytes != null && bytes.isNotEmpty()) {
                    log("BGFETCH", null, "bytes ok key=$key bytes=${bytes.size} pkg=$targetPackage")
                }
                drainPendingBg()
            } catch (t: Throwable) {
                synchronized(bgLock) {
                    bgCache.remove(key)
                    markBgMissing(key)
                    bgCacheVer[key] = version
                }
                lg("bg fetch failed key=$key version=$version pkg=$targetPackage: ${t.message}")
                log("BGFETCH", null, "failed2 key=$key ver=$version err=${t.message} pkg=$targetPackage")
                log("BGFETCH", null, "failed key=$key ver=$version err=${t.message} pkg=$targetPackage")
            } finally {
                synchronized(bgLock) { if (bgInFlight[key] == version) bgInFlight.remove(key) }
            }
        }
    }

    /** 贴图内容：静态位图 / 系统动图（WebP 用）/ GIF 帧 / 视频懒帧 / 视频直放，五选一。 */
    private class BgContent(
        val bitmap: android.graphics.Bitmap? = null,
        val animated: AnimatedImageDrawable? = null,
        val gifBitmaps: List<android.graphics.Bitmap>? = null,
        val gifDelays: IntArray? = null,
        val lazy: LazyFrames? = null,
        val videoBytes: ByteArray? = null,
    ) {
        val kind: String
            get() = when {
                gifBitmaps != null -> "frames(${gifBitmaps.size}f)"
                lazy != null -> "frames(${lazy.size}f)"
                videoBytes != null -> "video"
                animated != null -> "anim"
                else -> "static"
            }
    }

    /**
     * 视频帧包文件（ZIP：meta.txt 记 fps，fNNN.jpg 为帧）拆成懒帧源：ZipFile 随机访问，
     * 帧字节按需从文件读，不整包进内存。总像素预算靠第一帧尺寸估算，超了抽帧、帧时长加倍补偿。
     */
    private fun parseBundleFile(file: java.io.File): LazyFrames? {
        return try {
            val zip = java.util.zip.ZipFile(file)
            var fps = 10
            val names = ArrayList<String>()
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (e.name == "meta.txt") {
                    if (e.size > 64 * 1024) continue
                    val text = zip.getInputStream(e).use { it.readBytes() }
                        .toString(Charsets.US_ASCII)
                    val m = Regex("fps=(\\d+)").find(text)
                    fps = m?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 120) ?: 10
                } else if (e.name.endsWith(".jpg")) {
                    names.add(e.name)
                }
            }
            names.sort()
            if (names.size < 2) {
                try { zip.close() } catch (_: Throwable) {}
                return null
            }
            val first = zip.getEntry(names[0])?.takeIf { it.size in 1..16L * 1024 * 1024 }?.let {
                zip.getInputStream(it).use { st -> st.readBytes() }
            }
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (first != null) {
                BitmapFactory.decodeByteArray(first, 0, first.size, boundsOpts)
            }
            val px = boundsOpts.outWidth.toLong() * boundsOpts.outHeight.toLong()
            var delay = 1000 / fps
            var keep = names
            // 播放端软件解码上限约 30fps：源帧率高于 40fps 时先抽帧降下来，
            // 不然每帧间隔比解码耗时还短、必然掉帧（延时按倍数补偿，总时长不变）
            if (fps > 40 && keep.size > 2) {
                val step = (fps + 29) / 30
                val next = ArrayList<String>()
                var i = 0
                while (i < keep.size) {
                    next.add(keep[i])
                    i += step
                }
                if (next.size >= 2) {
                    keep = next
                    delay *= step
                }
            }
            if (px > 0) {
                while (keep.size > 2 && px * keep.size > 200_000_000L) {
                    val next = ArrayList<String>()
                    var i = 0
                    while (i < keep.size) {
                        next.add(keep[i])
                        i += 2
                    }
                    keep = next
                    delay *= 2
                }
            }
            LazyFrames(zip, keep, IntArray(keep.size) { delay })
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 静态图解码：只在解码时按 2 的幂采样到长边 ≤2880（存的文件不动、画质不减），
     * 防超大原图照片在弹窗进程里全尺寸解码爆内存。
     */
    private fun decodeSampled(bytes: ByteArray): android.graphics.Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = BgBudget.sampleSize(maxDim, 2880)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun buildBgContent(bytes: ByteArray, key: String, version: Long): BgContent? {
        // 帧缓存优先：GIF 在拉取线程里解好了帧；视频帧包是懒帧源（拆包即得）
        val (cachedBitmaps, cachedDelays) = synchronized(bgLock) {
            bgGifFrames["$key:$version"] to bgGifDelays["$key:$version"]
        }
        if (cachedBitmaps != null && cachedDelays != null && cachedBitmaps.size >= 2) {
            return BgContent(gifBitmaps = cachedBitmaps, gifDelays = cachedDelays)
        }
        val lazy = synchronized(bgLock) { bgLazyFrames["$key:$version"] }
        if (lazy != null && lazy.size >= 2) {
            return BgContent(lazy = lazy)
        }
        // 原视频（MP4 容器）：直播放器边解边画，原帧率；海报帧作兜底静态图
        if (bytes.size >= 8 &&
            bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
        ) {
            val poster = synchronized(bgLock) { bgVideoPoster["$key:$version"] }
            return BgContent(bitmap = poster, videoBytes = bytes)
        }
        if (GifDecoder.isGif(bytes)) {
            // 只有 1 帧或解码没跟上：当静态图用第一帧
            return try {
                decodeSampled(bytes)?.let { BgContent(bitmap = it) }
            } catch (_: Throwable) {
                null
            }
        }
        // JPEG/PNG 静态图：优先拉取线程预解码缓存，主线程不解码
        if (bytes.size >= 4 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) ||
                (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()))
        ) {
            synchronized(bgLock) { bgStaticBitmaps["$key:$version"] }
                ?.let { return BgContent(bitmap = it) }
            return try {
                decodeSampled(bytes)?.also { bmp ->
                    synchronized(bgLock) {
                        bgStaticBitmaps["$key:$version"] = bmp
                        trimBgCachesLocked(key)
                    }
                }?.let { BgContent(bitmap = it) }
            } catch (_: Throwable) {
                null
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val src = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                val d = ImageDecoder.decodeDrawable(src) { decoder, info, _ ->
                    // 长边压到 ≤2880，防超大 WebP 全尺寸解码爆宿主内存
                    val m = maxOf(info.size.width, info.size.height)
                    if (m > 2880) {
                        val scale = 2880f / m
                        decoder.setTargetSize(
                            (info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
                if (d is AnimatedImageDrawable) {
                    // WebP 等系统动图：播一次停靠 repeatCount，其余模式退化为循环
                    try {
                        d.repeatCount = if (config.bgOptFor(key).mode == BgOpt.MODE_ONCE) {
                            0
                        } else {
                            AnimatedImageDrawable.REPEAT_INFINITE
                        }
                    } catch (_: Throwable) {}
                    return BgContent(animated = d)
                }
                if (d is BitmapDrawable) return BgContent(bitmap = d.bitmap)
            } catch (_: Throwable) {}
        }
        return try {
            decodeSampled(bytes)?.let { BgContent(bitmap = it) }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 把图片贴进窗口里的卡片。窗口刚建时尺寸还没量出来、内容可能还没塞完，
     * 所以带重试多试几次（0/200/400/800/1500/2500/4000ms，内容挂得晚也能赶上）。
     */
    private fun decorateWithBytes(root: View, bytes: ByteArray, key: String, version: Long, attempt: Int, gen: Int) {
        root.post {
            try {
                if (synchronized(bgDecorateGen) { bgDecorateGen[root] } != gen) {
                    return@post // 已被更新的贴图链取代，旧链整条停掉
                }
                if (config.bgMap[key] != version) {
                    lg("bg skip version-mismatch key=$key want=$version have=${config.bgMap[key]} attempt=$attempt")
                    return@post
                }
                val token = "$key:$version:${config.bgOptFor(key).render()}"
                val curCard = findCardIn(root)
                if (bgRootTokens[root] == token && curCard?.background is ClippedBgDrawable) {
                    // 已贴好：只补 start（播放中 startIfAnimated 不再预取打断，
                    // v2.32）；字体色前几轮补刷防内容晚挂，之后不再扫树抢帧
                    (curCard.background as? ClippedBgDrawable)?.startIfAnimated()
                    if (attempt <= 2) applyFontColorForRoot(root)
                } else {
                    // v2.23 竞态修复：系统弹窗动画/布局可能在贴图后把卡片
                    // background 重设回白底，旧逻辑只看 token 就不再重贴，
                    // 表现为间歇白底。重试轮次发现背景已被换掉就清 token 重贴。
                    if (bgRootTokens[root] == token) {
                        bgRootTokens.remove(root)
                        curCard?.let { cardBgTokens.remove(it) }
                        lg("bg overwritten by system, reapply key=$key attempt=$attempt")
                    }
                    val card = curCard
                    if (card != null && cardBgTokens[card] == token &&
                        card.background is ClippedBgDrawable) {
                        // 同一张卡已经贴着同版本背景：只补 start，不重建（重建会从头播）
                        (card.background as? ClippedBgDrawable)?.startIfAnimated()
                        if (attempt <= 2) applyFontColorForRoot(root)
                    } else if (card != null) {
                        // v2.25：card token 命中但 background 已被系统换回白底
                        // （root token 未命中时走这条）同样清 token 重贴，
                        // 旧版只 restart 不重贴，白底定格到弹窗关闭
                        if (cardBgTokens[card] == token) {
                            cardBgTokens.remove(card)
                            bgRootTokens.remove(root)
                            lg("bg overwritten by system (card), reapply key=$key attempt=$attempt")
                        }
                        val content = buildBgContent(bytes, key, version)
                        if (content != null && applyToCard(card, content, key)) {
                            bgRootTokens[root] = token
                            cardBgTokens[card] = token
                            val fc = config.bgOptFor(key).fontColor
                            synchronized(bgFontByRoot) { bgFontByRoot[root] = fc }
                            applyFontColor(root, fc)
                            log(
                                "BGAPPLY", null,
                                "key=$key kind=${content.kind} bytes=${bytes.size} pkg=$targetPackage",
                            )
                            lg(
                                "bg applied card=${card.javaClass.name} ${card.width}x${card.height} " +
                                    "key=$key bytes=${bytes.size} attempt=$attempt kind=${content.kind}",
                            )
                            if (config.debug) dumpHierarchy(root)
                        } else {
                            lg("bg skip content-or-apply-failed key=$key attempt=$attempt card=${card.javaClass.simpleName} content=${content != null}")
                        }
                    } else if (attempt >= 7) {
                        // 找不到卡片就放弃（旧版垫整窗兜底会糊满屏，已删）
                        lg("bg: no card found in window root=${root.javaClass.simpleName}")
                        if (config.debug) dumpHierarchy(root)
                    }
                }
            } catch (_: Throwable) {}
        }
        if (attempt < 7 &&
            synchronized(bgDecorateGen) { bgDecorateGen[root] } == gen) {
            root.postDelayed(
                { decorateWithBytes(root, bytes, key, version, attempt + 1, gen) },
                when (attempt) {
                    0 -> 200L
                    1 -> 400L
                    2 -> 800L
                    3 -> 1500L
                    4 -> 2500L
                    5 -> 4000L
                    else -> 6000L
                },
            )
        }
    }

    /**
     * 找卡片：不再要求自带背景（v1.23 就栽在这——卡片可能没背景、或弹窗根本
     * 不在 Activity 里）。规则：宽 ≥ 窗口一半、高在窗口 15%~92% 之间的大块
     * 可见视图里，自带背景的权重最高、容器次之，按面积挑最大。
     */
    private fun findCardIn(root: View): View? {
        val rw = root.width
        val rh = root.height
        if (rw <= 0 || rh <= 0) return null
        var best: View? = null
        var bestScore = 0L
        fun walk(v: View, depth: Int) {
            if (depth > 12) return
            try {
                if (v !== root && v.visibility == View.VISIBLE) {
                    val w = v.width
                    val h = v.height
                    if (w >= rw * 0.5 && h >= rh * 0.15 && h <= rh * 0.92) {
                        var score = w.toLong() * h.toLong()
                        if (v.background != null) score *= 3
                        if (v is ViewGroup) score = score * 6 / 5
                        if (score > bestScore) {
                            bestScore = score
                            best = v
                        }
                    }
                }
                if (v is ViewGroup) {
                    var i = 0
                    while (i < v.childCount) {
                        walk(v.getChildAt(i), depth + 1)
                        i++
                    }
                }
            } catch (_: Throwable) {}
        }
        walk(root, 0)
        return best
    }

    /**
     * 贴到卡片上：直接把卡片的 background 换成按原圆角裁剪的图片 Drawable。
     * 背景永远画在内容之下，不碰布局——v1.25 用「插入 MATCH_PARENT 图片层」
     * 贴图，卡片若是纵向 LinearLayout 会把耳机图/电量行全挤出画面，已废弃。
     */
    private fun applyToCard(card: View, content: BgContent, key: String): Boolean {
        return try {
            (card.background as? ClippedBgDrawable)?.release()
            val bg = ClippedBgDrawable(
                bitmap = content.bitmap,
                animated = content.animated,
                gifBitmaps = content.gifBitmaps,
                gifDelays = content.gifDelays,
                lazyFrames = content.lazy,
                videoBytes = content.videoBytes,
                opt = config.bgOptFor(key),
                radii = cardRadii(card),
                bgLog = { msg ->
                    lg("bgvid key=$key $msg")
                    log("BGVID", null, "key=$key $msg")
                },
            )
            card.background = bg
            bg.startIfAnimated()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 卡片圆角：优先读原背景 GradientDrawable 的逐角半径，其次视图轮廓，最后全 0（直角）。 */
    private fun cardRadii(card: View): FloatArray {
        try {
            val bgd = card.background
            if (bgd is android.graphics.drawable.GradientDrawable) {
                val r = try { bgd.cornerRadii } catch (_: Throwable) { null }
                if (r != null && r.size == 8) return r.clone()
                val u = try { bgd.cornerRadius } catch (_: Throwable) { 0f }
                if (u > 0f) return FloatArray(8) { u }
            }
            val outline = android.graphics.Outline()
            card.outlineProvider?.getOutline(card, outline)
            if (outline.radius > 0f) return FloatArray(8) { outline.radius }
        } catch (_: Throwable) {}
        return FloatArray(8) { 0f }
    }

    /** debug 时把窗口视图层级打进日志，供背景不显形时对着结构再适配。 */
    private fun dumpHierarchy(root: View) {
        try {
            val sb = StringBuilder("bg hierarchy root=${root.javaClass.simpleName}:")
            fun walk(v: View, d: Int) {
                if (sb.length > 1800) return
                sb.append('\n').append("  ".repeat(d)).append(v.javaClass.simpleName)
                    .append(' ').append(v.width).append('x').append(v.height)
                    .append(" bg=").append(v.background?.javaClass?.simpleName ?: "null")
                if (v is ViewGroup) {
                    var i = 0
                    while (i < v.childCount && i < 12) {
                        walk(v.getChildAt(i), d + 1)
                        i++
                    }
                }
            }
            walk(root, 0)
            lg(sb.toString())
        } catch (_: Throwable) {}
    }

    /** 最近一次带 MAC 的设备探测（窗口文字认不出改名耳机时，给背景挑图兜底）。 */
    private fun latestRecentMac(maxAgeMs: Long): String? {
        val now = System.currentTimeMillis()
        return recent.values
            .filter { it.mac != null && now - it.at <= maxAgeMs }
            .maxByOrNull { it.at }
            ?.mac
    }

    private fun remember(probe: Probe) {        try {
            val key = probe.mac ?: probe.deviceName?.lowercase() ?: return
            recent[key] = Recent(probe.mac, probe.deviceName, probe.bonded, System.currentTimeMillis())
            val now = System.currentTimeMillis()
            if (recent.size > 64) {
                recent.entries.removeIf { now - it.value.at > 120_000 }
                if (recent.size > 64) recent.clear()
            }
        } catch (_: Throwable) {}
    }

    private fun enrichWithRecent(probe: Probe): Probe {
        try {
            if (probe.mac != null) return probe
            val name = probe.deviceName?.lowercase() ?: return probe
            val hit = recent.values.firstOrNull {
                it.mac != null && it.name?.lowercase() == name &&
                    System.currentTimeMillis() - it.at < 120_000
            } ?: return probe
            return probe.copy(mac = hit.mac, bonded = probe.bonded ?: hit.bonded)
        } catch (_: Throwable) {
            return probe
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        try {
            // v2.18：设置/耳机是可选作用域，进程里首个加载的包未必是它们
            // 本身（设置主进程可能先加载其他包），旧门控 isFirstPackage 会
            // 让详情页所在进程整串不装、installed 却从子进程发出，诊断看着
            // 装上了实际详情进程没 hook。无关包直接返回且不占 hooked 名额，
            // 可选作用域包不看 isFirstPackage、来了就装。
            if (param.packageName !in HookApps.PACKAGES) return
            val optionalPkg = param.packageName == Targets.SETTINGS ||
                param.packageName == Targets.EARPHONE
            if (!param.isFirstPackage && !optionalPkg) return
            if (hooked) return
            hooked = true
            targetPackage = param.packageName
            refreshConfig(force = true)
            ensureConfigBus()
            val cl = param.classLoader
            // 逐个安装各自兜底：一处抛错不许整串 hook 全不装（审计真问题 7）
            val installCounts = LinkedHashMap<String, Int>()
            fun install(name: String, block: () -> Unit) {
                val before = hookInstallTotal
                try { block() } catch (t: Throwable) { lge("hook install failed: $name", t) }
                installCounts[name] = hookInstallTotal - before
            }
            if (param.packageName == "com.xiaomi.bluetooth") {
                install("saveLastBattery") { hookSaveLastBattery(cl) }
                install("notificationCancel") { hookNotificationCancel(cl) }
                install("headsetCardText") { hookHeadsetCardText(cl) }
                install("cardPoster") { hookCardPoster(cl) }
            }
            if (param.packageName == "com.milink.service") {
                // 设备融合中心断联电量：显示侧在设备互联进程
                install("fusionBattery") { hookFusionBattery(cl) }
            }
            if (param.packageName == Targets.EARPHONE) {
                // 小米耳机 app：只装断联电量显示 + 配置通道，过滤层绝不进。
                // 用户在 LSPosed 取消勾选时本进程根本不会被注入，功能自然
                // 完全不启用；模块侧的广播/重启也按作用域判定跳过它。
                install("earphoneBattery") { hookEarphoneBattery(cl) }
                install("applicationOnCreate") { hookApplicationOnCreate(cl) }
                lg("earphone hooks installed enabled=${config.enabled} whitelist=${config.whitelist.size}")
                return
            }
            if (param.packageName == Targets.SETTINGS) {
                // 设置：只装蓝牙详情页断联电量 + 配置通道，过滤层绝不进，
                // 不写蓝牙框架、不落任何文件。取消勾选时不注入、完全不启用。
                install("settingsBattery") { hookSettingsBattery(cl) }
                install("applicationOnCreate") { hookApplicationOnCreate(cl) }
                lg("settings hooks installed enabled=${config.enabled} whitelist=${config.whitelist.size}")
                return
            }
            if (param.packageName !in TARGETS) {
                // 不在过滤目标内的进程：只留配置通道，过滤层不进
                lg("battery-only hooks in ${param.packageName}")
                return
            }
            // 过滤层按进程瘦身（v2.0）：弹窗宿主已实证 com.xiaomi.bluetooth，
            // 六层全留；其余进程只留便宜的兜底层，撤掉热路径/有害层——
            // 窗口层每窗走视图树（融合中心界面里还会误贴背景）、广播层每条
            // 广播都解析（蓝牙栈进程里拦投递可能伤栈本身）、类发现层枚举
            // 全部 dex 且吞扫描结果（设备互联靠扫描发现设备，不能吞）。
            // startActivity 三家都留：便宜，且 OS3 宿主若不同还能兜住弹窗入口。
            install("startActivity") { hookStartActivity(cl) }
            when (param.packageName) {
                "com.xiaomi.bluetooth" -> {
                    install("notifications") { hookNotifications(cl) }
                    install("activityOnCreate") { hookActivityOnCreate(cl) }
                    install("windowManager") { hookWindowManager(cl) }
                    install("broadcastDispatch") { hookBroadcastDispatch(cl) }
                    install("discoveredClasses") { hookDiscoveredClasses(cl, param.packageName) }
                }
                "com.milink.service", "com.xiaomi.mi_connect_service" -> {
                    install("notifications") { hookNotifications(cl) }
                    install("activityOnCreate") { hookActivityOnCreate(cl) }
                }
                // com.android.bluetooth（蓝牙栈）：只留 startActivity 兜底，
                // 通知/onCreate 是栈内部界面（配对弹窗误伤风险），其余三层同上撤掉
            }
            install("applicationOnCreate") { hookApplicationOnCreate(cl) }
            // OS3 首测眼睛（v2.36）：各层装上几个回传诊断，类改名=0 可见
            val counts = installCounts.entries.joinToString(" ") { "${it.key}=${it.value}" }
            lg("hooks installed in ${param.packageName} $counts enabled=${config.enabled} whitelist=${config.whitelist.size}")
            reportHostDiagLater("installed pkg=${param.packageName} $counts")
            log("init", null, "hooks installed enabled=${config.enabled} wl=${config.whitelist.size}")
        } catch (t: Throwable) {
            lge("init failed", t)
        }
    }

    // ------------------------------------------------------------ config

    private fun refreshConfig(force: Boolean = false) {
        synchronized(configLock) { refreshConfigLocked(force) }
    }

    private fun refreshConfigLocked(force: Boolean = false) {
        ensureConfigBus()
        maybeRePull()
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRead < 1000) return
        lastRead = now
        val bus = busConfig
        if (bus != null) {
            config = bus
            // 文件序号比广播新（广播漏了某次同步）：以文件为准并回填 bus，
            // 不让进程内旧配置永久压过更新的文件
            // conf 未变跳过整份 parse（审计修正，decorate 热路径文件 IO）
            val stamp = if (CONF_FILE.canRead()) {
                "${CONF_FILE.lastModified()}:${CONF_FILE.length()}"
            } else {
                ""
            }
            if (stamp.isNotEmpty() && stamp != lastConfStamp) {
                lastConfStamp = stamp
                val f = FilterConfig.load(CONF_FILE)
                if (f.seq > bus.seq) {
                    // battery3 本地优先同广播接收：文件是设置页存货，可能比本进程旧
                    val merged = if (targetPackage == "com.xiaomi.bluetooth" &&
                        config.battery3.isNotEmpty()
                    ) {
                        val m = LinkedHashMap(f.battery3)
                        for ((k, v) in config.battery3) m[k] = v
                        f.copy(
                            battery3 = m,
                            conn3 = FilterConfig.mergeConn3(config.conn3, f.conn3),
                        )
                    } else {
                        f.copy(conn3 = FilterConfig.mergeConn3(config.conn3, f.conn3))
                    }
                    busConfig = merged
                    config = merged
                    configSource = "file-newer"
                    lastConfigSeq = maxOf(lastConfigSeq, f.seq)
                }
            }
            maybeCleanupBg()
            return
        }
        val f = FilterConfig.load(CONF_FILE)
        // 文件能读到（普通进程）就用文件并标注来源；读不到时 load 返回默认配置，
        // 来源保持当前值（可能是 cache/default），日志里能看出这个进程没拿到真实配置。
        if (CONF_FILE.canRead()) {
            config = f
            configSource = "file"
            lastConfigSeq = maxOf(lastConfigSeq, f.seq)
        }
        maybeCleanupBg()
    }

    @Volatile private var lastCleanedBgMap: Map<String, Long>? = null

    /**
     * 背景集合变了（删除/替换）时，清掉不再被引用的帧包文件与内存帧源：
     * 用户在设置里删掉的背景，不能在弹窗进程的缓存目录里一直留着。
     * 配置没变时零开销（快照比对后直接返回）。
     */
    private fun maybeCleanupBg() {
        if (targetPackage == Targets.EARPHONE || targetPackage == Targets.SETTINGS) return // 可选作用域不碰背景缓存文件
        val ctx = appContext ?: return
        if (lastCleanedBgMap == config.bgMap) return
        // 串行清理（审计修正）：多条清理线程可互删对方保留的 zip、
        // close 正在播放的帧源；执行时重读最新 bgMap，成功后才记账
        bgCleanupExec.execute {
            try {
                val current = config.bgMap
                if (lastCleanedBgMap == current) return@execute
                val stale = synchronized(bgLock) {
                    val out = ArrayList<LazyFrames>()
                    val it = bgLazyFrames.entries.iterator()
                    while (it.hasNext()) {
                        val e = it.next()
                        val k = e.key.substringBefore(':')
                        val v = e.key.substringAfter(':').toLongOrNull()
                        if (current[k] != v && !e.value.isPlaying()) {
                            out.add(e.value)
                            it.remove()
                            if (bgBundleVer[k] == v) bgBundleVer.remove(k)
                        }
                    }
                    out
                }
                for (lf in stale) {
                    lf.close()
                    lf.file?.let { try { it.delete() } catch (_: Throwable) {} }
                }
                synchronized(bgLock) {
                    val kit = bgCache.keys.iterator()
                    while (kit.hasNext()) {
                        if (kit.next() !in current) kit.remove()
                    }
                    val git = bgGifFrames.keys.iterator()
                    while (git.hasNext()) {
                        val gk = git.next()
                        if (current[gk.substringBefore(':')] !=
                            gk.substringAfter(':').toLongOrNull()
                        ) {
                            git.remove()
                        }
                    }
                    bgGifDelays.keys.retainAll(bgGifFrames.keys)
                    val sit = bgStaticBitmaps.keys.iterator()
                    while (sit.hasNext()) {
                        val sk = sit.next()
                        if (current[sk.substringBefore(':')] !=
                            sk.substringAfter(':').toLongOrNull()
                        ) {
                            sit.remove()
                        }
                    }
                    val pit = bgVideoPoster.keys.iterator()
                    while (pit.hasNext()) {
                        val pk = pit.next()
                        if (current[pk.substringBefore(':')] !=
                            pk.substringAfter(':').toLongOrNull()
                        ) {
                            pit.remove()
                        }
                    }
                }
                // 磁盘扫尾：缓存目录里不再被当前配置引用的帧包/下载临时文件一律删掉
                val files = try { ctx.cacheDir.listFiles() } catch (_: Throwable) { null }
                if (files != null) {
                    for (f in files) {
                        val name = f.name
                        if (name.startsWith("mcf_bg_") && name.endsWith(".zip")) {
                            val core = name.removePrefix("mcf_bg_").removeSuffix(".zip")
                            val k = core.substringBeforeLast('_')
                            val v = core.substringAfterLast('_').toLongOrNull()
                            if (current[k] != v) {
                                try { f.delete() } catch (_: Throwable) {}
                            }
                        } else if (name.startsWith("mcf_bg_dl_") && name.endsWith(".tmp")) {
                            val k = name.removePrefix("mcf_bg_dl_").removeSuffix(".tmp").substringBeforeLast('_')
                            val inFlight = synchronized(bgLock) { k in bgInFlight }
                            if (!inFlight) {
                                try { f.delete() } catch (_: Throwable) {}
                            }
                        }
                    }
                }
                // 仍有播放中的过期帧源没清：不记账，下次配置再清
                val stillStale = synchronized(bgLock) {
                    bgLazyFrames.keys.any { mk ->
                        current[mk.substringBefore(':')] !=
                            mk.substringAfter(':').toLongOrNull()
                    }
                }
                if (!stillStale) lastCleanedBgMap = current
                lg("bg cleanup done, keep=${current.keys}")
            } catch (_: Throwable) {}
        }
    }

    /**
     * 在目标进程里注册配置广播接收器（进程的 Application 就绪后才注册得上，没就绪下次判定再试）。
     * 系统进程读不到 /data/local/tmp 时靠这条通道拿白名单与临时放行。
     */
    private fun ensureConfigBus() {
        if (busRegistered) return
        try {
            val app = appContext ?: Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? Context ?: return
            registerBusWithContext(app)
        } catch (_: Throwable) {}
    }

    private fun registerBusWithContext(app: Context) {
        // 检查-后-行动加锁（v2.31）：hook/诊断/主线程并发调用曾可
        // 注册两个接收器，每份配置处理两遍
        synchronized(busLock) { registerBusLocked(app) }
    }

    private fun registerBusLocked(app: Context) {
        if (busRegistered) return
        try {
            appContext = app
            // 小米耳机 app 不落任何文件（用户取消勾选后不留残留）：不读/不写
            // 私有配置缓存、不预热背景，配置每次启动靠拉取+广播拿。
            val noResidue = targetPackage == Targets.EARPHONE || targetPackage == Targets.SETTINGS
            // 先读本应用私有目录里的上次配置缓存（该域自己可读写，不受 /data/local/tmp 的 SELinux 限制）
            if (!noResidue) try {
                val cacheFile = File(app.filesDir, "miconnectfilter.conf")
                if (cacheFile.canRead()) {
                    val cached = FilterConfig.load(cacheFile)
                    // 缓存比已加载文件配置旧时不覆盖（审计修正）：旧版无条件
                    // 覆盖后 pull 回来的同 seq 广播被等值守卫丢弃，卡旧配置
                    if (cached.seq >= config.seq) {
                        busConfig = cached
                        config = cached
                        configSource = "cache"
                    }
                    lastConfigSeq = maxOf(lastConfigSeq, config.seq)
                    lg("config from private cache: enabled=${config.enabled} wl=${config.whitelist.size} bypass_until=${config.bypassUntilMs}")
                }
            } catch (_: Throwable) {}
            if (!noResidue && config.bgMap.isNotEmpty()) prewarmBg(app)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        if (intent == null) return
                        if (intent.getStringExtra("token") != ConfigBus.TOKEN) return
                        // 发送方 UID 校验：只认设置页（模块包）/system/root（su 跑 am 的冗余通道），
                        // 防任意应用伪造配置广播关拦截、清空白名单（token 是公开的）
                        val senderCtx = ctx ?: appContext
                        if (senderCtx != null &&
                            !SenderGuard.broadcastSenderOk(senderCtx, this, listOf(ConfigBus.MODULE_PACKAGE))
                        ) {
                            lg("config broadcast rejected: sender uid not allowed")
                            return
                        }
                        val cfg = FilterConfig.of(
                            enabled = intent.getBooleanExtra("enabled", true),
                            whitelistCsv = intent.getStringExtra("whitelist") ?: "",
                            bypassUntilMs = intent.getLongExtra("bypass_until", 0L),
                            debug = intent.getBooleanExtra("debug", false),
                            bgMapCsv = intent.getStringExtra("bg_map") ?: "",
                            bgOptsCsv = intent.getStringExtra("bg_opts") ?: "",
                            batterySync = intent.getBooleanExtra("battery_sync", true),
                            battery3Csv = intent.getStringExtra("battery3") ?: "",
                            batteryKeep = intent.getBooleanExtra("battery_keep", true),
                            seq = intent.getLongExtra("seq", 0L),
                            conn3Csv = intent.getStringExtra("conn3") ?: "",
                        )
                        // 序号守卫：广播与 am 两条通道到达顺序不定，迟到的旧配置
                        // 不许覆盖新配置（seq=0 是旧版无序号，照常接受）
                        if (cfg.seq > 0 && cfg.seq <= lastConfigSeq) {
                            // 等值也丢（v2.31）：直发+am 双通道同 seq
                            // 到达两次，旧版照单全收、每份配置处理两遍
                            lg("config broadcast stale seq=${cfg.seq} <= $lastConfigSeq, dropped")
                            return
                        }
                        if (cfg.seq > lastConfigSeq) lastConfigSeq = cfg.seq
                        // battery3 本地优先：进程里的记录是事件驱动实时更新的，设置页
                        // 渲染的却是它落盘里的存货——实证：进程已抓到 (60,65,90) 时，
                        // 设置页 conf 里仍是旧的 (95,95,90)。整表照收会把记录回滚成
                        // 旧值，断联久了只要来一次同步或进程重启，补值就变回旧数。
                        // 本地与收到的不同时以本地为准，并回传一份让设置页落盘愈合。
                        // 但愈合只许在抓电量的 com.xiaomi.bluetooth 进程做：
                        // 其他目标进程手里是旧值，它们回传旧值、蓝牙进程回传新值，
                        // 设置页每次值变就全量重播配置，乒乓成广播风暴，AMS 直接
                        // 杀发送进程（2026-12-12 实证：「蓝牙/设备互联出现异常」，
                        // 队列里积了 6264 条 BATTERY_SYNC）。非蓝牙进程直接接受
                        // 设置页的值，不合并、不回传。
                        var mergedCfg = cfg
                        var bgChanged = false
                        synchronized(configLock) {
                        try {
                            val local3 = config.battery3
                            if (targetPackage == "com.xiaomi.bluetooth" && local3.isNotEmpty()) {
                                val merged = LinkedHashMap(cfg.battery3)
                                val diffMacs = ArrayList<String>()
                                for ((k, v) in local3) {
                                    if (merged[k] != v) {
                                        merged[k] = v
                                        MacUtil.macOfKey(k)?.let { diffMacs.add(it) }
                                    }
                                }
                                if (diffMacs.isNotEmpty()) {
                                    mergedCfg = cfg.copy(battery3 = merged)
                                    lg("battery3 local wins over broadcast for $diffMacs")
                                    for (mac in diffMacs) {
                                        synchronized(lastTripleSent) { lastTripleSent.remove(mac) }
                                        val csvBack = merged[MacUtil.keyOf(mac)] ?: continue
                                        reportTriple(mac, csvBack)
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        // 权威连接态按时间戳合并：本进程（蓝牙进程）刚上报的
                        // 状态可能比广播里这份新，不许被旧广播盖回去
                        mergedCfg = mergedCfg.copy(
                            conn3 = FilterConfig.mergeConn3(config.conn3, mergedCfg.conn3),
                        )
                        // 背景相关配置是否变化（v2.32）：开盖期间 conn3/battery
                        // 更新连发配置，bgMap/bgOpts 没变时不许重贴/预热，
                        // 否则每份配置都起一条贴图重试链抢动画帧
                        bgChanged = config.bgMap != mergedCfg.bgMap ||
                            config.bgOpts != mergedCfg.bgOpts
                        busConfig = mergedCfg
                        config = mergedCfg
                        }
                        configSource = "broadcast"
                        lg("config via broadcast: enabled=${mergedCfg.enabled} wl=${mergedCfg.whitelist.size} bypass_until=${mergedCfg.bypassUntilMs} battery3=${mergedCfg.battery3}")
                        log("CONFIG", null, "via broadcast bypass_until=${cfg.bypassUntilMs} wl=${cfg.whitelist.size}")
                        // 落盘到目标应用私有目录，下次该进程重启直接读缓存，不依赖谁再发广播
                        // （耳机 app 例外：不落文件，取消勾选不留残留）
                        if (targetPackage != Targets.EARPHONE && targetPackage != Targets.SETTINGS) try {
                            val ctx = appContext
                            if (ctx != null) {
                                val rendered = FilterConfig.render(cfg.enabled, cfg.whitelist, cfg.bypassUntilMs, cfg.debug, cfg.bgMap, cfg.bgOpts, cfg.batterySync, mergedCfg.battery3, cfg.batteryKeep, cfg.seq, mergedCfg.conn3)
                                // 主线程同步落盘卡动画帧（v2.32）：合并写单写者
                                scheduleConfWrite(
                                    File(ctx.filesDir, "miconnectfilter.conf"), rendered)
                            }
                        } catch (_: Throwable) {}
                        // 配置刚到时弹窗可能已经显示、当时还没背景配置：对最近的弹窗根补一次贴图。
                        // 背景配置没变时节流 10 秒（v2.32）：conn3 连发配置不许反复
                        // 重贴打断播放；节流到期仍补一次，兜系统重设白底的晚发竞态。
                        if (cfg.bgMap.isNotEmpty()) {
                            val r = lastBgRoot?.get()
                            val c = appContext
                            if (r != null && c != null) {
                                val nowMs = SystemClock.elapsedRealtime()
                                val lastAt = synchronized(lastConfigDecorateAt) {
                                    lastConfigDecorateAt[r]
                                }
                                if (bgChanged || lastAt == null ||
                                    nowMs - lastAt >= 10_000L) {
                                    synchronized(lastConfigDecorateAt) {
                                        lastConfigDecorateAt[r] = nowMs
                                    }
                                    configDecorateTrailing?.let {
                                        configDecorateHandler.removeCallbacks(it)
                                    }
                                    configDecorateTrailing = null
                                    r.post {
                                        try {
                                            decorateRoot(r, lastBgMac, c, lastBgExtraMacs)
                                        } catch (_: Throwable) {}
                                    }
                                } else {
                                    // 节流期内排一次 trailing 补贴（审计修正）：
                                    // 到期补贴兜系统晚发重设白底，新配置到达取消重排
                                    configDecorateTrailing?.let {
                                        configDecorateHandler.removeCallbacks(it)
                                    }
                                    val remain = 10_000L - (nowMs - lastAt)
                                    val rootRef = WeakReference(r)
                                    val trailing = Runnable {
                                        val rr = rootRef.get() ?: return@Runnable
                                        synchronized(lastConfigDecorateAt) {
                                            lastConfigDecorateAt[rr] =
                                                SystemClock.elapsedRealtime()
                                        }
                                        try {
                                            decorateRoot(rr, lastBgMac, c, lastBgExtraMacs)
                                        } catch (_: Throwable) {}
                                    }
                                    configDecorateTrailing = trailing
                                    configDecorateHandler.postDelayed(trailing, remain)
                                }
                            }
                        }
                        maybeCleanupBg()
                        // v2.26：页面前台期间开盖，权威态随配置到达时主动
                        // 重判定——设置详情扫描段已跑完、耳机 app 回调可能
                        // 不触发，不靠这一下就会定格旧显示。
                        if (targetPackage == Targets.SETTINGS) {
                            // v2.27：不再以 settingsDetailForeground 为门——开盖
                            // 弹窗盖住详情页时 onPause 把标志清掉，配置恰在
                            // 这时到达就被挡，弹窗关闭后 onResume 扫描段又
                            // 可能先于权威态到达跑完，页面定格。只要还认得
                            // 详情 Activity 就重扫（暂停中写文本无害，回来
                            // 即见）；认不得也记诊断，区分没触发与判定不补。
                            val act = settingsDetailActivityRef?.get()
                            // v2.29 诊断实锤：config 到达设置进程后无扫描
                            // 无 skip——decorView.post 在窗口未 attach 时
                            // 只进 RunQueue 排队、永不执行（弹窗盖住/插件
                            // 窗口摘除），且 post 返回 Boolean 非 null，
                            // ?: 兜底永远走不到。调度本身走主线程 Handler，
                            // 直接调，不经 decorView.post。
                            lg("settings config-sync act=${act != null} fg=$settingsDetailForeground " +
                                "destroyed=${act?.isDestroyed} attached=${act?.window?.decorView?.isAttachedToWindow}")
                            if (act != null && !act.isDestroyed) {
                                scheduleSettingsDetailActivityScan(act, "config-sync")
                                startSettingsDetailWatchdog(act)
                            } else {
                                // v2.30：Activity 已销毁/重建 ref 失效
                                // （诊断 act=false 后零扫描实锤），改扫
                                // 全部窗口根并拉起看门狗周期重扫，
                                // 关盖→开盖→关盖每轮 config 到达都刷。
                                val handler = android.os.Handler(
                                    android.os.Looper.getMainLooper())
                                handler.post {
                                    val hit = scanSettingsDetailWindows("config-sync")
                                    if (!hit) {
                                        reportSettingsDiag(
                                            "detail:config-sync-skip fg=$settingsDetailForeground no-activity-ref windows-miss")
                                    }
                                }
                                startSettingsDetailWatchdog(null)
                            }
                        }
                        if (targetPackage == "com.milink.service") {
                            // v2.27 融合卡片开盖刷新：卡片前台时开盖，系统
                            // 回调可能不重渲染，权威态随配置到达时主动把
                            // 捕获的卡片电量区按权威态重写（撤「断」换真实）。
                            refreshFusionCardFromAuth()
                        }
                        if (targetPackage == Targets.EARPHONE) {
                            earphoneReapplyFromConfig()
                        }
                        if (bgChanged && targetPackage != Targets.EARPHONE && targetPackage != Targets.SETTINGS && cfg.bgMap.isNotEmpty()) {
                            appContext?.let { prewarmBg(it) }
                        }
                    } catch (_: Throwable) {}
                }
            }
            val filter = IntentFilter(ConfigBus.ACTION)
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, filter)
            }
            busRegistered = true
            lg("config bus registered pkg=$targetPackage source=$configSource")
            log("INIT", null, "pkg=$targetPackage bus=registered source=$configSource")
            // 主动向设置页拉取一次当前配置（覆盖进程晚启动、错过历史广播的情况）
            if (!pullSent) {
                pullSent = true
                sendPullRequest(app)
            }
        } catch (_: Throwable) {}
    }

    private fun sendPullRequest(app: Context) {
        lastPullMs = SystemClock.elapsedRealtime()
        pullCount++
        try {
            val req = Intent(ConfigBus.REQUEST_ACTION).apply {
                setPackage(ConfigBus.MODULE_PACKAGE)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("from", targetPackage)
            }
            app.sendBroadcast(req)
            lg("config pull requested")
        } catch (_: Throwable) {}
    }

    /**
     * 周期性重新拉取（60 秒节流，随判定调用顺带触发，不另起线程）：
     * 进程若错过某次配置广播、或缓存里还是旧开关（如 enabled=false），
     * 最多一分钟就会被设置页的最新配置纠正，不必重启进程。
     */
    private fun maybeRePull() {
        if (!busRegistered) return
        // 已拿到广播配置就不再周期拉取（变更靠广播推送，省电）；只有私有缓存
        // 或还没配置的进程继续拉——首次 pull 失败/被去重吞掉时靠它自愈，
        // 旧版 busConfig 非空就停，缓存是旧开关时永远纠正不过来。
        if (configSource == "broadcast" || configSource == "file-newer") return
        // 一直拿不到配置的进程最多拉 12 次（约 12 分钟）就停，
        // 别每分钟唤醒一次设置页进程没完没了（省电）
        if (pullCount >= 12) return
        val app = appContext ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPullMs > 60_000) sendPullRequest(app)
    }

    /** Application.onCreate 是进程里最早能拿到可靠 Context 的点，在这里注册广播并拉配置。 */
    private fun hookApplicationOnCreate(cl: ClassLoader) {
        hookAll(cl, "android.app.Application",
            { m -> m.name == "onCreate" && m.parameterTypes.isEmpty() },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val r = chain.proceed(chain.args.toTypedArray())
                        try {
                            (chain.thisObject as? Context)?.let { registerBusWithContext(it) }
                        } catch (_: Throwable) {}
                        return r
                    }
                }
            })
    }

    @Volatile private var lastDecideRefreshMs = 0L

    private fun decide(probe: Probe, site: String): Decision =
        decideInternal(probe, site, source = false).first

    /** 源头层判定（广播/扫描/fastconnect 触发）：只拦能确认的陌生耳机，见 FilterCore。 */
    private fun decideSource(probe: Probe, site: String): Pair<Decision, String> =
        decideInternal(probe, site, source = true)

    private fun decideInternal(probe: Probe, site: String, source: Boolean): Pair<Decision, String> {
        // 配置靠广播推送即时更新；判定路径里的 refresh 只是兜底愈合，5 秒节流，
        // 避免蓝牙广播密集时每个广播都跑一遍配置读取（省电）。
        val nowRt = SystemClock.elapsedRealtime()
        if (nowRt - lastDecideRefreshMs > 5_000) {
            lastDecideRefreshMs = nowRt
            refreshConfig()
        }
        remember(probe)
        val (d, reason) = if (source) {
            FilterCore.decideSourceWithReason(config, probe, System.currentTimeMillis())
        } else {
            FilterCore.decideWithReason(config, probe, System.currentTimeMillis())
        }
        // 弹窗事件全量采集（带设备信息的才记）：进程/入口/设备/判定/原因/当时配置，
        // 同一条 5 秒去重。排查时看导出的 logcat 即可，不用猜。
        val hasDevice = probe.mac != null || probe.deviceName != null || probe.xiaomiEarbud
        if (hasDevice && config.debug) {
            val key = "$site|${probe.mac}|${probe.deviceName}|$d"
            val now = System.currentTimeMillis()
            val last = lastEvent[key] ?: 0L
            // BLOCK 不节流：拦截是排查关键证据，节流会把误拦记录吞掉
            // （广播层误拦自家弹窗时诊断里什么都看不到就是这么来的）
            if (d == Decision.BLOCK || now - last > 5000) {
                lastEvent[key] = now
                lg(
                    "EVT pkg=$targetPackage src=$configSource site=$site decision=$d reason=$reason " +
                        "mac=${probe.mac} allMacs=${probe.allMacs} cand=${probe.macCandidates} " +
                        "name=${probe.deviceName} bonded=${probe.bonded} xiaomi=${probe.xiaomiEarbud} " +
                        "popup=${probe.popupContext} cfg(enabled=${config.enabled}," +
                        "wl=${config.whitelist.size},bypass_until=${config.bypassUntilMs})",
                )
                log("EVT-$d", probe, "site=$site reason=$reason src=$configSource")
            }
        }
        return d to reason
    }

    /** 诊断日志总闸：关着时模块零输出——logcat 与日志文件都不写（用户要求）。 */
    private fun lg(msg: String) {
        if (config.debug) Log.i(TAG, msg)
    }

    private fun lge(msg: String, t: Throwable?) {
        if (config.debug) Log.e(TAG, msg, t)
    }

    /** 尽力写一份决策日志供设置页查看；写不了就只走 Logcat/LSPosed 日志，不影响判定。 */
    private fun log(decision: String, probe: Probe?, extra: String) {
        if (!config.debug) return
        try {
            val line = "${System.currentTimeMillis()} $decision mac=${probe?.mac ?: "-"} " +
                "name=${probe?.deviceName ?: "-"} $extra\n"
            LOG_FILE.appendText(line)
            // 简单防膨胀：超过 128KB 截断重写尾部
            if (LOG_FILE.length() > 128 * 1024) {
                val tail = LOG_FILE.readText().takeLast(64 * 1024)
                LOG_FILE.writeText(tail)
            }
        } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ helpers

    /** hook 某类的全部匹配方法，返回实际装上的个数（类找不到/枚举抛错返回 0）。
     *  declaredMethods 本身也在 try 里：一处抛错不许整串全不装。 */
    @Volatile private var hookInstallTotal = 0

    private fun hookAll(cl: ClassLoader, className: String, methodFilter: (Method) -> Boolean,
                        hooker: (Method) -> XposedInterface.Hooker): Int {
        val cls = try { Class.forName(className, false, cl) } catch (_: Throwable) { return 0 }
        val methods = try { cls.declaredMethods } catch (_: Throwable) { return 0 }
        var installed = 0
        for (m in methods) {
            try {
                if (methodFilter(m)) {
                    hook(m).intercept(hooker(m))
                    installed++
                    hookInstallTotal++
                }
            } catch (_: Throwable) {}
        }
        return installed
    }

    private fun intentArg(args: List<Any?>): Intent? =
        args.firstOrNull { it is Intent } as? Intent

    // ------------------------------------------------------------ 三值电量：保住小米自己的缓存
    //
    // 蓝牙扩展的耳机服务把左/右/盒三值缓存在 DeviceIdCached 的
    // BATTERY_LEVEL_CACHED_CONFIG<MAC> 里（写入点 FragmentHandler.saveLastBattery），
    // 耳机 app、通知、离线查找都读它；但设备断开 MMA 连接时服务会以 clear=true
    // 调 saveLastBattery 把缓存删掉，断联后电量消失就是这么来的。这里只拦白名单
    // 设备的清除调用，写入原样放行：不轮询、不自存、零额外功耗。
    // 受 config.batterySync 控制，关了不拦（系统恢复原样删除）。

    /** 设备当前是否处于连接态。v2.12 真机实证：单靠隐藏 API
     *  BluetoothAdapter.getConnectionState(BluetoothDevice) 在设置进程
     *  恒拿不到值（frameworkConn=null、connSrc=unknown，全断联不补），
     *  改多策略逐个试、任一拿到结论即返回，诊断带来源与失败原因：
     *  ① BluetoothDevice.isConnected 隐藏 API 反射（设备级）
     *  ② BluetoothAdapter.getConnectionState(dev) 隐藏 API（设备级）
     *  ③ BluetoothManager.getConnectedDevices(profile) 公开 API 逐
     *     profile 查名单（在名单=true；各 profile 名单都拿到且不在=false）
     *  ④ adapter.getProfileConnectionState 全 profile 断开=false（适配器级
     *     只能证伪，不能证实是这台）
     *  连接中/断开中算未知（防连接瞬间误补误标）。 */
    private fun deviceConnectedDetail(dev: BluetoothDevice?): Pair<Boolean?, String> {
        if (dev == null) return null to "no-device"
        val fails = ArrayList<String>()
        // ① 设备级隐藏 API
        try {
            val m = dev.javaClass.getMethod("isConnected")
            (m.invoke(dev) as? Boolean)?.let { return it to "framework-device" }
            fails.add("isConnected-null")
        } catch (t: Throwable) { fails.add("isConnected:${t.javaClass.simpleName}") }
        val ctx = appContext
        val mgr = try {
            ctx?.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        } catch (_: Throwable) { null }
        val adapter = try { mgr?.adapter } catch (_: Throwable) { null }
        if (mgr == null || adapter == null) return null to "unknown:no-adapter ${fails.joinToString(",")}"
        // ② 适配器设备级隐藏 API
        try {
            val m = adapter.javaClass.getMethod("getConnectionState", BluetoothDevice::class.java)
            val state = m.invoke(adapter, dev) as? Int
            when (state) {
                2 -> return true to "framework-adapter"
                0 -> return false to "framework-adapter"
                null -> fails.add("adapterState-null")
                else -> return null to "unknown:adapterState=$state"
            }
        } catch (t: Throwable) { fails.add("adapterState:${t.javaClass.simpleName}") }
        // ③ 公开 API 逐 profile 已连接名单
        val mac = try { dev.address } catch (_: Throwable) { null }
        val profiles = intArrayOf(1, 2, 4, 5, 6, 7, 9, 21, 22) // HEADSET/A2DP/HID/PAN/PBAP/GATT/MAP/HEARING_AID/LE_AUDIO
        var listsOk = 0
        for (profile in profiles) {
            try {
                val list = mgr.getConnectedDevices(profile) ?: continue
                listsOk++
                if (mac != null && list.any { try { it.address == mac } catch (_: Throwable) { false } }) {
                    return true to "profile-list:$profile"
                }
            } catch (t: Throwable) { fails.add("profileList$profile:${t.javaClass.simpleName}") }
        }
        if (listsOk > 0 && mac != null) return false to "profile-list-absent"
        // ④ 全 profile 断开证伪
        try {
            var sawState = false
            var anyActive = false
            for (profile in profiles) {
                val st = adapter.getProfileConnectionState(profile)
                sawState = true
                if (st != 0) { anyActive = true; break }
            }
            if (sawState && !anyActive) return false to "profile-all-disconnected"
        } catch (t: Throwable) { fails.add("profileState:${t.javaClass.simpleName}") }
        return null to "unknown:${fails.joinToString(",")}"
    }

    private fun deviceConnected(dev: BluetoothDevice?): Boolean? =
        deviceConnectedDetail(dev).first

    private fun hookSaveLastBattery(cl: ClassLoader) {
        hookAll(cl, "com.android.bluetooth.ble.app.headset.FragmentHandler",
            { m -> m.name == "saveLastBattery" && m.parameterTypes.size == 3 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            if (config.batterySync && chain.args.getOrNull(2) != true) {
                                val devW = chain.args.getOrNull(1) as? BluetoothDevice
                                val macW = try { devW?.address } catch (_: Throwable) { null }
                                val normW = MacUtil.normalize(macW)
                                val strW = chain.args.getOrNull(0) as? String
                                if (normW != null && strW != null && config.whitelist.contains(normW)) {
                                    lg("batt write raw $normW str=$strW")
                                    // 断联后不再收缓存写入：设备已断开时系统还会零星写缓存
                                    // （盒子给耳机供电后盒电量下降、待机自耗等），收了就会把
                                    // 断开瞬间定格的值慢慢拖低。只在连接中、开盖窗口内，
                                    // 或卡上还有有效位（单耳在外）时才收，再过冻结表。
                                    val seenW = lastSeenTriple[normW]
                                    val seenAnyValid = seenW != null && (0..2).any { slotVal(seenW[it]) != null }
                                    val inOpenW = (openSessionUntil[normW] ?: 0L) > SystemClock.elapsedRealtime()
                                    if (deviceConnected(devW) == false && !inOpenW && !seenAnyValid) {
                                        lg("batt write skipped disconnected $normW str=$strW")
                                    } else {
                                        val rawW = strW.split(',').map { it.trim().toIntOrNull() }
                                        if (rawW.size == 3 && rawW.all { it != null }) reportConnState(normW, IntArray(3) { rawW[it]!! })
                                        val numsW = rawW.map { it?.takeIf { v -> v in 0..255 }?.and(0x7F) }
                                        if (numsW.size == 3 && numsW.all { it != null && it in 0..100 }) {
                                            val csvW = frozenCsv(normW, numsW.map { it!! })
                                            if (csvW != null) reportTriple(normW, csvW)
                                            else lg("batt write frozen $normW raw=$strW")
                                        } else {
                                            reportTriple(normW, strW)
                                        }
                                    }
                                }
                            }
                            if (config.batterySync && chain.args.getOrNull(2) == true) {
                                val dev = chain.args.getOrNull(1) as? BluetoothDevice
                                val mac = try { dev?.address } catch (_: Throwable) { null }
                                val norm = MacUtil.normalize(mac)
                                if (norm != null && config.whitelist.contains(norm)) {
                                    // 整机断开是 seen 会话边界（v2.33）：无论 keep
                                    // 开关都上报全断联，下一轮连接才重置 seen。
                                    // 旧版只在 keep 开时上报，keep 关的用户全断联
                                    // 事件被吞，下一轮单耳连接继承上一轮 seen=7，
                                    // 没连的部位全补「断」（诊断实证 keep=false）。
                                    reportConnState(norm, intArrayOf(255, 255, 255))
                                    if (BatteryKeepGate.vetoCacheClear(
                                            config.batterySync, config.batteryKeep)) {
                                        lg("battery cache clear vetoed for $norm")
                                        // 整机断开瞬间：把卡上最后显示的三值存下来（比缓存新）
                                        snapshotTriple(norm, null, lastSeenTriple[norm])
                                        frozenMask(norm).set(0b111)
                                        reportDisconnect(norm)
                                        return null
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }

    // ------------------------------------------------------------ 断开瞬间抓三值
    //
    // 连接期间的实时电量（MMA 上报）只喂通知卡、不写 DeviceIdCached 缓存，
    // 所以缓存里的三值会停在连接初期，戴着耗掉的电跟不上。卡上最后显示的
    // 三值才是实时的，但系统自己的那份存货（headset.n 的静态表）在断开
    // 清理时会被它自己删掉（n.d -> m 移除条目），等缓存清除被拦下时去读
    // 已经空了——v1.87 就栽在这。所以模块在内存里自留一份卡上刚显示的
    // 三值（只在内存，不落盘、不广播、不耗电），只在断开事件把它存下来：
    // 某只耳机刚回盒（卡重发时该位由有效变失效）或整机断开（清除被拦下时）。

    // 以下三张表被缓存写入/卡片/快照等 hook 在不同线程并发读写，必须用并发表
    private val lastSeenTriple = ConcurrentHashMap<String, IntArray>()

    /** 开盖窗口（毫秒，elapsedRealtime）：某位耳机/盒从断开变回连接（开盖）
     *  时开窗 30 秒，窗口内卡重发的新值才并入记录；平时佩戴不抓。 */
    private val openSessionUntil = ConcurrentHashMap<String, Long>()

    /** 已断开的位（左/右/盒）冻结：断开瞬间的值定格，之后系统缓存里
     *  再写入的新值（比如回盒耳机在盒里充电、电量涨了）不许覆盖，
     *  否则断联很久后显示的就不是断开时的电量了。该位重新连上才解冻。 */
    /** 冻结位掩码（bit i = 第 i 位冻结，槽序左/右/盒）：AtomicInteger 保证
     *  跨线程元素级可见性，旧版 BooleanArray 元素写没有可见性保证。 */
    private val frozenSlots = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /** 融合中心最近一次补值（设备互联进程内）：视图层据此给补的槽缀「断」。
     *  l/r/b 是补值后卡片最终显示的三值，filledMask 记哪几槽是补的
     *  （bit0=盒 bit1=左 bit2=右，与 FusionBatteryFill 一致）。
     *  只记最近一份、5 秒有效；数值对不上或过期就不标，宁可漏标不误标。 */
    private data class FusionSub(
        val mac: String, val l: Int, val r: Int, val b: Int,
        val filledMask: Int, val atMs: Long,
    )
    @Volatile private var fusionSub: FusionSub? = null

    /** 最近融合卡片三值视图+设备（弱引用，v2.27）：卡片前台期间开盖，
     *  系统回调可能不重渲染、补的「断」定格；权威态随配置广播到达时
     *  直接按权威态重写电量区文本，撤「断」换真实值。 */
    @Volatile private var fusionCardViewRef: WeakReference<View>? = null
    @Volatile private var fusionCardMac: String? = null

    /** 融合本地六元表上一轮真实掩码+最近一份（v2.34 关盖跃迁判定）：
     *  本地全真实→部分连接是关盖本地证据，权威态滞后全真实时不许
     *  定格充电；config-sync 重写也据此写「断」而非旧真实值。 */
    private val fusionPrevLocalMask = ConcurrentHashMap<String, Int>()
    private val fusionLastLocalSix = ConcurrentHashMap<String, List<Int>>()
    private val fusionLocalClosed = ConcurrentHashMap.newKeySet<String>()

    /** 配置到达时融合卡片重判定（milink 进程）：权威态新鲜才动，
     *  真实槽写「N%」、断开且见过的槽写保住值「N%断」、没见过写「-」。
     *  控件按 id 找（与标记同款 id 名），找不到只记诊断不乱写。 */
    private fun refreshFusionCardFromAuth() {
        try {
            if (!config.batterySync) return
            val view = fusionCardViewRef?.get() ?: run {
                reportFusionDiag("auth-refresh-skip no-view"); return
            }
            val mac = fusionCardMac ?: run {
                reportFusionDiag("auth-refresh-skip no-mac"); return
            }
            if (!config.whitelist.contains(mac)) return
            val auth = config.conn3For(mac) ?: run {
                reportFusionDiag("auth-refresh-skip no-auth:$mac"); return
            }
            val nowMs = System.currentTimeMillis()
            if (!ConnAuthority.fresh(auth, nowMs)) {
                reportFusionDiag("auth-refresh-skip stale:$mac"); return
            }
            // 关盖本地证据优先（v2.34）：本地已跃迁部分连接、权威态
            // 还滞后全真实时，按本地六元表重写（缺位补「断」、藏充电
            // 图标），不许旧权威值把卡片定格全真实充电。权威态变
            // 部分/全断联到达后清除标记走正常路径。
            val localClosed = mac in fusionLocalClosed && auth.allReal
            if (!auth.allReal) fusionLocalClosed.remove(mac)
            val localSix = if (localClosed) fusionLastLocalSix[mac] else null
            val kept = parseTripleCsv(config.battery3For(mac))
            val seen = ConnAuthority.seenMask(auth, nowMs)
            // 槽序 [左,右,盒] 对 id 名与 seen bit（左2/右4/盒1）
            // localSix 六元表序 [盒,左,右,盒充,左充,右充]，槽序左/右/盒取 1/2/0
            val slots = if (localSix != null) listOf(
                Triple(localSix.getOrNull(1) ?: -1, kept?.first, FusionBatteryFill.SLOT_LEFT),
                Triple(localSix.getOrNull(2) ?: -1, kept?.second, FusionBatteryFill.SLOT_RIGHT),
                Triple(localSix.getOrNull(0) ?: -1, kept?.third, FusionBatteryFill.SLOT_BOX),
            ) else listOf(
                Triple(auth.left, kept?.first, FusionBatteryFill.SLOT_LEFT),
                Triple(auth.right, kept?.second, FusionBatteryFill.SLOT_RIGHT),
                Triple(auth.box, kept?.third, FusionBatteryFill.SLOT_BOX),
            )
            val localCharge = if (localSix != null) listOf(
                localSix.getOrElse(4) { 0 }, localSix.getOrElse(5) { 0 },
                localSix.getOrElse(3) { 0 }) else null
            val idNames = listOf(
                "left_ear_battery_text", "right_ear_battery_text", "case_battery_text")
            // 充电图标是独立 ImageView（MLHeadsetBatteryView 实证
            // left/right/case_charging_icon，visibility 由 isCharging
            // 参数定）。v2.27 只重写文本，上一轮补值渲染把图标藏掉
            // 后开盖刷新不恢复——充电表示消失（v2.30 截图实证）。
            val iconNames = listOf(
                "left_ear_charging_icon", "right_ear_charging_icon", "case_charging_icon")
            val res = view.context.resources
            val pkg = view.context.packageName
            var changed = 0
            // 不经 view.post（v2.34）：卡片窗口未 attach 时只进
            // RunQueue 排队永不执行（设置页 v2.29 同款实锤），
            // 关盖配置到达时控制中心/弹窗盖住卡片就定格。主线程
            // Handler 直接调度，写已摘除视图文本也无害、回来即见。
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    for ((idx, name) in idNames.withIndex()) {
                        val id = res.getIdentifier(name, "id", pkg)
                        if (id == 0) continue
                        val tv = view.findViewById<TextView>(id) ?: continue
                        val (authVal, keptVal, bit) = slots[idx]
                        val target = when {
                            authVal in 0..100 -> "$authVal%"
                            keptVal != null && keptVal in 0..100 &&
                                seen and bit != 0 &&
                                // 全断联 keep 关不显示（与补值判定一致）；
                                // 部分连接缺位照补不受 keep 挡
                                (auth.anyReal || config.batteryKeep) ->
                                "$keptVal%断"
                            else -> "-"
                        }
                        if (tv.text?.toString() != target) {
                            tv.text = target
                            changed++
                        }
                        // 真实槽按权威充电掩码显图标，补值/「-」槽不
                        // 伪造充电、藏图标
                        val iconId = res.getIdentifier(iconNames[idx], "id", pkg)
                        if (iconId != 0) {
                            val icon = view.findViewById<View>(iconId)
                            // 真实槽充电取或（v2.35）：localClosed 只
                            // 影响缺位槽，真实槽本地/权威任一说充电
                            // 就显图标；补值/「-」槽 authVal 无效藏。
                            val want = if (authVal in 0..100 &&
                                (localCharge?.get(idx) == 1 ||
                                    auth.chargeMask and bit != 0)
                            ) View.VISIBLE else View.GONE
                            if (icon != null && icon.visibility != want) {
                                icon.visibility = want
                                changed++
                            }
                        }
                    }
                    if (auth.allReal && !localClosed && fusionSub?.mac == mac) fusionSub = null
                    reportFusionDiag(
                        "auth-refresh:$mac auth=l${auth.left}r${auth.right}b${auth.box} " +
                            "seen=$seen changed=$changed localClosed=$localClosed via=config-sync")
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun frozenMask(mac: String): java.util.concurrent.atomic.AtomicInteger {
        frozenSlots[mac]?.let { return it }
        val fresh = java.util.concurrent.atomic.AtomicInteger(0)
        // putIfAbsent 保证并发首访拿到的是同一份掩码，不会各改各的丢冻结位
        return frozenSlots.putIfAbsent(mac, fresh) ?: fresh
    }

    private fun setFrozen(mask: java.util.concurrent.atomic.AtomicInteger, i: Int, on: Boolean) {
        while (true) {
            val cur = mask.get()
            val next = if (on) cur or (1 shl i) else cur and (1 shl i).inv()
            if (cur == next || mask.compareAndSet(cur, next)) return
        }
    }

    /** 缓存写入进记录前过一遍冻结表：冻结的位用记录里的旧值顶替；
     *  顶替后与记录完全一致（没有未冻结的位变化）就返回 null 不写。 */
    private fun frozenCsv(mac: String, nums: List<Int>): String? {
        val mask = frozenSlots[mac]?.get() ?: return nums.joinToString(",")
        if (mask == 0) return nums.joinToString(",")
        val base = parseTripleCsv(config.battery3For(mac)) ?: readCachedTriple(mac)
            ?: return nums.joinToString(",")
        val baseArr = intArrayOf(base.first, base.second, base.third)
        val out = IntArray(3) { i -> if (mask and (1 shl i) != 0) baseArr[i] else nums[i] }
        val csv = out.joinToString(",")
        return if (csv == baseArr.joinToString(",")) null else csv
    }

    private fun slotVal(v: Int): Int? {
        if (v !in 0..255 || v == 255) return null
        val m = v and 0x7F
        return if (m in 0..100) m else null
    }

    /** 断开瞬间并三值：fresh 有效的位用 fresh，其次用断开前最后显示的 stash，
     *  都没有的位保留已有记录；有一位无从得知就不写半截三值。 */
    private fun snapshotTriple(mac: String, fresh: IntArray?, stash: IntArray?) {
        if (!config.batterySync) return
        val base = parseTripleCsv(config.battery3For(mac)) ?: readCachedTriple(mac)
        val baseArr = base?.let { intArrayOf(it.first, it.second, it.third) }
        val out = IntArray(3)
        for (i in 0..2) {
            val v = (if (fresh != null) slotVal(fresh[i]) else null)
                ?: (if (stash != null) slotVal(stash[i]) else null)
                ?: baseArr?.get(i)
            if (v == null) return
            out[i] = v
        }
        lg("batt snapshot $mac fresh=${fresh?.joinToString(",")} seen=${stash?.joinToString(",")} -> ${out.joinToString(",")}")
        reportTriple(mac, out.joinToString(","))
    }

    /** 卡重发带来的三值里，凡是有效、且与现有记录不同的位，按位并入记录。
     *  场景：一只耳机戴着，另一只在盒里充电，开盖连上时盒和盒中耳机的新电量
     *  会随卡重发被看见——不并入的话，关盖后补值又变回开盖前的旧值。
     *  只在耳机自己上报、且值真的变了时才写（reportTriple 内部去重），不轮询。 */
    private fun mergeValidSlots(mac: String, arr: IntArray) {
        val base = parseTripleCsv(config.battery3For(mac)) ?: readCachedTriple(mac)
        if (base == null) {
            val a = slotVal(arr[0]); val b = slotVal(arr[1]); val c = slotVal(arr[2])
            if (a != null && b != null && c != null) reportTriple(mac, "$a,$b,$c")
            return
        }
        val baseArr = intArrayOf(base.first, base.second, base.third)
        val out = IntArray(3)
        var changed = false
        for (i in 0..2) {
            val v = slotVal(arr[i])
            val frozen = (frozenSlots[mac]?.get() ?: 0) and (1 shl i) != 0
            if (v != null && !frozen && v != baseArr[i]) { out[i] = v; changed = true } else out[i] = baseArr[i]
        }
        if (changed) reportTriple(mac, out.joinToString(","))
    }

    /** 通知卡每次重发都经过 n.a(..., iArr, ...)：内存里留一份刚显示的三值，
     *  只在一只耳机的值由有效变失效（刚回盒）这一刻把断开前的三值存下来。 */
    private fun hookCardPoster(cl: ClassLoader) {
        hookAll(cl, "com.android.bluetooth.ble.app.headset.n",
            { m -> m.name == "a" && m.parameterTypes.size == 5 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            if (config.batterySync) {
                                val dev = chain.args.getOrNull(1) as? BluetoothDevice
                                val norm = MacUtil.normalize(try { dev?.address } catch (_: Throwable) { null })
                                val incoming = chain.args.getOrNull(2) as? IntArray
                                if (dev != null && norm != null && incoming != null && incoming.size == 3 &&
                                    config.whitelist.contains(norm)) {
                                    val prev = lastSeenTriple[norm]
                                    lg("card post $norm in=${incoming.joinToString(",")} prev=${prev?.joinToString(",")}")
                                    val nowMs = SystemClock.elapsedRealtime()
                                    val mask = frozenMask(norm)
                                    var returned = prev == null &&
                                        slotVal(incoming[0]) != null && slotVal(incoming[1]) != null && slotVal(incoming[2]) != null
                                    var dropped = false
                                    val droppedSlots = BooleanArray(3)
                                    if (prev == null) {
                                        // 进程刚起来时先按当前帖定冻结表：帖里缺的位就是已断开的位
                                        var bits = 0
                                        for (i in 0..2) if (slotVal(incoming[i]) == null) bits = bits or (1 shl i)
                                        mask.set(bits)
                                    } else {
                                        for (i in 0..2) {
                                            if (slotVal(prev[i]) == null && slotVal(incoming[i]) != null) {
                                                returned = true
                                                setFrozen(mask, i, false) // 重新连上，解冻
                                            }
                                            if (slotVal(prev[i]) != null && slotVal(incoming[i]) == null) {
                                                dropped = true
                                                droppedSlots[i] = true
                                            }
                                        }
                                    }
                                    if (returned) openSessionUntil[norm] = nowMs + 30_000
                                    if (dropped) {
                                        // 关盖定格：把开盖期间最后看到的三值存下来，掉的位随即冻结
                                        snapshotTriple(norm, incoming, prev)
                                        for (i in 0..2) if (droppedSlots[i]) setFrozen(mask, i, true)
                                        openSessionUntil.remove(norm)
                                    } else if ((openSessionUntil[norm] ?: 0L) > nowMs) {
                                        // 只在开盖窗口内更新记录，平时佩戴不抓
                                        mergeValidSlots(norm, incoming)
                                    }
                                    lastSeenTriple[norm] = incoming.copyOf()
                                    // 卡帖三值已抹 bit7，充电未知：保留缓存
                                    // 写入刚上报的充电掩码，别擦成 0（v2.35）
                                    reportConnState(norm, incoming, chargeKnown = false)
                                }
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }

    private val lastTripleSent = HashMap<String, String>()

    /** 电量回传限速闸门：同设备两次 BATTERY_SYNC 至少间隔 5 秒，窗口内只留最新值排队补发。
     *  2026-12-12 广播风暴的第二重保险（第一重是愈合只在蓝牙进程做）。 */
    private val batteryBcGate = BatteryBcGate(5_000L)
    private val batteryBcFlushing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 真正发一条 BATTERY_SYNC 广播（限速判定在闸门里做完）。 */
    private fun sendBatteryBc(mac: String, csv: String?, disc: Boolean, connCsv: String? = null) {
        try {
            val app = appContext ?: return
            val intent = Intent(ConfigBus.BATTERY_ACTION).apply {
                setPackage(ConfigBus.MODULE_PACKAGE)
                setComponent(android.content.ComponentName(ConfigBus.MODULE_PACKAGE, "io.github.wang2035.miconnectfilter.BatterySyncReceiver"))
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("mac", mac)
                if (csv != null) putExtra("triple", csv)
                if (disc) putExtra("disc", true)
                if (connCsv != null) putExtra("conn3", connCsv)
            }
            app.sendBroadcast(intent)
            lg("battery bc sent $mac csv=$csv disc=$disc conn3=$connCsv")
        } catch (_: Throwable) {}
    }

    /** 排队项补发线程：有排队才起，排空自停；不常驻、不轮询业务。 */
    private fun ensureBatteryBcFlush() {
        if (!batteryBcFlushing.compareAndSet(false, true)) return
        Thread {
            try {
                while (batteryBcGate.hasPending()) {
                    Thread.sleep(1_000L)
                    for (item in batteryBcGate.drain(System.currentTimeMillis())) {
                        sendBatteryBc(item.mac, item.csv, item.disc, item.conn)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                batteryBcFlushing.set(false)
                // 关门瞬间新排进来的别丢：再看一眼，有就重启一轮
                if (batteryBcGate.hasPending()) ensureBatteryBcFlush()
            }
        }.apply { isDaemon = true; name = "mcf-battery-bc" }.start()
    }

    private val lastConnSent = HashMap<String, Pair<String, Long>>()

    /**
     * 权威连接态上报（v2.14，蓝牙进程）：卡帖/缓存写入的原始三值
     * （255=该部位断开）即各槽真实/无效的权威证据。设置/融合/耳机
     * 只看自己数据会把右耳连着误判全断联；状态经设置页随配置广播
     * 下发，三处判定部分连接优先用它。事件驱动上报（卡帖/写入/断开
     * 事件），同值去重、最小间隔 2 秒防刷，60 秒没发过允许刷新时间戳
     * 防新鲜度过期。本地 config 同步更新，不等广播回来。
     */
    private fun reportConnState(
        mac: String, rawLrb: IntArray, chargeKnown: Boolean = true,
    ) {
        try {
            if (!config.batterySync || rawLrb.size != 3) return
            val slots = IntArray(3) { i -> slotVal(rawLrb[i]) ?: -1 }
            val csv = slots.joinToString(",")
            val now = System.currentTimeMillis()
            // 本轮会话 seen 累积（v2.22）：以本地 config 里上一状态为据
            // （上报时同步更新本地，不等广播回来）；真实槽掩码 bit0=盒
            // bit1=左 bit2=右，slots 序为左/右/盒
            val realMask = (if (slots[2] in 0..100) 1 else 0) or
                (if (slots[0] in 0..100) 2 else 0) or
                (if (slots[1] in 0..100) 4 else 0)
            // 充电掩码（v2.30）：原始值 bit7=充电，只认真实槽；
            // slots 序左/右/盒，掩码 bit0=盒 bit1=左 bit2=右
            val reportedCharge = (if (slots[2] in 0..100 && rawLrb[2] and 0x80 != 0) 1 else 0) or
                (if (slots[0] in 0..100 && rawLrb[0] and 0x80 != 0) 2 else 0) or
                (if (slots[1] in 0..100 && rawLrb[1] and 0x80 != 0) 4 else 0)
            val prevConn = config.conn3For(mac)
            // 卡帖源充电未知保留上一掩码（v2.35，见 nextChargeMask）
            val chargeMask = ConnAuthority.nextChargeMask(
                prevConn, realMask, reportedCharge, chargeKnown)
            val seen = ConnAuthority.nextSeen(prevConn, realMask, processStartMs)
            val dedupeKey = "$csv|$seen|$chargeMask"
            synchronized(lastConnSent) {
                val prev = lastConnSent[mac]
                if (prev != null && prev.first == dedupeKey && now - prev.second < 60_000L) return
                lastConnSent[mac] = dedupeKey to now
            }
            val connCsv = "$csv,$now,$seen,$chargeMask"
            val key = MacUtil.keyOf(mac)
            if (key != null) synchronized(configLock) {
                val next = LinkedHashMap(config.conn3)
                next[key] = connCsv
                config = config.copy(conn3 = next)
                busConfig?.let { bc -> busConfig = bc.copy(conn3 = next) }
            }
            // v2.25 入闸门：与 triple/disc 同批限速，卡帖连发不再直发刷广播
            val toSend = batteryBcGate.offerConn(mac, connCsv, now)
            if (toSend != null) {
                sendBatteryBc(mac, null, false, toSend)
                lg("conn state report $mac $connCsv")
            } else {
                ensureBatteryBcFlush()
                lg("conn state queued (rate limit) $mac $connCsv")
            }
        } catch (_: Throwable) {}
    }

    /** 断联信号（扩展进程拦下缓存清除时发出）：设置页收到后强制同步一轮，
     *  蓝牙栈进程据此检查框架存电表、被清掉就重写，治断开清理绕过拦截的情况。 */
    private fun reportDisconnect(mac: String) {
        if (batteryBcGate.offerDisc(mac, System.currentTimeMillis())) {
            sendBatteryBc(mac, null, true)
            lg("battery disconnect reported $mac")
        } else {
            ensureBatteryBcFlush()
            lg("battery disconnect queued (rate limit) $mac")
        }
    }

    /** 耳机服务写入缓存的三值回传设置页落盘，再经配置通道同步到蓝牙栈进程写进框架。 */
    private fun reportTriple(mac: String?, tripleCsv: String) {
        if (!config.batterySync) return
        val norm = MacUtil.normalize(mac) ?: return
        val nums = tripleCsv.split(',').map { it.trim().toIntOrNull()?.takeIf { v -> v in 0..255 }?.and(0x7F) }
        if (nums.size != 3 || nums.any { it == null || it !in 0..100 }) {
            lg("battery3 reject $norm raw=$tripleCsv")
            return
        }
        val csv = nums.joinToString(",") { it.toString() }
        // 先把本地配置同步到最新值，再谈广播去重：配置广播会把本进程的
        // battery3 整表覆盖成设置页渲染时的旧记录，只靠去重判断会让本地
        // 永远卡在旧值上（2026-11-23 日志实证：快照算出 (60,65,90)，
        // reportTriple 却因 lastTripleSent 已有此值直接返回，补值用了 (95,95,90)）。
        val key = MacUtil.keyOf(norm)
        val localHas = try { key != null && config.battery3[key] == csv } catch (_: Throwable) { false }
        if (key != null && !localHas) {
            try {
              synchronized(configLock) {
                val next = LinkedHashMap(config.battery3)
                next[key] = csv
                config = config.copy(battery3 = next)
                // busConfig 同步更新：refreshConfig 会周期性把 config 刷回 busConfig，
                // 只更新 config 的话新三值在下一轮配置广播到达前会被旧值盖回去
                busConfig?.let { bc ->
                    if (bc.battery3[key] != csv) {
                        val nb = LinkedHashMap(bc.battery3)
                        nb[key] = csv
                        busConfig = bc.copy(battery3 = nb)
                    }
                }
              }
            } catch (_: Throwable) {}
        }
        // 新三值同步落私有缓存：蓝牙进程在配置广播到达前被杀，重启后读到的
        // 还是新值，愈合不会把旧值当本地优先回传（「久断联变 95」残余路径）
        if (key != null && !localHas) persistPrivateCache()
        synchronized(lastTripleSent) {
            // 跳过广播的条件：这份值发过、且本地配置也确实是它。
            // 本地刚被覆盖回旧值时必须重发，让设置页那边也愈合。
            if (lastTripleSent[norm] == csv && localHas) return
            lastTripleSent[norm] = csv
        }
        val toSend = batteryBcGate.offerTriple(norm, csv, System.currentTimeMillis())
        if (toSend != null) {
            sendBatteryBc(norm, toSend, false)
            lg("battery3 report $norm=$csv")
        } else {
            ensureBatteryBcFlush()
            lg("battery3 report queued (rate limit) $norm=$csv")
        }
    }

    /** 把当前内存配置写进本应用私有目录缓存（与广播接收落盘同格式）。 */
    private fun persistPrivateCache() {
        try {
            val ctx = appContext ?: return
            val c = config
            // 与广播落盘共用合并写单写者（审计修正）：旧版同步直写同一
            // 文件，两写者交错可截断成坏 conf、旧值后落盘回滚
            scheduleConfWrite(
                File(ctx.filesDir, "miconnectfilter.conf"),
                FilterConfig.render(
                    c.enabled, c.whitelist, c.bypassUntilMs, c.debug, c.bgMap,
                    c.bgOpts, c.batterySync, c.battery3, c.batteryKeep, c.seq, c.conn3,
                ),
            )
        } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ 标明是断联时电量
    //
    // 框架的存电表只有数值、没有「断联时」标记位，标明只能落在显示层：
    // 1) 断开瞬间的那条提示（灵动岛/焦点通知）：正文后拼上断联时三值；
    // 2) 设置蓝牙详情页（需用户把 com.android.settings 加进作用域）：
    //    MiuiHeadsetBattery 电量区补断开槽，见 hookSettingsBattery。
    // 两处都只改显示文字，不动框架里的数。

    private fun readCachedTriple(mac: String): Triple<Int, Int, Int>? {
        return try {
            val ctx = appContext ?: return null
            val sp = ctx.getSharedPreferences("DeviceIdCached", 4)
            val raw = sp.getString("BATTERY_LEVEL_CACHED_CONFIG" + mac, null) ?: return null
            val parts = raw.split(',').map { it.trim().toIntOrNull()?.takeIf { v -> v in 0..255 }?.and(0x7F) }
            if (parts.size != 3 || parts.any { it == null || it !in 0..100 }) null
            else Triple(parts[0]!!, parts[1]!!, parts[2]!!)
        } catch (_: Throwable) { null }
    }

    /** 取消被拦下的同一刻，把存好的卡原件正文加上「（断联时）」重发一次：
     *  卡是连接时发出的、之后不再更新，不在取消时刻重发就永远没机会标明。 */
    private fun remarkCard(nmObj: Any?, tag: String, id: Int) {
        try {
            val notif = lastCardByTag[tag] ?: run {
                lg("headset card remark skipped: no stash for $tag")
                return
            }
            val extras = notif.extras ?: return
            val cur = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
            // 全部断联：三个值都是断联时电量，逐个值后标明（已标的跳过）
            var nt = Regex("""(\d+%)(?!断)""").replace(cur) { it.groupValues[1] + "断" }
            if (nt == cur) {
                if (cur.contains("断")) return
                nt = cur + "断"
            }
            extras.putCharSequence(Notification.EXTRA_TEXT, nt)
            val nm = nmObj as? android.app.NotificationManager ?: return
            nm.notify(tag, id, notif)
            lg("headset card remarked tag=$tag")
        } catch (e: Throwable) {
            lg("headset card remark failed: $e")
        }
    }

    /** 耳机连接卡（tag=BTHeadset<MAC>）的正文由扩展 headset.n 拼装：没连上的
     *  部分（在仓里的耳、仓本身）一律填「-」。在 notify 出口把正文里的「-」
     *  按顺序（盒、左、右）换成保住的三值；已断开时再加「（断联时）」。
     *  这样单耳在外、双耳在外、全部断开三种状态卡上都是完整三值。 */
    /** 最近一次发出的耳机卡原件（按 tag 存）：断开取消被拦时用它重发一份带标明的。 */
    private val lastCardByTag = ConcurrentHashMap<String, Notification>()
    /** 已重发过带「断」标记的卡 tag：只否决第一次取消（断开清理），
     *  之后用户手动划掉/系统再取消一律放行，不让卡长期赖在通知栏。 */
    private val remarkedCardTags: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private fun hookHeadsetCardText(cl: ClassLoader) {
        hookAll(cl, "android.app.NotificationManager",
            { m -> m.name == "notify" || m.name == "notifyAsUser" || m.name == "notifyAsPackage" },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            if (config.batterySync) {
                                val tag = chain.args.firstOrNull { it is String } as? String
                                val notif = chain.args.firstOrNull { it is Notification } as? Notification
                                if (tag != null && notif != null && tag.startsWith("BTHeadset")) {
                                    val mac = MacUtil.normalize(tag.removePrefix("BTHeadset"))
                                    if (mac != null && config.whitelist.contains(mac)) {
                                        // 模块抓的三值（断开瞬间存的）比缓存新，优先用它
                                        val t3 = parseTripleCsv(config.battery3For(mac))
                                        val t = t3 ?: readCachedTriple(mac)
                                        if (t != null) lg("card fill src=${if (t3 != null) "battery3" else "cache"} $mac t=${t.first},${t.second},${t.third}")
                                        if (t != null) {
                                            val extras = notif.extras
                                            val cur = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                                            if (cur != null) {
                                                // 标明精确到部位：被补的那个值后面直接跟「断」。
                                                // 补值必标，只跟「断联电量显示」开关走；「全断联时保留电量」
                                                // 只管整机断开时留不留卡，不管这里的标。
                                                val authCard = config.conn3For(mac)
                                                val seenCard = ConnAuthority.seenMask(
                                                    authCard, System.currentTimeMillis())
                                                val nt = fillCardText(
                                                    cur, t.first, t.second, t.third, true, seenCard)
                                                if (nt != cur) {
                                                    extras.putCharSequence(Notification.EXTRA_TEXT, nt)
                                                    lg("headset card text filled $mac -> ${nt.replace("\n", " / ")}")
                                                }
                                                lastCardByTag[tag] = notif
                                                // 卡是连接态新发的：清掉上次断开的已标记记录，
                                                // 下次断开取消时还能再否决一次
                                                if (!cur.contains("断")) remarkedCardTags.remove(tag)
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }

    /** 只补空缺，真实值不覆盖。必须按标签对位补，不能按「：-」的出现顺序：
     *  缺的位不一定是盒/左/右的前缀组合（比如只缺盒和右时，按顺序补会把
     *  左的值填进右——2026-11-23 日志实证：右耳被填了左耳的 100 而非自己的 95）。
     *  三个标签在正文里各出现一次，锚定替换即可。 */
    private fun fillCardText(
        text: String, l: Int, r: Int, b: Int,
        mark: Boolean = false, seenMask: Int = 0b111,
    ): String {
        val suffix = if (mark) "断" else ""
        var out = text
        // seen 门控（v2.22）：本轮会话没见过真实值的部位不补旧值，
        // 保持「-」（关盖太快盒没连上时不显示盒的断联电量）
        if (seenMask and FusionBatteryFill.SLOT_BOX != 0) {
            out = out.replace("充电盒：-", "充电盒：" + b + "%" + suffix)
        }
        if (seenMask and FusionBatteryFill.SLOT_LEFT != 0) {
            out = out.replace("左：-", "左：" + l + "%" + suffix)
        }
        if (seenMask and FusionBatteryFill.SLOT_RIGHT != 0) {
            out = out.replace("右：-", "右：" + r + "%" + suffix)
        }
        return out
    }

    private fun parseTripleCsv(csv: String?): Triple<Int, Int, Int>? {
        if (csv.isNullOrBlank()) return null
        // 按位解析：坏 token 不许丢弃后错位接受（审计修正）
        val parts = csv.split(',').map { it.trim().toIntOrNull() }
        return if (parts.size == 3 && parts.all { it != null }) {
            Triple(parts[0]!!, parts[1]!!, parts[2]!!)
        } else {
            null
        }
    }

    private fun hookNotificationCancel(cl: ClassLoader) {
        hookAll(cl, "android.app.NotificationManager",
            { m -> m.name == "cancel" || m.name == "cancelAsUser" || m.name == "cancelAll" },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            val tag = chain.args.firstOrNull { it is String } as? String
                            val id = chain.args.firstOrNull { it is Int } as? Int
                            // 收窄否决面：只认耳机卡的确切 tag（BTHeadset+白名单 MAC）
                            // 与确切 id，旧版 tag 含 MAC 就拦、每次重发，误伤面太大
                            val mac = tag?.removePrefix("BTHeadset")
                                ?.let { MacUtil.normalize(it) }
                            val headset = tag != null && mac != null &&
                                tag == "BTHeadset$mac" && config.whitelist.contains(mac) &&
                                (id == null || id == 10003)
                            lg("notify cancel seen tag=$tag id=$id headset=$headset")
                            if (headset && chain.args.isNotEmpty() &&
                                BatteryKeepGate.vetoNotifyCancel(config.batterySync, config.batteryKeep) &&
                                tag !in remarkedCardTags
                            ) {
                                lg("notify cancel vetoed tag=$tag id=$id")
                                remarkedCardTags.add(tag!!)
                                if (id != null) remarkCard(chain.thisObject, tag, id)
                                return null
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }


    // ------------------------------------------------------------ 设备融合中心断联电量（设备互联进程）
    //
    // 下拉控制中心「设备融合中心」的耳机卡片由设备互联的 circulate 界面渲染
    // （CirculateWorldActivity / HeadSetsDetail），电量数据统一经
    // HeadsetServiceController.getBluetoothDeviceBattery(CirculateServiceInfo)
    // 取：返回 [盒,左,右,盒充,左充,右充] 六元表，源头是
    // HeadsetDeviceManager 里该设备的 power，取不到时返回 [-1,-1,-1,0,0,0]，
    // 卡片见全 -1 就把电量区藏掉——断联后融合中心没电量就是这么来的。
    // 这里在数据出口逐槽补值（v2.1，与通知栏卡片缺位补值一致）：白名单设备
    // 的无效槽（-1）用保住的三值填，真实值槽完全不碰，补的槽充电位填 0。
    // 单耳连接时缺位槽本身就是断开证据，不要求整机断联；只有三槽全无效时
    // 才确认整机断联（状态未知不补，防刚连接 power 未到时误补）。
    // 「断」标记在视图层缀：详情卡入口 y.g 补值后按 filledMask 给补的
    // 槽缀「断」（v2.4，观察者回调刷新绕过数据出口、原始 -1 覆盖已补
    // 显示是 v2.3「第一次显示之后不显示」的根因）；setHeadsetBattery /
    // setBattery 视图 hook 保留作兜底。

    /** 设备连接态：true 已连接 / false 已断开 / null 状态未知。
     *  三槽全无效时只有确认断开（false）才补，状态未知不补。 */
    private fun fusionConnected(mac: String): Boolean? =
        fusionConnectedDetail(mac).first

    private fun fusionConnectedDetail(mac: String): Pair<Boolean?, String> {
        val ctx = appContext ?: return null to "no-context"
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager ?: return null to "no-manager"
        val adapter = mgr.adapter ?: return null to "no-adapter"
        val dev = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { null }
            ?: return null to "no-remote-device"
        return deviceConnectedDetail(dev)
    }

    /** 给补值槽的百分比文本缀「断」。idNames 顺序固定 [左,右,盒]，与
     *  filledMask 的 bit1/bit2/bit0 对应；只标补的槽，真实值槽不标。
     *  idNames 为空是单值视图（只有一个百分比文本），兜底全标。
     *  id 名对不上（版本差异）时：全槽都补了才兜底全标；部分补值分不清
     *  哪个文本是哪个槽，宁可漏标不误标。 */
    private fun fusionMarkPercentTexts(root: View, idNames: List<String>, filledMask: Int): Int {
        try {
            var marked = 0
            if (idNames.isNotEmpty()) {
                val res = root.context.resources
                val pkg = root.context.packageName
                val bits = listOf(
                    FusionBatteryFill.SLOT_LEFT,
                    FusionBatteryFill.SLOT_RIGHT,
                    FusionBatteryFill.SLOT_BOX,
                )
                for ((idx, name) in idNames.withIndex()) {
                    if (filledMask and bits[idx] == 0) continue
                    val id = res.getIdentifier(name, "id", pkg)
                    if (id == 0) continue
                    val tv = root.findViewById<TextView>(id) ?: continue
                    val t = tv.text?.toString() ?: continue
                    if (t.endsWith("%") && !t.endsWith("%断")) {
                        tv.text = t + "断"
                        marked++
                    }
                }
            }
            if (marked == 0 && idNames.isNotEmpty() && filledMask != 0) {
                // v2.28 位置兜底：id 名对不上时（耳机 app marked=0
                // 实证）收集全部百分比文本，恰好三个就按屏幕横坐标
                // 左→右对应 [左,右,盒] 逐槽标；数量不对不猜
                val texts = ArrayList<TextView>()
                collectPercentTextViews(root, texts, 0)
                if (texts.size == 3) {
                    val loc = IntArray(2)
                    val sorted = texts.sortedBy { tv ->
                        try { tv.getLocationOnScreen(loc); loc[0] } catch (_: Throwable) { 0 }
                    }
                    val bits = listOf(
                        FusionBatteryFill.SLOT_LEFT,
                        FusionBatteryFill.SLOT_RIGHT,
                        FusionBatteryFill.SLOT_BOX,
                    )
                    for ((idx, tv) in sorted.withIndex()) {
                        if (filledMask and bits[idx] == 0) continue
                        val t = tv.text?.toString() ?: continue
                        if (t.endsWith("%") && !t.endsWith("%断")) {
                            tv.text = t + "断"; marked++
                        }
                    }
                }
            }
            if (marked == 0 && (idNames.isEmpty() || filledMask == 0b111)) {
                val texts = ArrayList<TextView>()
                collectPercentTextViews(root, texts, 0)
                for (tv in texts) {
                    val t = tv.text?.toString() ?: continue
                    if (t.endsWith("%")) { tv.text = t + "断"; marked++ }
                }
            }
            return marked
        } catch (_: Throwable) { return 0 }
    }

    private fun collectPercentTextViews(view: View?, out: MutableList<TextView>, depth: Int) {
        if (view == null || depth > 6 || out.size > 8) return
        try {
            if (view is TextView) {
                val t = view.text?.toString()
                if (t != null && t.matches(Regex("\\d+%"))) out.add(view)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) collectPercentTextViews(view.getChildAt(i), out, depth + 1)
            }
        } catch (_: Throwable) {}
    }

    // 融合诊断回传：hook 装没装上、最近一次判定补没补+原因码、milink 侧
    // 配置状态，经 BATTERY_SYNC 扩展字段回设置页落 prefs，诊断导出能看到。
    // v2.0/v2.1 融合不显示盲修两轮的教训：没有诊断面就只能猜。
    // 节流：原因变化才发，或同原因至少隔 60 秒；安装结果必发一次。
    private val fusionDiagGate = DiagGate()

    private fun reportFusionDiag(reason: String, force: Boolean = false) {
        try {
            val app = appContext ?: return
            val now = SystemClock.elapsedRealtime()
            if (!fusionDiagGate.offer(reason, now, force)) return
            val proc = try {
                Class.forName("android.app.ActivityThread")
                    .getMethod("currentProcessName").invoke(null) as? String
            } catch (_: Throwable) { null } ?: targetPackage
            val diag = "proc=$proc reason=$reason src=$configSource " +
                "wl=${config.whitelist.size} battery3=${config.battery3.keys} " +
                "sync=${config.batterySync} keep=${config.batteryKeep} seq=${config.seq} " +
                "connState=$lastFusionConnSource"
            val intent = Intent(ConfigBus.BATTERY_ACTION).apply {
                setPackage(ConfigBus.MODULE_PACKAGE)
                setComponent(android.content.ComponentName(ConfigBus.MODULE_PACKAGE, "io.github.wang2035.miconnectfilter.BatterySyncReceiver"))
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("fusion_diag", diag)
            }
            app.sendBroadcast(intent)
            lg("fusion diag sent: $diag")
        } catch (_: Throwable) {}
    }

    /** 宿主核心层安装计数回传（v2.36，OS3 适配排查）：appContext
     *  可能晚就绪，延后重试发送，格式同 fusion_diag。 */
    private fun reportHostDiagLater(reason: String) {
        Thread {
            try {
                repeat(15) {
                    Thread.sleep(2_000L)
                    ensureConfigBus()
                    val app = appContext
                    if (app != null) {
                        val diag = "proc=$targetPackage reason=$reason src=$configSource " +
                            "wl=${config.whitelist.size} sync=${config.batterySync} seq=${config.seq}"
                        val intent = Intent(ConfigBus.BATTERY_ACTION).apply {
                            setPackage(ConfigBus.MODULE_PACKAGE)
                            setComponent(android.content.ComponentName(ConfigBus.MODULE_PACKAGE, "io.github.wang2035.miconnectfilter.BatterySyncReceiver"))
                            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                            putExtra("token", ConfigBus.TOKEN)
                            putExtra("host_diag", diag)
                        }
                        app.sendBroadcast(intent)
                        return@Thread
                    }
                }
            } catch (_: Throwable) {}
        }.start()
    }

    /** 逐槽补值共用入口：数据出口与详情卡入口都走这里，保证两条路径
     *  补值条件一致（白名单/保住值/全无效才查连接态/keep 开关）。
     *  补了就更新 fusionSub 并打日志；没补返回 null。调用方负责
     *  batterySync 总闸与诊断原因。 */
    @Volatile private var lastFusionConnSource: String = "local"

    private fun fusionFillFor(mac: String, six: List<Int?>): FusionBatteryFill.Result? {
        if (!config.whitelist.contains(mac)) return null
        val kept = parseTripleCsv(config.battery3For(mac)) ?: return null
        // 权威连接态优先（v2.14）：右耳连着时融合六元表全 -1 会误判
        // 全断联；新鲜权威态合并进六元表，部分连接缺位照补不受 keep 挡
        val auth = config.conn3For(mac)
        val nowMs = System.currentTimeMillis()
        // v2.28：剔除自己刚补过的值再合并——数据出口补过的三值再进
        // 详情卡入口，补值槽被 localRealWins 当真实，合并全真实后
        // 旧补值记录被清、「断」消失（mask=4 补了却不标实证）
        val sub0 = fusionSub?.takeIf { it.mac == mac }
        val localSix = FusionBatteryFill.sanitizeFilledLocal(
            (0..5).map { six.getOrNull(it) ?: -1 },
            sub0?.let { listOf(it.b, it.l, it.r, 0, 0, 0) },
            sub0?.filledMask ?: 0,
            if (sub0 != null) SystemClock.elapsedRealtime() - sub0.atMs else Long.MAX_VALUE,
        )
        // 本地 power 真实槽优先（v2.27）：开盖后 power 先变真实、权威态
        // 滞后仍部分连接时，旧合并把真实槽压回 -1 再补「断」定格
        // 关盖跃迁（v2.34）：本地全真实→部分连接而权威态仍全真实，
        // 是关盖 conn3 滞后；合并若照权威值，缺位槽变回真实+充电
        // 定格、fill 无缺位撒手。此时本地无效槽为准，缺位补「断」。
        val localMask = ConnAuthority.localRealMask(localSix)
        val closeTransition = ConnAuthority.localCloseTransition(
            fusionPrevLocalMask[mac], localMask)
        fusionPrevLocalMask[mac] = localMask
        fusionLastLocalSix[mac] = localSix
        val authAllRealFresh = auth != null &&
            ConnAuthority.fresh(auth, nowMs) && auth.allReal
        if (closeTransition && authAllRealFresh) fusionLocalClosed.add(mac)
        if (localMask == 0b111 || (auth != null && !auth.allReal)) {
            fusionLocalClosed.remove(mac)
        }
        val localClosed = mac in fusionLocalClosed && authAllRealFresh
        val (mergedSix, src) = if (localClosed) {
            localSix to "local-close"
        } else {
            ConnAuthority.mergeSix(localSix, auth, nowMs, localRealWins = true)
        }
        lastFusionConnSource = src
        if (authAllRealFresh && !localClosed && fusionSub?.mac == mac) {
            // 权威态确认全真实：旧补值记录作废，视图层不许再复用
            // mask 标「断」。只看合并全真实不行——补过的值混在本地
            // 六元表里也会凑出全真实（v2.28）
            fusionSub = null
        }
        val allInvalid = (0..2).all { mergedSix[it] !in 0..100 }
        val connected = if (allInvalid) {
            ConnAuthority.connected(auth, nowMs, fusionConnected(mac)).first
        } else null
        val filled = FusionBatteryFill.fill(
            mergedSix, kept, whitelisted = true,
            batterySync = true, connected = connected,
            batteryKeep = config.batteryKeep,
            seenMask = ConnAuthority.seenMask(auth, nowMs),
        ) ?: run {
            // 开盖权威全真实、本地还停在无效槽/充电位 0（v2.30）：
            // fill 无缺位返回 null，旧版原样放行系统六元表，卡片
            // 渲染「-」且充电图标藏掉，之后文本重写也救不回图标。
            // 合并六元表（带权威充电位）与本地不同就交系统渲染，
            // mask=0 不标「断」。
            if (mergedSix.take(3).all { it in 0..100 } && mergedSix != localSix) {
                lg("fusion auth-real values $mac v=$mergedSix src=$src")
                return FusionBatteryFill.Result(mergedSix, 0)
            }
            return null
        }
        val v = filled.values
        fusionSub = FusionSub(
            mac, v[1], v[2], v[0], filled.filledMask,
            SystemClock.elapsedRealtime(),
        )
        lg("fusion battery filled $mac l=${v[1]} r=${v[2]} b=${v[0]} mask=${filled.filledMask}")
        return filled
    }

    /** 详情卡 HeadSetsDetail 里的设备 MAC：headsetInfo.deviceId，
     *  字段名与 getter 都试（反编译 18.2.5.0 证实字段 headsetInfo 在）。 */
    private fun fusionDetailMac(detail: Any): String? {
        val info = findFieldValue(detail, "headsetInfo") ?: try {
            detail.javaClass.getMethod("getHeadsetInfo").invoke(detail)
        } catch (_: Throwable) { null } ?: return null
        val deviceId = findFieldValue(info, "deviceId") as? String ?: return null
        return MacUtil.normalize(deviceId)
    }

    /** 详情卡电量区 y 持有三值/单值两个视图，字段名混淆，按类型找。 */
    private fun fusionCardView(card: Any, typeName: String): View? {
        var cls: Class<*>? = card.javaClass
        while (cls != null) {
            for (f in cls.declaredFields) {
                if (f.type.name == typeName) {
                    try {
                        f.isAccessible = true
                        return f.get(card) as? View
                    } catch (_: Throwable) { return null }
                }
            }
            cls = cls.superclass
        }
        return null
    }

    private fun hookFusionBattery(cl: ClassLoader) {
        val nData = hookAll(cl, "com.miui.circulate.api.protocol.headset.HeadsetServiceController",
            { m -> m.name == "getBluetoothDeviceBattery" && m.parameterTypes.size == 1 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            // 融合路径自己刷新配置：milink 的 :ui 进程很少走判定路径，
                            // 旧版这里直接读 config，进程启动时没拿到广播就永远是
                            // 默认空名单，补值条件永远落空（不显示根因之一）
                            refreshConfig()
                            if (!config.batterySync) {
                                reportFusionDiag("sync-off")
                                return result
                            }
                            val list = result as? List<*> ?: run {
                                reportFusionDiag("not-list:${result?.javaClass?.simpleName}")
                                return result
                            }
                            val info = chain.args.getOrNull(0) ?: run {
                                reportFusionDiag("no-info")
                                return result
                            }
                            val deviceId = findFieldValue(info, "deviceId") as? String ?: run {
                                reportFusionDiag("no-deviceId")
                                return result
                            }
                            val mac = MacUtil.normalize(deviceId) ?: run {
                                reportFusionDiag("bad-deviceId:$deviceId")
                                return result
                            }
                            if (!config.whitelist.contains(mac)) {
                                reportFusionDiag("not-whitelisted:$mac")
                                return result
                            }
                            parseTripleCsv(config.battery3For(mac)) ?: run {
                                reportFusionDiag("no-kept:$mac")
                                return result
                            }
                            val six = (0 until 6).map {
                                (list.getOrNull(it) as? Number)?.toInt()
                            }
                            val filled = fusionFillFor(mac, six) ?: run {
                                val allInvalid = (0..2).all {
                                    val v = six[it]; v == null || v !in 0..100
                                }
                                val connected = if (allInvalid) fusionConnected(mac) else null
                                reportFusionDiag(
                                    "no-fill:$mac six=$six conn=$connected keep=${config.batteryKeep}",
                                )
                                return result
                            }
                            reportFusionDiag("filled:$mac mask=${filled.filledMask} v=${filled.values}")
                            return filled.values
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
        // 三值视图：收到刚补后的三值，只给补的槽缀「断」
        val nView = hookAll(cl, "com.miui.circulate.world.view.MLHeadsetBatteryView",
            { m -> m.name == "setHeadsetBattery" && m.parameterTypes.size == 6 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            // 捕获三值视图供配置到达时重写（v2.27）：
                            // 必须在 fusionSub 空检查之前（v2.34）——开盖
                            // 全真实后 fusionSub 被清，旧版此处直接返回、
                            // 最新卡片视图永不捕获，关盖 config 到达时
                            // 重写写的是旧/已摘除视图，卡片定格充电。
                            // 身份已知（y.g 认过设备）才捕获，防配错对。
                            if (fusionCardMac != null) {
                                (chain.thisObject as? View)?.let {
                                    fusionCardViewRef = WeakReference(it)
                                }
                            }
                            val sub = fusionSub ?: return result
                            // 身份已知且不符不标（审计修正）：另一台
                            // 耳机同电量渲染会被误标「断」
                            if (fusionCardMac != null && fusionCardMac != sub.mac) {
                                return result
                            }
                            if (SystemClock.elapsedRealtime() - sub.atMs > 5_000L) return result
                            // 权威态全真实不标断（v2.31，与 y.g 路径一致）
                            val authV = config.conn3For(sub.mac)
                            if (authV != null && ConnAuthority.fresh(
                                    authV, System.currentTimeMillis()) && authV.allReal) {
                                fusionSub = null; return result
                            }
                            val l = (chain.args.getOrNull(0) as? Number)?.toInt()
                            val r = (chain.args.getOrNull(1) as? Number)?.toInt()
                            val b = (chain.args.getOrNull(2) as? Number)?.toInt()
                            if (l == sub.l && r == sub.r && b == sub.b) {
                                (chain.thisObject as? View)?.let { v ->
                                    fusionMarkPercentTexts(v, listOf(
                                        "left_ear_battery_text",
                                        "right_ear_battery_text",
                                        "case_battery_text",
                                    ), sub.filledMask)
                                }
                            }
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
        // 单值视图（单耳/头戴类卡片）：显示的是左或右的值，对上补的槽才缀「断」
        val nSingle = hookAll(cl, "com.miui.circulate.world.view.MLBatteryView",
            { m -> m.name == "setBattery" && m.parameterTypes.size == 2 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            val sub = fusionSub ?: return result
                            if (fusionCardMac != null && fusionCardMac != sub.mac) {
                                return result
                            }
                            if (SystemClock.elapsedRealtime() - sub.atMs > 5_000L) return result
                            val authS = config.conn3For(sub.mac)
                            if (authS != null && ConnAuthority.fresh(
                                    authS, System.currentTimeMillis()) && authS.allReal) {
                                fusionSub = null; return result
                            }
                            val v = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return result
                            // 只标补的槽；数值与真实槽相同分不清时宁可漏标不误标
                            // （同值另一台耳机/真实槽误标的防护）
                            val leftFilled = sub.filledMask and FusionBatteryFill.SLOT_LEFT != 0
                            val rightFilled = sub.filledMask and FusionBatteryFill.SLOT_RIGHT != 0
                            val filledHit = (leftFilled && v == sub.l) || (rightFilled && v == sub.r)
                            val realHit = (!leftFilled && v == sub.l) || (!rightFilled && v == sub.r)
                            if (v >= 0 && filledHit && !realHit) {
                                (chain.thisObject as? View)?.let { view ->
                                    fusionMarkPercentTexts(view, emptyList(), sub.filledMask)
                                }
                            }
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
        // 详情卡电量区入口 y.g(List, HeadSetsDetail)：首次渲染与观察者
        // 回调刷新都汇到这里。v2.3 只补数据出口，回调
        // onBluetoothBatteryChanged 拿原始六元表（含 -1）直达此处覆盖
        // 已补显示——「第一次显示、之后不显示」就是这么来的。这里补值
        // 后再 proceed，渲染完按 filledMask 给补的槽缀「断」，标记不
        // 靠数值相等匹配（同为 100 分不清真实槽与补值槽）。
        val nCard = hookAll(cl, "com.miui.circulateplus.world.headset.y",
            { m ->
                m.name == "g" && m.parameterTypes.size == 2 &&
                    List::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.parameterTypes[1].name == "com.miui.circulateplus.world.headset.HeadSetsDetail"
            },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        var newArgs: Array<Any?> = chain.args.toTypedArray()
                        var mac: String? = null
                        var effMask = 0
                        try {
                            refreshConfig()
                            val list = chain.args.getOrNull(0) as? List<*>
                            val detail = chain.args.getOrNull(1)
                            if (config.batterySync && list != null && detail != null) {
                                mac = fusionDetailMac(detail)
                                if (mac != null) {
                                    val six = (0 until 6).map {
                                        (list.getOrNull(it) as? Number)?.toInt()
                                    }
                                    val filled = fusionFillFor(mac, six)
                                    if (filled != null) {
                                        newArgs = arrayOf(filled.values, detail)
                                        effMask = filled.filledMask
                                    } else {
                                        // 数据已在出口补过（首次渲染 S 路径）：
                                        // 复用同轮渲染刚补的 mask 标记；但权威态
                                        // 已全真实（开盖刷新）时绝不复用——真实
                                        // 三值与补值三值数值相同，复用就把真实
                                        // 槽继续标「断」（v2.27 截图实证）
                                        val sub = fusionSub
                                        val sameTriple = sub != null && sub.mac == mac &&
                                            six.getOrNull(0) == sub.b &&
                                            six.getOrNull(1) == sub.l &&
                                            six.getOrNull(2) == sub.r
                                        val authNow = config.conn3For(mac)
                                        val authAllReal = authNow != null &&
                                            ConnAuthority.fresh(
                                                authNow, System.currentTimeMillis()) &&
                                            authNow.allReal
                                        if (authAllReal && sub?.mac == mac) fusionSub = null
                                        effMask = FusionBatteryFill.effectiveMask(
                                            0, sub?.filledMask ?: 0,
                                            if (sub != null) SystemClock.elapsedRealtime() - sub.atMs else Long.MAX_VALUE,
                                            sameTriple,
                                            authAllReal = authAllReal,
                                        )
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        val result = chain.proceed(newArgs)
                        try {
                            val m = mac
                            // 捕获卡片三值视图+设备（v2.27）：开盖后系统
                            // 不重渲染时，配置到达靠它重写撤「断」
                            if (m != null) {
                                fusionCardMac = m
                                chain.thisObject?.let { card ->
                                    fusionCardView(card,
                                        "com.miui.circulate.world.view.MLHeadsetBatteryView")
                                        ?.let { fusionCardViewRef = WeakReference(it) }
                                }
                            }
                            if (m != null && effMask != 0) {
                                val card = chain.thisObject
                                var marked = 0
                                var miss = ""
                                val three = card?.let {
                                    fusionCardView(it, "com.miui.circulate.world.view.MLHeadsetBatteryView")
                                }
                                if (three != null && three.visibility == View.VISIBLE) {
                                    marked = fusionMarkPercentTexts(three, listOf(
                                        "left_ear_battery_text",
                                        "right_ear_battery_text",
                                        "case_battery_text",
                                    ), effMask)
                                    if (marked == 0) miss = "three-view-no-text"
                                } else {
                                    val single = card?.let {
                                        fusionCardView(it, "com.miui.circulate.world.view.MLBatteryView")
                                    }
                                    if (single != null && single.visibility == View.VISIBLE) {
                                        // 单值卡显示哪只耳由设备 type 定（y.g 同款判定）：
                                        // type 2/7 显示右，type 6 显示左
                                        val detail = chain.args.getOrNull(1)
                                        val type = detail?.let {
                                            val di = findFieldValue(it, "headsetDeviceInfo")
                                            (di?.let { d -> findFieldValue(d, "type") } as? Number)?.toInt()
                                        }
                                        val slot = when (type) {
                                            2, 7 -> FusionBatteryFill.SLOT_RIGHT
                                            6 -> FusionBatteryFill.SLOT_LEFT
                                            else -> 0
                                        }
                                        if (slot != 0 && effMask and slot != 0) {
                                            marked = fusionMarkPercentTexts(single, emptyList(), effMask)
                                            if (marked == 0) miss = "single-view-no-text"
                                        } else {
                                            miss = "single-slot-not-filled type=$type"
                                        }
                                    } else {
                                        miss = "no-visible-view"
                                    }
                                }
                                if (marked > 0) {
                                    reportFusionDiag("marked:$m mask=$effMask n=$marked via=yg")
                                } else {
                                    reportFusionDiag("view-miss:$m mask=$effMask $miss")
                                }
                            }
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
        lg("fusion hooks installed data=$nData view=$nView single=$nSingle card=$nCard pkg=$targetPackage")
        // 安装结果回传诊断（appContext 可能还没就绪，延后一拍再发）
        Thread {
            try {
                Thread.sleep(2_000L)
                ensureConfigBus()
                refreshConfig(force = true)
                reportFusionDiag("installed data=$nData view=$nView single=$nSingle card=$nCard", force = true)
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "mcf-fusion-diag" }.start()
    }

    // ------------------------------------------------------------ 小米耳机 app 断联电量
    //
    // 反编译 com.mi.earphone 1.39.0 定案：详情页电量区是
    // settings.ui.battery.BatteryInfoContainer（View），构造后 post 观察
    // LiveDataBus "OnDeviceTargetInfoChange" 的 DeviceElectricInfo：
    // infoList 按 index 0=左 1=右 2=盒（voltage=百分比、isCharge=充电），
    // 仅当当前设备 isDeviceConnected 且 infoList 非空才 setView 显示，
    // 否则整区 gone；DeviceSettingsFragment 刷新时还按连接态调
    // dealVisible(connected)（骨传导 dealVisible(false)），setChargingView
    // 末尾 setVisible(this, dealVisible)。断联时电量区就是被这两处藏掉的。
    // 显示文本 chargeL/R/BoxPercentView，格式 "%d%%"。
    // 设备身份：DeviceElectricInfo.miEarphoneDeviceInfo.getAddress() 按
    // opType 可能给 BLE 地址，BluetoothDeviceExt 另有 getBleAddress/
    // getEdrAddress——全部地址都查白名单（弹窗回归教训）。
    //
    // 补法（与融合中心同判定 FusionBatteryFill）：hook 唯一汇合点
    // onBatteryChanged，先 proceed 原逻辑（连接时显示完全不碰），补值
    // 成立时再用填充后的 BatteryInfo 调私有 setView 覆盖渲染、强制
    // 可见、给补的槽缀「断」；dealVisible(false) 同样拦截：补值成立时
    // 改 true 并重新填充，防片段刷新把刚补的显示藏回去。不改
    // DeviceElectricInfo 本体（LiveDataBus 其他观察者共用同一对象）。

    private val earphoneDiagGate = DiagGate()
    /** 最近一次 onBatteryChanged 的六元表与设备，供 dealVisible 拦截判定。 */
    @Volatile private var earphoneLastSix: List<Int>? = null
    @Volatile private var earphoneLastMac: String? = null
    /** 最近电量容器（弱引用）：开盖后权威态经配置广播到达时，
     *  app 自己的 onBatteryChanged 可能不触发（连接未断、数据未变），
     *  靠配置到达主动重渲染，撤掉补的「断」换真实值（v2.26）。 */
    @Volatile private var earphoneContainerRef: WeakReference<View>? = null

    /** 耳机 app 诊断/心跳回传：设置页凭 earphone_diag_at 新鲜度判定
     *  com.mi.earphone 是否已勾选作用域（LSPosed 作用域不可直接读）。
     *  节流同融合诊断：原因变化才发，或同原因至少隔 60 秒。 */
    private fun reportEarphoneDiag(reason: String, force: Boolean = false) {
        try {
            // appContext 没就绪时先别记节流：v2.8 安装心跳就是这样丢的——
            // 先更新 last/at 再发现没 Context 直接 return，之后同原因 60 秒
            // 内全被节流吞掉，设置页一直判未启用。没发出去就不算发过。
            if (appContext == null) ensureConfigBus()
            val app = appContext ?: return
            val now = SystemClock.elapsedRealtime()
            if (!earphoneDiagGate.offer(reason, now, force)) return
            val diag = "reason=$reason proc=${processName()} src=$configSource " +
                "wl=${config.whitelist.size} battery3=${config.battery3.keys} " +
                "sync=${config.batterySync} keep=${config.batteryKeep} seq=${config.seq}"
            val intent = Intent(ConfigBus.BATTERY_ACTION).apply {
                setPackage(ConfigBus.MODULE_PACKAGE)
                setComponent(android.content.ComponentName(ConfigBus.MODULE_PACKAGE, "io.github.wang2035.miconnectfilter.BatterySyncReceiver"))
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("earphone_diag", diag)
            }
            app.sendBroadcast(intent)
            lg("earphone diag sent: $diag")
        } catch (_: Throwable) {}
    }

    // ------------------------------------------------------------ 设置蓝牙详情页断联电量
    //
    // 反编译 com.android.settings v17 定案（classes2.dex）：详情页电量区
    // 由 bluetooth.tws.MiuiHeadsetBattery 渲染，字段 mLeftBattery/
    // mRightBattery/mBoxBattery（255=无效，bit7=充电），mDevice 为
    // BluetoothDevice，mRootView 弱引用详情页根 View；updateUi() post
    // 10ms 后把无效槽 TextView（R.id.leftBattery/rightBattery/boxBattery）
    // 写「-」、真实槽写「N%」；initBatteryDefault/onDeviceDisconnectted
    // 直接全写「-」。列表摘要不显示断联电量（v2.15 用户纠正，只详情页），
    // 旧 setSummary 摘要补值已撤。
    // hook 汇合点 updateUi/initBatteryDefault/onDeviceDisconnectted：
    // 原逻辑 proceed 后延时 60ms（等它 10ms 的渲染 runnable 落地）再补，
    // 读字段+当前文本判定（SettingsBattery 纯逻辑），只改补槽文本缀「断」，
    // 真实槽不碰。设备身份 mDevice 全部地址查白名单（BLE/经典双地址教训）。
    // 不写蓝牙框架、不落文件；未勾选作用域时本进程不注入、完全不启用。

    private val settingsDiagGate = DiagGate()

    /** 当前进程名（诊断区分主进程/:remote 等子进程，v2.18）。 */
    private fun processName(): String = try {
        android.app.Application.getProcessName() ?: "?"
    } catch (_: Throwable) { "?" }

    @Volatile private var settingsTextScanAtMs: Long = 0L

    /** 从 View 的 Context 包装链里找 Activity。 */
    private fun activityOf(ctx: Context?): android.app.Activity? {
        var c = ctx
        while (c != null) {
            if (c is android.app.Activity) return c
            c = (c as? android.content.ContextWrapper)?.baseContext
        }
        return null
    }

    private fun reportSettingsDiag(reason: String, force: Boolean = false) {
        try {
            if (appContext == null) ensureConfigBus()
            val app = appContext ?: return
            val now = SystemClock.elapsedRealtime()
            if (!settingsDiagGate.offer(reason, now, force)) return
            val diag = "reason=$reason proc=${processName()} src=$configSource " +
                "wl=${config.whitelist.size} battery3=${config.battery3.keys} " +
                "sync=${config.batterySync} keep=${config.batteryKeep} seq=${config.seq}"
            val intent = Intent(ConfigBus.BATTERY_ACTION).apply {
                setPackage(ConfigBus.MODULE_PACKAGE)
                setComponent(android.content.ComponentName(ConfigBus.MODULE_PACKAGE, "io.github.wang2035.miconnectfilter.BatterySyncReceiver"))
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("settings_diag", diag)
                // detail 判定行单独落盘：settings_diag 只留最后一条，
                // installed 心跳会把 detail 判定覆盖掉、诊断里看不见。
                if (reason.startsWith("detail:")) putExtra("settings_detail_diag", diag)
            }
            app.sendBroadcast(intent)
            lg("settings diag sent: $diag")
        } catch (_: Throwable) {}
    }

    /** 详情页是否在前台（Activity onResume/onPause 维护）。TextView.setText
     *  全局 hook 只在详情页前台时才有意义，非前台直接短路，设置日常
     *  使用零额外开销（只读一个 volatile）。 */
    @Volatile private var settingsDetailForeground = false
    /** 最近详情页 Activity（弱引用）：页面前台期间开盖、权威态经
     *  配置广播到达时重新扫描判定，扫描段跑完后不再错过（v2.26）。 */
    @Volatile private var settingsDetailActivityRef: WeakReference<android.app.Activity>? = null
    /** 自己上一轮写进详情页的文本 [左,右,盒]（v2.28）：扫描读回的
     *  「100%」若正是自己写的，不许当本地真实证据——旧版读回当
     *  真实，localRealWins 压过权威断开槽，补值槽永不再标「断」。 */
    @Volatile private var settingsOwnTexts: Pair<String, List<String?>>? = null
    /** 最近一次在设置进程窗口里找到详情电量控件的时刻（v2.30）：
     *  详情 Activity 销毁/重建后 ref 失效、fg 被其他页面清掉时，
     *  setText 兜底与窗口扫描靠它判断详情页还活着。 */
    @Volatile private var settingsDetailSeenAtMs = 0L
    /** 最近认得的详情页设备（身份经 Intent 确认，窗口扫描优先用它） */
    @Volatile private var settingsDetailMac: String? = null

    /** 扫描调度代际：新调度作废旧调度的未执行延时段，多个入口
     *  同开详情页时只跑最新一轮，不叠加整树扫描。v2.27 拆成两条：
     *  Activity 扫描与电量对象补值各用各的代际——旧版共用，系统
     *  onBatteryChanged 调度会把 config-sync 的 Activity 扫描段全
     *  作废，而电量对象 mRootView 可能是已脱离窗口的旧根，文本写
     *  进旧树、可见页面不变，「第一次正常、之后不显示」。 */
    private val settingsScanGen = java.util.concurrent.atomic.AtomicInteger(0)
    private val settingsBatteryGen = java.util.concurrent.atomic.AtomicInteger(0)

    /** 详情页补值调度：多段延时幂等补（原渲染 10ms 落地、后续
     *  onBatteryChanged 再渲染冲掉时后续段再补回）。 */
    private fun scheduleSettingsDetailFill(self: Any, from: String) {
        try {
            val gen = settingsBatteryGen.incrementAndGet()
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            for (delay in longArrayOf(60L, 1_200L, 4_000L)) {
                handler.postDelayed({
                    if (gen == settingsBatteryGen.get()) fillSettingsDetail(self)
                }, delay)
            }
        } catch (t: Throwable) {
            lge("settings detail schedule failed", t)
        }
    }

    /** 详情页前台看门狗（v2.27）：页面在前台期间每 2.5 秒重扫判定
     *  一次。开盖全过程的触发链太长（卡帖→闸门排队→回传→同步→
     *  广播→重扫），任一环丢了页面就定格；看门狗只在详情页前台
     *  跑、暂停即停，判定幂等（已是目标文本不重复 setText）。 */
    private val settingsWatchdogOn = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var settingsWatchdogDeadline = 0L

    private fun startSettingsDetailWatchdog(act: android.app.Activity?) {
        // 重开/配置到达延长截止（审计修正）：旧版 tick 计数不重置，
        // 计数接近上限时重开详情页看门狗很快停扫
        settingsWatchdogDeadline = SystemClock.elapsedRealtime() + 600_000L
        if (!settingsWatchdogOn.compareAndSet(false, true)) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var ticks = 0
        fun tick() {
            // v2.29：旧版 fg=false 即停——开盖弹窗盖住详情页触发
            // onPause，看门狗第一次 tick 就死。v2.30 诊断实锤更深
            // 一层：详情 Activity onResume 后约 1 秒就 destroyed
            // （插件跳板/页面重建），ref 随之失效，之后 config 到达
            // 全是 config-sync-skip act=false，可见页面再没被扫过。
            // 看门狗不再绑单个 Activity：活着扫它，死了扫本进程
            // 全部窗口根找电量控件，10 分钟上限防无界扫描；
            // config 到达/onResume 可重启。
            ticks++
            if (SystemClock.elapsedRealtime() > settingsWatchdogDeadline) {
                settingsWatchdogOn.set(false)
                lg("settings watchdog stop ticks=$ticks")
                return
            }
            try {
                val cur = settingsDetailActivityRef?.get()
                val seenStale = settingsDetailSeenAtMs == 0L ||
                    SystemClock.elapsedRealtime() - settingsDetailSeenAtMs > 600_000L
                if ((cur == null || cur.isDestroyed) && seenStale) {
                    // 离开详情页超 10 分钟停扫（v2.31 功耗），
                    // config/onResume 可重启；异常不许把开关卡死
                    settingsWatchdogOn.set(false)
                    lg("settings watchdog stop detail-stale ticks=$ticks")
                    return
                }
                if (cur != null && !cur.isDestroyed) {
                    scanSettingsDetailActivity(cur, "watchdog")
                } else {
                    scanSettingsDetailWindows("watchdog")
                }
            } catch (_: Throwable) {}
            handler.postDelayed({ tick() }, 2_500L)
        }
        handler.postDelayed({ tick() }, 2_500L)
    }

    /** 窗口根兜底扫描（v2.30）：详情 Activity 已销毁/重建、ref
     *  失效时，扫本进程全部窗口根，认「左/右/充电盒」标签结构
     *  的电量控件。身份靠新鲜权威态：白名单里 conn3 最新且新鲜
     *  的那台才补，认不准不补、防误补其他设备页。 */
    private fun scanSettingsDetailWindows(from: String): Boolean {
        try {
            // 身份门（v2.31）：近 10 分钟没在认得的详情页见过电量
            // 控件就不扫窗口——旧版按权威态最新鲜设备填任何带
            // 左/右/充电盒标签的窗口，打开另一台耳机详情页会误填
            if (settingsDetailSeenAtMs == 0L ||
                SystemClock.elapsedRealtime() - settingsDetailSeenAtMs > 600_000L) {
                lg("settings windows scan from=$from no-detail-seen")
                return false
            }
            refreshConfig()
            val nowMs = System.currentTimeMillis()
            var mac: String? = null
            var bestTs = -1L
            val detailMac = settingsDetailMac
            if (detailMac != null && detailMac in config.whitelist) {
                val st = config.conn3For(detailMac)
                if (st != null && ConnAuthority.fresh(st, nowMs)) mac = detailMac
            }
            if (mac == null) for (m in config.whitelist) {
                val st = config.conn3For(m) ?: continue
                if (ConnAuthority.fresh(st, nowMs) && st.tsMs > bestTs) {
                    bestTs = st.tsMs
                    mac = m
                }
            }
            if (mac == null) {
                lg("settings windows scan from=$from no-fresh-auth")
                return false
            }
            for (root in allWindowRoots()) {
                if (!root.isAttachedToWindow) continue
                val views = settingsDetailViews(root)
                if (views.all { it == null }) continue
                // 不在这里刷新 seen（审计修正）：窗口扫描身份靠权威态
                // 猜测，刷新 seen 会自我续命、离开详情页后仍误填
                val texts = views.map { it?.get() }
                lg("settings windows scan from=$from mac=$mac texts=$texts")
                val localSix = SettingsBattery.sixFromDetail(
                    SettingsBattery.rawFromText(texts[0]),
                    SettingsBattery.rawFromText(texts[1]),
                    SettingsBattery.rawFromText(texts[2]),
                    texts[0], texts[1], texts[2],
                )
                applySettingsDetailFill(views, mac, localSix, "windows-$from")
                return true
            }
            lg("settings windows scan from=$from mac=$mac no-views")
        } catch (t: Throwable) {
            lge("settings windows scan failed", t)
        }
        return false
    }

    private fun hookSettingsBattery(cl: ClassLoader) {
        // v2.16：v2.15 只 hook updateUi/initBatteryDefault/onDeviceDisconnectted，
        // 真机诊断 detail=3 装上但全程无 detail: 判定行——这三个入口在
        // 详情页打开时不一定被调用（初始「-」是布局默认值，右耳真实值走
        // onBatteryChanged 广播回调，initBatteryDefault 只在特定分支调）。
        // 补齐必经入口：构造器（Fragment.onResume 每次创建）、
        // onBatteryChanged 全部重载、Fragment.onResume（页面可见必经，
        // 读 mMiuiHeadsetBattery 字段调度补值）。
        val entryNames = setOf(
            "updateUi", "initBatteryDefault", "onDeviceDisconnectted", "onBatteryChanged",
        )
        var n = hookAll(cl, "com.android.settings.bluetooth.tws.MiuiHeadsetBattery",
            { m -> m.name in entryNames },
            { m ->
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        chain.thisObject?.let { scheduleSettingsDetailFill(it, m.name) }
                        return result
                    }
                }
            })
        // 构造器：实例一创建就调度（字段在构造器内赋值，proceed 后读）
        try {
            val cls = Class.forName(
                "com.android.settings.bluetooth.tws.MiuiHeadsetBattery", false, cl)
            for (ctor in cls.declaredConstructors) {
                try {
                    hook(ctor).intercept(object : XposedInterface.Hooker {
                        override fun intercept(chain: XposedInterface.Chain): Any? {
                            val result = chain.proceed(chain.args.toTypedArray())
                            chain.thisObject?.let { scheduleSettingsDetailFill(it, "ctor") }
                            return result
                        }
                    })
                    n++
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        // Fragment.onResume：详情页可见必经，兜底全部入口
        n += hookAll(cl, "com.android.settings.bluetooth.MiuiHeadsetFragment",
            { m -> m.name == "onResume" && m.parameterTypes.isEmpty() },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            val frag = chain.thisObject
                            val battery = frag?.let { findFieldValue(it, "mMiuiHeadsetBattery") }
                            if (battery != null) {
                                scheduleSettingsDetailFill(battery, "fragment-onResume")
                            }
                        } catch (t: Throwable) {
                            lge("settings detail fragment schedule failed", t)
                        }
                        return result
                    }
                }
            })
        // v2.17 必经汇合点兜底：真机 detail=8 全装上仍无 detail:invoked，
        // 详情入口 hook 可能根本没被调用（页面已开着/入口路径不同）。
        // hook Activity.onResume/onCreate（设置进程内），只认
        // MiuiHeadsetActivity（含子类），扫 decorView 三个电量 TextView
        // id 补值；身份从 Intent DEVICE/bluetoothaddress/mDevice 字段确认，
        // 确认不了不补、防误补其他设备页。
        n += hookAll(cl, "android.app.Activity",
            { m -> (m.name == "onResume" || m.name == "onCreate" || m.name == "onPause") &&
                m.parameterTypes.size <= 1 },
            { m ->
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            val act = chain.thisObject as? android.app.Activity
                            if (act != null && isHeadsetActivity(act)) {
                                if (m.name == "onPause") {
                                    settingsDetailForeground = false
                                } else {
                                    settingsDetailForeground = true
                                    settingsDetailActivityRef = WeakReference(act)
                                    scheduleSettingsDetailActivityScan(act, "activity-${m.name}")
                                    startSettingsDetailWatchdog(act)
                                }
                            } else if (act != null && m.name == "onResume") {
                                // 其他页面到前台：详情页已不在前台
                                settingsDetailForeground = false
                                // 诊断：详情页重建后到底是哪个 Activity
                                // 在前台（v2.30 ref 失效后零捕获）
                                lg("settings activity onResume ${act.javaClass.name}")
                            }
                        } catch (t: Throwable) {
                            lge("settings detail activity schedule failed", t)
                        }
                        return result
                    }
                }
            })
        // v2.18 渲染必经兜底：hook TextView.setText(CharSequence)，只认
        // 详情页三个电量控件 id 且文本为「-」/百分比时，调度 Activity
        // 扫描补值（身份确认不了不补）。我们补的「N%断」不匹配触发
        // 条件，不会自循环；扫描调度 2 秒节流防渲染风暴。
        n += hookAll(cl, "android.widget.TextView",
            { m -> m.name == "setText" && m.parameterTypes.size == 1 &&
                m.parameterTypes[0] == CharSequence::class.java },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        // 快速短路：详情页不在前台时零开销（设置日常使用
                        // 每条 setText 只多读一个 volatile）；节流窗内同样短路，
                        // 不走 Context 链与类名比对。文本判定不用正则：
                        // 先卡长度（「-」或「N%」最长 4），再逐字查数字。
                        // fg 被其他页面 onResume 清掉、详情 Activity
                        // 已销毁时，近 10 分钟在窗口里见过详情控件也
                        // 放行到节流判定（v2.30），日常零开销不变
                        if (!settingsDetailForeground &&
                            SystemClock.elapsedRealtime() - settingsDetailSeenAtMs > 600_000L
                        ) return result
                        try {
                            val now = SystemClock.elapsedRealtime()
                            if (now - settingsTextScanAtMs < 2_000L) return result
                            val text = (chain.args.firstOrNull() as? CharSequence)
                                ?.toString()?.trim() ?: return result
                            val isBatteryText = text == "-" ||
                                (text.length in 2..4 && text.endsWith("%") &&
                                    text.dropLast(1).all { it.isDigit() })
                            if (!isBatteryText) return result
                            // 自己写的文本不触发兜底扫描（v2.31 双刷新去重）
                            if (settingsOwnTexts?.second?.contains(text) == true) return result
                            val tv = chain.thisObject as? TextView ?: return result
                            val act = activityOf(tv.context)
                            if (act != null && isHeadsetActivity(act)) {
                                settingsTextScanAtMs = now
                                scheduleSettingsDetailActivityScan(act, "textview-setText")
                            } else if (settingsDetailSeenAtMs != 0L) {
                                // 详情页不在认得的 Activity 里（重建/
                                // 插件页）：延时扫窗口根补值
                                settingsTextScanAtMs = now
                                android.os.Handler(android.os.Looper.getMainLooper())
                                    .postDelayed({
                                        scanSettingsDetailWindows("textview-setText")
                                    }, 400L)
                            }
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
        lg("settings hooks installed detail=$n list=removed pkg=$targetPackage proc=${processName()}")
        // 安装结果回传诊断+心跳（appContext 可能还没就绪，延后一拍再发；
        // 发不出去不记节流，详情页首次补值判定还会再报）
        Thread {
            try {
                repeat(15) {
                    Thread.sleep(2_000L)
                    ensureConfigBus()
                    if (appContext != null) {
                        refreshConfig(force = true)
                        reportSettingsDiag("installed detail=$n list=removed", force = true)
                        return@Thread
                    }
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "mcf-settings-diag" }.start()
    }

    private fun isHeadsetActivity(act: android.app.Activity): Boolean {
        var cls: Class<*>? = act.javaClass
        while (cls != null) {
            // MiuiHeadsetActivityPlugin 是插件入口变体（manifest 实证同为
            // singleInstance），一并认，身份仍靠 Intent 地址确认白名单。
            if (cls.name == "com.android.settings.bluetooth.MiuiHeadsetActivity" ||
                cls.name == "com.android.settings.bluetooth.MiuiHeadsetActivityPlugin"
            ) return true
            cls = cls.superclass
        }
        return false
    }

    /** Activity 视图树扫描调度（v2.17 必经汇合点兜底）。 */
    private fun scheduleSettingsDetailActivityScan(act: android.app.Activity, from: String) {
        val gen = settingsScanGen.incrementAndGet()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // 插件内容异步加载+权威态闸门/同步滞后，8 秒晚段兜底；
        // 新调度作废旧段不叠加（看门狗另行周期重扫，不受代际影响）
        for (delay in longArrayOf(60L, 400L, 1_200L, 4_000L, 8_000L)) {
            handler.postDelayed({
                if (gen == settingsScanGen.get()) {
                    // Activity 已销毁（插件跳板/重建）就扫窗口根，
                    // 不把文本写进死树（v2.30 诊断 applied 写死树）
                    if (act.isDestroyed) scanSettingsDetailWindows(from)
                    else scanSettingsDetailActivity(act, from)
                }
            }, delay)
        }
    }

    /** 扫 MiuiHeadsetActivity 的 decorView 三个电量 TextView 补值。
     *  身份从 Intent DEVICE/bluetoothaddress/mDevice 字段确认白名单，
     *  确认不了不补。 */
    private fun scanSettingsDetailActivity(act: android.app.Activity, from: String) {
        try {
            lg("settings detail scan from=$from fg=$settingsDetailForeground destroyed=${act.isDestroyed}")
            refreshConfig()
            val addresses = ArrayList<String?>()
            try {
                val dev = act.intent?.getParcelableExtra<BluetoothDevice>(
                    "android.bluetooth.device.extra.DEVICE")
                addresses.add(dev?.address)
                addresses.add(
                    dev?.javaClass?.getMethod("getIdentityAddress")?.invoke(dev) as? String)
            } catch (_: Throwable) {}
            try { addresses.add(act.intent?.getStringExtra("bluetoothaddress")) }
            catch (_: Throwable) {}
            try {
                val dev = findFieldValue(act, "mDevice") as? BluetoothDevice
                addresses.add(dev?.address)
                addresses.add(
                    dev?.javaClass?.getMethod("getIdentityAddress")?.invoke(dev) as? String)
            } catch (_: Throwable) {}
            val mac = EarphoneBattery.matchedMac(addresses, config.whitelist)
            if (mac != null) {
                settingsDetailMac = mac
                settingsDetailSeenAtMs = SystemClock.elapsedRealtime()
            }
            if (mac == null) {
                reportSettingsDiag("detail:activity-not-whitelisted from=$from addrs=$addresses")
                return
            }
            val root = act.window?.decorView ?: run {
                reportSettingsDiag("detail:activity-no-decor mac=$mac from=$from")
                return
            }
            // decorView 优先；找不到控件再扫本进程全部窗口根（v2.20）
            var views = settingsDetailViews(root)
            if (views.all { it == null }) {
                for (r in allWindowRoots()) {
                    if (r === root) continue
                    val v2 = settingsDetailViews(r)
                    if (v2.any { it != null }) { views = v2; break }
                }
            }
            if (views.all { it == null }) {
                reportSettingsDiag("detail:activity-no-views mac=$mac from=$from")
                return
            }
            val texts = views.map { it?.get() }
            val localSix = SettingsBattery.sixFromDetail(
                SettingsBattery.rawFromText(texts[0]),
                SettingsBattery.rawFromText(texts[1]),
                SettingsBattery.rawFromText(texts[2]),
                texts[0], texts[1], texts[2],
            )
            applySettingsDetailFill(views, mac, localSix, from)
        } catch (t: Throwable) {
            lge("settings detail activity scan failed", t)
        }
    }

    /** 通用文本控件引用（v2.20）：真机 decorView 扫出零个
     *  android.widget.TextView，文本控件可能是 Miuix 自定义类
     *  （不继承 TextView）。凡有 getText()/setText(CharSequence)
     *  的 View 都认，读写走反射。 */
    private class SettingsTextRef(
        val view: View,
        val get: () -> String?,
        val set: (String) -> Unit,
    )

    // v2.21 根因修复：此前用 ConcurrentHashMap.getOrPut 缓存，
    // 非文本控件算出 null 后 put 抛 NPE（ConcurrentHashMap 不许
    // null 值），遍历在 decorView 根节点就中断——census 只数根、
    // 候选清单异常、补值扫描零控件。改 synchronized HashMap 允许存
    // null（负缓存），get/set 反射调用也各自兜底不炸遍历。
    private val settingsTextMethodCache =
        HashMap<Class<*>, Pair<java.lang.reflect.Method, java.lang.reflect.Method>?>()

    private fun textRefOf(v: View): SettingsTextRef? {
        if (v is TextView) return SettingsTextRef(v, { v.text?.toString() }, { v.text = it })
        val pair = synchronized(settingsTextMethodCache) {
            if (settingsTextMethodCache.containsKey(v.javaClass)) {
                settingsTextMethodCache[v.javaClass]
            } else {
                val computed = try {
                    val g = v.javaClass.getMethod("getText")
                    val s = v.javaClass.getMethod("setText", CharSequence::class.java)
                    if (CharSequence::class.java.isAssignableFrom(g.returnType)) g to s else null
                } catch (_: Throwable) { null }
                settingsTextMethodCache[v.javaClass] = computed
                computed
            }
        } ?: return null
        return SettingsTextRef(
            v,
            { try { (pair.first.invoke(v) as? CharSequence)?.toString() }
              catch (_: Throwable) { null } },
            { try { pair.second.invoke(v, it) } catch (_: Throwable) {} },
        )
    }

    /** 收集视图树全部文本控件（先序）及父容器标识。
     *  遍历走 ViewTreeWalk 通用实现（v2.21，与 census 共用，
     *  逐层下钻、单节点异常不中断整棵树）。 */
    private fun collectTextRefs(root: View): Pair<List<SettingsTextRef>, List<Int>> {
        val views = ArrayList<SettingsTextRef>()
        val parents = ArrayList<Int>()
        val parentIds = HashMap<View, Int>()
        val nodes = ViewTreeWalk.preorder(root) { v ->
            if (v is ViewGroup) {
                (0 until v.childCount).mapNotNull { v.getChildAt(it) }
            } else emptyList()
        }
        for ((v, parent) in nodes) {
            val ref = try { textRefOf(v) } catch (_: Throwable) { null } ?: continue
            if (ref.get() != null) {
                views.add(ref)
                parents.add(parent?.let { parentIds.getOrPut(it) { parentIds.size } } ?: -1)
            }
        }
        return views to parents
    }

    /** 详情页电量控件定位：id 第一优先（离机包 id 实证存在），
     *  真机 no-views 说明运行时 id 对不上，缺槽改按标签文本定位
     *  （headsetlayout.xml 实证：左/右/充电盒标签与数值同父容器）。 */
    private fun settingsDetailViews(root: View): List<SettingsTextRef?> {
        val res = root.context.resources
        val pkg = root.context.packageName
        val byId = listOf("leftBattery", "rightBattery", "boxBattery").map { name ->
            val id = res.getIdentifier(name, "id", pkg)
            if (id == 0) null else root.findViewById<View>(id)?.let { textRefOf(it) }
        }.toMutableList()
        if (byId.any { it == null }) {
            try {
                val (refs, parents) = collectTextRefs(root)
                val located = SettingsBattery.locateByLabels(
                    refs.map { it.get().orEmpty() }, parents)
                for (i in 0..2) {
                    if (byId[i] == null) byId[i] = located[i]?.let { refs[it] }
                }
            } catch (_: Throwable) {}
        }
        return byId
    }

    /** 本进程全部窗口根视图（v2.20）：详情内容可能不在 Activity
     *  decorView 里（插件窗口/独立窗口），扫全部窗口找电量标签。 */
    private fun allWindowRoots(): List<View> = try {
        val wmg = Class.forName("android.view.WindowManagerGlobal")
        val inst = wmg.getMethod("getInstance").invoke(null)
        val field = wmg.getDeclaredField("mViews").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(inst) as? List<View>)?.toList().orEmpty()
    } catch (_: Throwable) { emptyList() }

    /** 详情页电量区补值（主线程，渲染落地后执行）。 */
    private fun fillSettingsDetail(self: Any) {
        try {
            refreshConfig()
            val device = findFieldValue(self, "mDevice") as? BluetoothDevice
            val addresses = ArrayList<String?>()
            try { addresses.add(device?.address) } catch (_: Throwable) {}
            try {
                addresses.add(
                    device?.javaClass?.getMethod("getIdentityAddress")?.invoke(device) as? String,
                )
            } catch (_: Throwable) {}
            val mac = EarphoneBattery.matchedMac(addresses, config.whitelist)
            if (mac == null) {
                reportSettingsDiag("detail:not-whitelisted")
                return
            }
            val root = (findFieldValue(self, "mRootView") as? WeakReference<*>)
                ?.get() as? View ?: run {
                reportSettingsDiag("detail:no-root mac=$mac")
                return
            }
            // v2.27：mRootView 可能是页面重建后已脱离窗口的旧根，文本
            // 写进去可见页面不变。未 attach 就改走 Activity 扫描（新鲜
            // decorView），诊断区分补了被覆盖/写进旧树。
            if (!root.isAttachedToWindow) {
                val act = settingsDetailActivityRef?.get()
                reportSettingsDiag(
                    "detail:root-detached mac=$mac fallback=${act != null}")
                if (act != null) scanSettingsDetailActivity(act, "battery-object-detached")
                return
            }
            val views = settingsDetailViews(root)
            if (views.all { it == null }) {
                reportSettingsDiag("detail:no-views mac=$mac")
                return
            }
            fun rawField(name: String): Int? =
                (findFieldValue(self, name) as? Number)?.toInt()
            val localSix = SettingsBattery.sixFromDetail(
                rawField("mLeftBattery"), rawField("mRightBattery"), rawField("mBoxBattery"),
                views[0]?.get(), views[1]?.get(), views[2]?.get(),
            )
            applySettingsDetailFill(views, mac, localSix, "battery-object")
        } catch (t: Throwable) {
            lge("settings detail fill failed", t)
        }
    }

    /** 详情补值共同判定+落文本（权威连接态优先，部分照补、全断联 keep 门控）。 */
    private fun applySettingsDetailFill(
        views: List<SettingsTextRef?>, mac: String, localSix: List<Int>, from: String,
    ) {
        // seen 只在 Activity 身份确认处刷新（审计修正）
        val auth = config.conn3For(mac)
        val nowMs = System.currentTimeMillis()
        // v2.28 剔除自己写过的纯百分比：权威态新鲜且该槽断开、页面
        // 文本正是自己上一轮写的「N%」时，本地槽按无效处理，让
        // 权威态裁决补「断」；系统自己写的真实值不受影响
        val own = settingsOwnTexts?.takeIf { it.first == mac }?.second
        val effLocalSix = if (auth != null && ConnAuthority.fresh(auth, nowMs) && own != null) {
            val authByView = listOf(auth.left, auth.right, auth.box) // [左,右,盒]
            val sixIdx = listOf(1, 2, 0)
            val out = localSix.toMutableList()
            for (i in 0..2) {
                val cur = views[i]?.get()
                if (authByView[i] !in 0..100 && cur != null && cur == own[i] &&
                    cur.matches(Regex("\\d+%"))) {
                    out[sixIdx[i]] = -1
                }
            }
            out
        } else localSix
        // 本地文本真实槽优先（v2.27）：开盖后系统先写真实值、权威态
        // 滞后仍部分连接时，不许把真实槽压回 -1 再补「断」
        val (mergedSix, connStateSrc) =
            ConnAuthority.mergeSix(effLocalSix, auth, nowMs, localRealWins = true)
        val anyReal = mergedSix.take(3).any { it in 0..100 }
        val (frameworkConn, frameworkSrc) =
            if (ConnAuthority.fresh(auth, nowMs) || anyReal) {
                null to "skipped"
            } else {
                fusionConnectedDetail(mac)
            }
        val localConn = if (anyReal) true
            else SettingsBattery.resolveConnected(frameworkConn, null)
        val effConnected = ConnAuthority.connected(auth, nowMs, localConn).first
        val connSrc = when {
            ConnAuthority.fresh(auth, nowMs) -> connStateSrc
            anyReal -> "local-real-slot"
            else -> frameworkSrc
        }
        val (texts, reason) = SettingsBattery.detailTexts(
            mergedSix,
            parseTripleCsv(config.battery3For(mac)),
            whitelisted = true,
            batterySync = config.batterySync,
            connected = effConnected,
            batteryKeep = config.batteryKeep,
            seenMask = ConnAuthority.seenMask(auth, nowMs),
            localSix = effLocalSix,
            // 纯「N%」只写权威确认真实的槽（v2.28）；权威不新鲜时
            // 合并六元表即本地表，传全真实不误伤系统自己渲染的值
            authRealMask = if (auth != null && ConnAuthority.fresh(auth, nowMs)) {
                auth.realMask
            } else 0b111,
        )
        var applied = 0
        if (texts != null) {
            for (i in 0..2) {
                val text = texts[i] ?: continue
                val ref = views[i] ?: continue
                // 已是目标文本就不重复 setText（免触发重排与 setText 兜底）
                if (ref.get() != text) {
                    ref.set(text)
                    applied++
                }
            }
            // 记下自己写的文本，下一轮扫描读回不算本地真实（v2.28）
            val prevOwn = settingsOwnTexts?.takeIf { it.first == mac }?.second
            settingsOwnTexts = mac to (0..2).map { i -> texts[i] ?: prevOwn?.getOrNull(i) }
        }
        // 诊断带权威态原值/seen/年龄+落文本后回读：区分没触发重扫
        // （无此行）、触发了判定不补（reason=no-fill+auth/seen）、
        // 补了被系统渲染覆盖（applied>0 但下一轮 readback 变回「-」）
        val authDesc = auth?.let {
            "l${it.left}r${it.right}b${it.box} seen=${it.seenMask} ageMs=${nowMs - it.tsMs}"
        } ?: "none"
        val readback = views.map { it?.get() }
        reportSettingsDiag(
            "detail:$reason mac=$mac conn=$effConnected connSrc=$connSrc " +
                "connState=$connStateSrc auth=$authDesc localSix=$localSix " +
                "applied=$applied readback=$readback from=$from",
        )
        lg("settings detail battery $mac: texts=$texts applied=$applied from=$from")
    }

    /** 从 MiEarphoneDeviceInfo 收集全部地址（getAddress + BLE/EDR 双地址）。 */
    private fun earphoneAddresses(deviceInfo: Any?): List<String?> {
        if (deviceInfo == null) return emptyList()
        val out = ArrayList<String?>()
        try {
            out.add(deviceInfo.javaClass.getMethod("getAddress").invoke(deviceInfo) as? String)
        } catch (_: Throwable) {}
        val ext = findFieldValue(deviceInfo, "mBluetoothDeviceExt")
        if (ext != null) {
            for (m in listOf("getBleAddress", "getEdrAddress", "getAddress")) {
                try {
                    out.add(ext.javaClass.getMethod(m).invoke(ext) as? String)
                } catch (_: Throwable) {}
            }
        }
        return out
    }

    @Volatile private var earphoneModelReflectFailed = false

    /** 当前活跃设备模型（DeviceManagerExtKt.getInstance(Companion) 反射链）。 */
    private fun earphoneCurrentModel(cl: ClassLoader): Any? {
        return try {
            earphoneModelReflectFailed = false
            val dmCls = Class.forName("com.mi.earphone.device.manager.export.DeviceManager", false, cl)
            val companion = dmCls.getField("Companion").get(null)
            val extKt = Class.forName("com.mi.earphone.device.manager.export.DeviceManagerExtKt", false, cl)
            val mgr = extKt.getMethod("getInstance", companion.javaClass).invoke(null, companion)
            mgr?.javaClass?.getMethod("getCurrentActiveDeviceModel")?.invoke(mgr)
        } catch (_: Throwable) {
            earphoneModelReflectFailed = true
            null
        }
    }

    /** 当前设备连接态：优先耳机 app 自己的 isDeviceConnected，
     *  拿不到再退回框架连接态（fusionConnected），再不行未知。 */
    private fun earphoneConnected(cl: ClassLoader, mac: String): Boolean? {
        val model = earphoneCurrentModel(cl)
        if (model != null) {
            try {
                val v = model.javaClass.getMethod("isDeviceConnected").invoke(model) as? Boolean
                if (v != null) return v
            } catch (_: Throwable) {}
        }
        return fusionConnected(mac)
    }

    /** 当前设备白名单 MAC（dealVisible 拦截用）：模型地址全查，
     *  查不到退回最近一次电量事件的设备。 */
    private fun earphoneCurrentMac(cl: ClassLoader): String? {
        val model = earphoneCurrentModel(cl)
        if (model != null) {
            val addrs = ArrayList<String?>()
            try {
                addrs.add(model.javaClass.getMethod("getAddress").invoke(model) as? String)
            } catch (_: Throwable) {}
            val info = try {
                model.javaClass.getMethod("getDeviceInfo").invoke(model)
            } catch (_: Throwable) { null }
            addrs.addAll(earphoneAddresses(info))
            EarphoneBattery.matchedMac(addrs, config.whitelist)?.let { return it }
            // 当前模型存在但不是白名单设备：不许回退上一台（审计修正，
            // 切到非白名单耳机后会拿旧设备电量填当前容器）
            return null
        }
        // 反射链全灭时不回退上一台：切设备后会拿旧 mac 误填（v2.36）；
        // 模型真为 null（无活跃设备）才回退最近事件设备
        if (earphoneModelReflectFailed) return null
        return earphoneLastMac
    }

    /** 补值判定（与融合中心一致）：返回填充结果与原因码。 */
    private fun earphoneFill(mac: String?, six: List<Int>, connected: Boolean?):
        Pair<FusionBatteryFill.Result?, String> {
        if (!config.batterySync) return null to "sync-off"
        if (mac == null) return null to "not-whitelisted"
        val kept = parseTripleCsv(config.battery3For(mac)) ?: return null to "no-kept:$mac"
        // 权威连接态优先（v2.14）：同融合/设置，部分连接不误判全断联
        val auth = config.conn3For(mac)
        val nowMs = System.currentTimeMillis()
        val (mergedSix, connStateSrc) = ConnAuthority.mergeSix(six, auth, nowMs, localRealWins = true)
        val effConnected = ConnAuthority.connected(auth, nowMs, connected).first
        val filled = FusionBatteryFill.fill(
            mergedSix, kept, whitelisted = true,
            batterySync = true, connected = effConnected,
            batteryKeep = config.batteryKeep,
            seenMask = ConnAuthority.seenMask(auth, nowMs),
        ) ?: return null to "no-fill:$mac six=$mergedSix conn=$effConnected " +
            "keep=${config.batteryKeep} connState=$connStateSrc"
        return filled to "filled:$mac mask=${filled.filledMask} v=${filled.values} " +
            "connState=$connStateSrc"
    }

    /** 用填充值重渲染电量区并标「断」：构造 BatteryInfo 调私有 setView，
     *  dealVisible 字段置 true 防 setChargingView 末尾藏区，最后强制可见。 */
    private fun earphoneApplyFill(container: View, filled: FusionBatteryFill.Result): Int {
        val v = filled.values // [盒,左,右,盒充,左充,右充]
        try {
            val biCls = Class.forName(
                "com.mi.earphone.settings.ui.battery.BatteryInfo", false,
                container.javaClass.classLoader,
            )
            val bi = biCls.getConstructor(
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            ).newInstance(v[1], v[2], v[0], v[4] != 0, v[5] != 0, v[3] != 0)
            // 先解析 setView（走父类链）再改字段：旧版字段先置 true、
            // setView 失败不回滚，留半成品空电量区（v2.36）
            var setView: java.lang.reflect.Method? = null
            var sc: Class<*>? = container.javaClass
            while (sc != null && setView == null) {
                try { setView = sc.getDeclaredMethod("setView", biCls) }
                catch (_: Throwable) { sc = sc.superclass }
            }
            if (setView == null) return 0
            setView.isAccessible = true
            var visField: java.lang.reflect.Field? = null
            var prevVis = false
            var cls: Class<*>? = container.javaClass
            while (cls != null) {
                try {
                    val f = cls.getDeclaredField("dealVisible")
                    f.isAccessible = true
                    prevVis = f.getBoolean(container)
                    f.setBoolean(container, true)
                    visField = f
                    break
                } catch (_: Throwable) { cls = cls.superclass }
            }
            try {
                setView.invoke(container, bi)
            } catch (t: Throwable) {
                try { visField?.setBoolean(container, prevVis) } catch (_: Throwable) {}
                throw t
            }
        } catch (t: Throwable) {
            lge("earphone apply fill failed", t)
            return 0
        }
        container.visibility = View.VISIBLE
        val ids = listOf(
            "chargeLPercentView", "chargeRPercentView", "chargeBoxPercentView",
        )
        val marked = fusionMarkPercentTexts(container, ids, filled.filledMask)
        // setView 可能异步落地文本，下一帧再标一次（幂等，已标跳过）
        if (filled.filledMask != 0) {
            container.post {
                try { fusionMarkPercentTexts(container, ids, filled.filledMask) }
                catch (_: Throwable) {}
            }
        }
        return marked
    }

    /** 开盖真实值刷新（v2.26）：补值判定不成立但权威态新鲜且三槽
     *  全真实时，用权威值重渲染撤掉之前补的「断」。旧版 fill 返回
     *  null 就撒手，app 原渲染又因数据未变不重画，断联旧值定格，
     *  只有拿出耳机+重开 app 才刷新。返回是否已刷新。 */
    private fun earphoneRefreshReal(container: View, mac: String?, six: List<Int>): Boolean {
        if (mac == null || !config.batterySync) return false
        val auth = config.conn3For(mac)
        val nowMs = System.currentTimeMillis()
        if (!ConnAuthority.fresh(auth, nowMs)) return false
        val (mergedSix, src) = ConnAuthority.mergeSix(six, auth, nowMs, localRealWins = true)
        if ((0..2).any { mergedSix[it] !in 0..100 }) return false
        earphoneContainerRef = WeakReference(container)
        earphoneApplyFill(container, FusionBatteryFill.Result(mergedSix, 0))
        lg("earphone battery auth-real refresh $mac v=$mergedSix connState=$src")
        reportEarphoneDiag("auth-real-refresh:$mac v=$mergedSix connState=$src")
        return true
    }

    /** 配置广播到达后主动重判定（耳机 app）：开盖事件不一定触发
     *  onBatteryChanged，权威态随配置到达时补一轮渲染。 */
    private fun earphoneReapplyFromConfig() {
        val container = earphoneContainerRef?.get() ?: return
        container.post {
            try {
                val mac = earphoneLastMac ?: return@post
                val six = earphoneLastSix ?: listOf(-1, -1, -1, 0, 0, 0)
                val allInvalid = (0..2).all { six[it] !in 0..100 }
                val connected = if (allInvalid) {
                    earphoneConnected(container.javaClass.classLoader, mac)
                } else null
                val (filled, reason) = earphoneFill(mac, six, connected)
                if (filled != null) {
                    val marked = earphoneApplyFill(container, filled)
                    reportEarphoneDiag("config-sync $reason marked=$marked")
                } else if (!earphoneRefreshReal(container, mac, six)) {
                    reportEarphoneDiag("config-sync $reason")
                }
            } catch (t: Throwable) {
                lge("earphone config reapply failed", t)
            }
        }
    }

    private fun hookEarphoneBattery(cl: ClassLoader) {
        val nData = hookAll(cl, "com.mi.earphone.settings.ui.battery.BatteryInfoContainer",
            { m -> m.name == "onBatteryChanged" && m.parameterTypes.size == 1 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        // 先走原逻辑：连接时显示完全不碰，断联时它会把电量区
                        // 藏掉，随后我们再填充覆盖
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            refreshConfig()
                            val info = chain.args.getOrNull(0)
                            val deviceInfo = info?.let {
                                try {
                                    it.javaClass.getMethod("getMiEarphoneDeviceInfo").invoke(it)
                                } catch (_: Throwable) { null }
                            }
                            val mac = EarphoneBattery.matchedMac(
                                earphoneAddresses(deviceInfo), config.whitelist,
                            )
                            // infoList -> 三槽读数（index 0=左 1=右 2=盒）
                            var l: Int? = null; var r: Int? = null; var b: Int? = null
                            var lc = false; var rc = false; var bc = false
                            val list = info?.let {
                                try {
                                    it.javaClass.getMethod("getInfoList").invoke(it) as? List<*>
                                } catch (_: Throwable) { null }
                            }
                            if (list != null) {
                                for (e in list) {
                                    if (e == null) continue
                                    val idx = try {
                                        (e.javaClass.getMethod("getIndex").invoke(e) as? Number)?.toInt()
                                    } catch (_: Throwable) { null } ?: continue
                                    val volt = try {
                                        (e.javaClass.getMethod("getVoltage").invoke(e) as? Number)?.toInt()
                                    } catch (_: Throwable) { null }
                                    val charge = try {
                                        e.javaClass.getMethod("isCharge").invoke(e) as? Boolean
                                    } catch (_: Throwable) { null } ?: false
                                    when (idx) {
                                        0 -> { l = volt; lc = charge }
                                        1 -> { r = volt; rc = charge }
                                        2 -> { b = volt; bc = charge }
                                    }
                                }
                            }
                            val six = EarphoneBattery.six(l, r, b, lc, rc, bc)
                            if (mac != null) {
                                earphoneLastSix = six
                                earphoneLastMac = mac
                                (chain.thisObject as? View)?.let {
                                    earphoneContainerRef = WeakReference(it)
                                }
                            }
                            val allInvalid = (0..2).all { six[it] !in 0..100 }
                            val connected = if (allInvalid && mac != null) {
                                earphoneConnected(cl, mac)
                            } else null
                            val (filled, reason) = earphoneFill(mac, six, connected)
                            if (filled == null) {
                                val c = chain.thisObject as? View
                                if (c == null || !earphoneRefreshReal(c, mac, six)) {
                                    reportEarphoneDiag(reason)
                                }
                                return result
                            }
                            val container = chain.thisObject as? View ?: return result
                            earphoneContainerRef = WeakReference(container)
                            val marked = earphoneApplyFill(container, filled)
                            lg("earphone battery filled $mac mask=${filled.filledMask} marked=$marked")
                            reportEarphoneDiag("$reason marked=$marked")
                        } catch (t: Throwable) {
                            lge("earphone onBatteryChanged hook failed", t)
                        }
                        return result
                    }
                }
            })
        // 片段刷新按连接态 dealVisible(false) 会把刚补的显示藏回去：
        // 补值成立时改 true 并重新填充；不成立（骨传导/非白名单/开关关）
        // 原样放行。
        val nVis = hookAll(cl, "com.mi.earphone.settings.ui.battery.BatteryInfoContainer",
            { m -> m.name == "dealVisible" && m.parameterTypes.size == 1 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val want = chain.args.getOrNull(0) as? Boolean
                        if (want != false) return chain.proceed(chain.args.toTypedArray())
                        var proceeded = false
                        try {
                            refreshConfig()
                            val mac = earphoneCurrentMac(cl)
                            val six = earphoneLastSix ?: listOf(-1, -1, -1, 0, 0, 0)
                            val allInvalid = (0..2).all { six[it] !in 0..100 }
                            val connected = if (allInvalid && mac != null) {
                                earphoneConnected(cl, mac)
                            } else null
                            val (filled, reason) = earphoneFill(mac, six, connected)
                            if (filled == null) {
                                reportEarphoneDiag("dealVisible-hide $reason")
                                proceeded = true
                                return chain.proceed(chain.args.toTypedArray())
                            }
                            proceeded = true
                            val result = chain.proceed(arrayOf<Any?>(true))
                            val container = chain.thisObject as? View
                            if (container != null) {
                                val marked = earphoneApplyFill(container, filled)
                                reportEarphoneDiag("dealVisible-keep $reason marked=$marked")
                            }
                            return result
                        } catch (t: Throwable) {
                            lge("earphone dealVisible hook failed", t)
                            if (proceeded) throw t
                        }
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
        lg("earphone hooks installed data=$nData vis=$nVis pkg=$targetPackage")
        // 安装结果回传诊断+心跳（appContext 可能还没就绪，延后一拍再发）
        Thread {
            try {
                // appContext 可能晚就绪：重试到发出去为止（最多约 30 秒），
                // 别像 v2.8 那样一发丢了就再没心跳
                repeat(15) {
                    Thread.sleep(2_000L)
                    ensureConfigBus()
                    if (appContext != null) {
                        refreshConfig(force = true)
                        reportEarphoneDiag("installed data=$nData vis=$nVis", force = true)
                        return@Thread
                    }
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; name = "mcf-earphone-diag" }.start()
    }

    // ------------------------------------------------------------ layer 1: startActivity

    private fun hookStartActivity(cl: ClassLoader) {
        val filter: (Method) -> Boolean = { m ->
            (m.name == "startActivity" || m.name == "startActivityForResult") &&
                m.parameterTypes.any { it == Intent::class.java }
        }
        val mk: (Method) -> XposedInterface.Hooker = {
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    try {
                        val intent = intentArg(chain.args)
                        if (intent != null) {
                            val raw = DeviceProbe.fromIntent(intent, sitePopup = false)
                            // 带设备信息在 connectionshare 里启动 Activity，本身就是弹窗/详情类入口：
                            // 即使该机型弹窗类名不含 fastconnect/popup 等词也按弹窗场景判定；
                            // 已配对与白名单在判定里优先放行，不会误伤正常流程。
                            val probe = if (raw.mac != null || raw.deviceName != null)
                                raw.copy(popupContext = true) else raw
                            if (probe.popupContext || probe.mac != null || probe.deviceName != null) {
                                if (decide(probe, "startActivity:${intent.component?.className ?: intent.action}") == Decision.BLOCK) {
                                    return null // 不启动弹窗 Activity
                                }
                            } else if (config.debug) {
                                // 无设备信息的普通页面跳转不干预；debug 时记录类名供后续精确适配
                                lg("startActivity pass (no device info): ${intent.component?.className ?: intent.action}")
                            }
                        }
                    } catch (_: Throwable) {}
                    return chain.proceed(chain.args.toTypedArray())
                }
            }
        }
        hookAll(cl, "android.content.ContextWrapper", filter, mk)
        hookAll(cl, "android.app.ContextImpl", filter, mk)
        hookAll(cl, "android.app.Activity", filter, mk)
    }

    // ------------------------------------------------------------ layer 2: notifications (per-device, not global)

    private fun hookNotifications(cl: ClassLoader) {
        hookAll(cl, "android.app.NotificationManager",
            { m -> m.name == "notify" || m.name == "notifyAsUser" || m.name == "notifyAsPackage" },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            val notification = chain.args.firstOrNull { it is Notification } as? Notification
                            val tag = chain.args.firstOrNull { it is String } as? String
                            if (notification != null) {
                                val raw = DeviceProbe.fromNotification(notification, tag)
                                val probe = if (raw.mac != null || raw.deviceName != null || raw.xiaomiEarbud)
                                    raw.copy(popupContext = true) else raw
                                // 没有设备信息 -> 与本模块无关，原样放行（不是全局通知拦截）
                                if (probe.mac != null || probe.deviceName != null || probe.xiaomiEarbud) {
                                    if (decide(probe, "notify:${notification.channelId}") == Decision.BLOCK) {
                                        return null // 只拦这一条快连发现通知
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }

    // ------------------------------------------------------------ layer 3: Activity.onCreate fallback

    private fun hookActivityOnCreate(cl: ClassLoader) {
        hookAll(cl, "android.app.Activity",
            { m -> m.name == "onCreate" && m.parameterTypes.size == 1 },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val result = chain.proceed(chain.args.toTypedArray())
                        try {
                            val activity = chain.thisObject as? Activity ?: return result
                            val intent = try { activity.intent } catch (_: Throwable) { null }
                            if (intent != null) {
                                val raw = DeviceProbe.fromIntent(intent, sitePopup = false)
                                val probe = if (raw.mac != null || raw.deviceName != null)
                                    raw.copy(popupContext = true) else raw
                                if (probe.popupContext && (probe.mac != null || probe.deviceName != null || probe.xiaomiEarbud)) {
                                    if (decide(probe, "onCreate:${activity.localClassName}") == Decision.BLOCK) {
                                        lg("finish popup activity ${activity.localClassName}")
                                        try { activity.finish() } catch (_: Throwable) {}
                                    } else {
                                        // 弹窗被放行（自家耳机）：按这台设备挑背景图贴进卡片
                                        applyPopupBackground(activity, probe)
                                    }
                                } else if (config.debug && (probe.mac != null || probe.deviceName != null)) {
                                    lg("activity pass ${activity.localClassName} mac=${probe.mac} name=${probe.deviceName}")
                                }
                            }
                        } catch (_: Throwable) {}
                        return result
                    }
                }
            })
    }

    // ------------------------------------------------------------ layer 4: overlay windows (WindowManager)
    //
    // 小米的耳机弹窗在不少版本里不是 Activity，而是蓝牙扩展进程直接用
    // WindowManager 加的悬浮窗（带 SYSTEM_ALERT_WINDOW），前三层够不到。
    // 这里检查窗口内容文字（设备名/MAC），判定 BLOCK 时不拒绝 addView
    // （拒绝会让应用后续 removeView/updateViewLayout 对不上账、可能崩），
    // 而是把窗口参数改成 1x1、alpha=0 再放行：账目完整，用户看不见。

    private fun collectTexts(view: View?, out: MutableList<String>, depth: Int) {
        if (view == null || depth > 8 || out.size > 64) return
        try {
            if (view is TextView) view.text?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            view.contentDescription?.toString()?.let { if (it.isNotBlank()) out.add(it) }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    if (out.size > 64) break
                    collectTexts(view.getChildAt(i), out, depth + 1)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun shrinkParams(args: Array<Any?>) {
        try {
            val lp = args.getOrNull(1) as? WindowManager.LayoutParams ?: return
            lp.width = 1
            lp.height = 1
            lp.alpha = 0f
        } catch (_: Throwable) {}
    }

    private fun hookWindowManager(cl: ClassLoader) {
        val addFilter: (Method) -> Boolean = { m ->
            m.name == "addView" && m.parameterTypes.isNotEmpty() &&
                m.parameterTypes[0] == View::class.java
        }
        val addHooker: (Method) -> XposedInterface.Hooker = {
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    var proceeded = false
                    var proceedResult: Any? = null
                    try {
                        val view = chain.args.getOrNull(0) as? View
                        if (view != null) {
                            val texts = ArrayList<String>()
                            collectTexts(view, texts, 0)
                            // 无文字且没设背景：既不可能是耳机弹窗文字、
                            // 也无背景可贴，跳过关键词/MAC 扫描
                            if (texts.isEmpty() && config.bgMap.isEmpty()) {
                                proceeded = true
                                return chain.proceed(chain.args.toTypedArray())
                            }
                            val joined = texts.joinToString(" ").lowercase()
                            val earbudish = joined.contains("buds") || joined.contains("earbud") ||
                                joined.contains("airdots") || joined.contains("flipbuds") ||
                                joined.contains("xiaomi") || joined.contains("redmi") ||
                                joined.contains("poco") || joined.contains("耳机") ||
                                joined.contains("左耳") || joined.contains("右耳") ||
                                MacUtil.extractMacs(joined).isNotEmpty()
                            val probe = enrichWithRecent(DeviceProbe.fromTexts(texts))
                            if (earbudish) {
                                if (decide(probe, "window:addView") == Decision.BLOCK) {
                                    val args = chain.args.toTypedArray()
                                    shrinkParams(args)
                                    synchronized(blockedViews) { blockedViews.add(view) }
                                    lg("window hidden mac=${probe.mac} name=${probe.deviceName}")
                                    proceeded = true
                                    return chain.proceed(args)
                                }
                                // 放行的耳机窗口：弹窗若是独立窗口/Dialog，Activity 层
                                // 够不到，就在这里给这个窗口的卡片贴背景
                                decorateRoot(view, probe.mac, view.context.applicationContext, probe.allMacs + probe.macCandidates)
                                applyFontColorForRoot(view)
                            } else if (config.bgMap.isNotEmpty()) {
                                // 改过名的耳机（如改成玩笑名）文字里没有任何耳机关键词，
                                // 窗口层此前直接放行、背景永远贴不上。用最近一次弹窗探测
                                // 的 MAC 兜底，只贴背景不参与拦截判定。
                                val macHint = probe.mac ?: latestRecentMac(15_000L)
                                if (macHint != null || config.bgMap.containsKey(FilterConfig.BG_ALL_KEY)) {
                                    decorateRoot(view, macHint, view.context.applicationContext, probe.allMacs + probe.macCandidates + lastBgExtraMacs)
                                    applyFontColorForRoot(view)
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        // proceed 已执行不许重入，但宿主异常要透传：
                        // 吞掉会让宿主以为窗口加成功、账目错位（v2.36）
                        if (proceeded) throw t
                    }
                    return chain.proceed(chain.args.toTypedArray())
                }
            }
        }
        hookAll(cl, "android.view.WindowManagerImpl", addFilter, addHooker)
        hookAll(cl, "android.view.WindowManagerGlobal", addFilter, addHooker)

        val updFilter: (Method) -> Boolean = { m ->
            m.name == "updateViewLayout" && m.parameterTypes.isNotEmpty() &&
                m.parameterTypes[0] == View::class.java
        }
        val updHooker: (Method) -> XposedInterface.Hooker = {
            object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    var proceeded = false
                    try {
                        val view = chain.args.getOrNull(0) as? View
                        val blocked = view != null && synchronized(blockedViews) { blockedViews.contains(view) }
                        if (blocked) {
                            val args = chain.args.toTypedArray()
                            shrinkParams(args)
                            proceeded = true
                            return chain.proceed(args)
                        }
                    } catch (t: Throwable) {
                        if (proceeded) throw t
                    }
                    return chain.proceed(chain.args.toTypedArray())
                }
            }
        }
        hookAll(cl, "android.view.WindowManagerImpl", updFilter, updHooker)
        hookAll(cl, "android.view.WindowManagerGlobal", updFilter, updHooker)
    }

    // ------------------------------------------------------------ layer 5: broadcast dispatch (source)
    //
    // 发现广播（ACTION_FOUND / 厂商快连广播）经 LoadedApk.ReceiverDispatcher$Args.run()
    // 分发到应用的 BroadcastReceiver。带未配对小米耳机的广播在这里判 BLOCK 就不执行
    // run()，弹窗在源头不会被触发，同时把设备记进 recent 缓存供悬浮窗层关联。
    // 有序广播（mCurOrdered）不拦，避免广播队列等超时，交给悬浮窗层处理。

    /** 反射字段缓存（类+字段名 -> Field，null=确认没有）：广播分发层
     *  每条广播都要读 mCurOrdered/mCurIntent，不缓存就是每条广播
     *  两次 getDeclaredField 全层级查找。synchronized HashMap 允许
     *  存 null 负缓存（ConcurrentHashMap 存 null 会抛 NPE，v2.21 教训）。 */
    private val fieldCache = HashMap<Pair<Class<*>, String>, java.lang.reflect.Field?>()

    private fun findFieldValue(obj: Any, name: String): Any? {
        val key = obj.javaClass to name
        val field = synchronized(fieldCache) {
            if (fieldCache.containsKey(key)) {
                fieldCache[key]
            } else {
                var found: java.lang.reflect.Field? = null
                var cls: Class<*>? = obj.javaClass
                while (cls != null && found == null) {
                    try {
                        found = cls.getDeclaredField(name).apply { isAccessible = true }
                    } catch (_: Throwable) {
                        cls = cls.superclass
                    }
                }
                fieldCache[key] = found
                found
            }
        } ?: return null
        return try { field.get(obj) } catch (_: Throwable) { null }
    }

    private fun hasField(obj: Any, name: String): Boolean {
        var cls: Class<*>? = obj.javaClass
        while (cls != null) {
            try { cls.getDeclaredField(name); return true } catch (_: Throwable) { cls = cls.superclass }
        }
        return false
    }

    private fun hookBroadcastDispatch(cl: ClassLoader) {
        hookAll(cl, "android.app.LoadedApk\$ReceiverDispatcher\$Args",
            { m -> m.name == "run" && m.parameterTypes.isEmpty() },
            {
                object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        try {
                            val self = chain.thisObject
                            if (self != null) {
                                // mCurOrdered 字段不存在（OS 改名）时 fail-open 不拦：
                                // 误拦有序广播会让队列挂到超时（v2.36）
                                if (!hasField(self, "mCurOrdered")) {
                                    return chain.proceed(chain.args.toTypedArray())
                                }
                                val ordered = findFieldValue(self, "mCurOrdered") as? Boolean ?: true
                                val intent = findFieldValue(self, "mCurIntent") as? Intent
                                // 无 extras 的广播不可能带设备信息，跳过解析
                                // （蓝牙进程广播量大，省每条的 DeviceProbe 开销）
                                if (!ordered && intent != null &&
                                    (intent.extras?.isEmpty == false || intent.dataString != null)
                                ) {
                                    val raw = DeviceProbe.fromIntent(intent, sitePopup = false)
                                    if ((raw.mac != null || raw.deviceName != null) && raw.xiaomiEarbud) {
                                        val probe = raw.copy(
                                            popupContext = true,
                                            strongDiscovery = raw.strongDiscovery || raw.bonded == false,
                                        )
                                        val (bd, breason) = decideSource(probe, "broadcast:${intent.action}")
                                        if (bd == Decision.BLOCK) {
                                            lg("broadcast blocked action=${intent.action} mac=${probe.mac} reason=$breason")
                                            // 跳过 run() 就得替它把 PendingResult 收尾，
                                            // 否则广播队列挂着等超时
                                            try {
                                                val pr = findFieldValue(self, "mPendingResult")
                                                pr?.javaClass?.getMethod("finish")?.invoke(pr)
                                            } catch (_: Throwable) {}
                                            return null
                                        }
                                    } else {
                                        remember(raw)
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                        return chain.proceed(chain.args.toTypedArray())
                    }
                }
            })
    }

    // ------------------------------------------------------------ layer 6: runtime class discovery
    //
    // 不再猜类名：枚举目标应用 dex 里的全部类，找两类真实入口——
    //  1) BluetoothLeScanner 的 ScanCallback 子类（快连扫描的源头）：
    //     onScanResult/onBatchScanResults 里是小米耳机广播就按判定吞掉，
    //     下游弹窗根本触发不了。
    //  2) 类名带 fastconnect 的类：hook 其 show/popup/dialog/notify 类方法，
    //     参数带设备且判定 BLOCK 就不执行。
    // 枚举在后台线程做，不拖进程启动；命中的类名会记进日志，可核对。

    private fun enumerateClassNames(cl: ClassLoader): List<String> {
        val names = HashSet<String>()
        try {
            val pathList = findFieldValue(cl, "pathList") ?: return emptyList()
            val elements = findFieldValue(pathList, "dexElements") as? Array<*> ?: return emptyList()
            for (el in elements) {
                if (el == null) continue
                val dexFile = findFieldValue(el, "dexFile") ?: continue
                val m = dexFile.javaClass.getMethod("entries")
                val en = m.invoke(dexFile) as? java.util.Enumeration<*> ?: continue
                while (en.hasMoreElements()) {
                    (en.nextElement() as? String)?.let { names.add(it) }
                }
            }
        } catch (_: Throwable) {}
        return names.toList()
    }

    private fun isSubclassOf(cls: Class<*>, superName: String): Boolean {
        var c: Class<*>? = cls
        var depth = 0
        while (c != null && depth < 8) {
            if (c.name == superName) return true
            for (i in c.interfaces) if (i.name == superName) return true
            c = c.superclass
            depth++
        }
        return false
    }

    private fun defaultFor(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Character.TYPE -> '\u0000'
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun hookDiscoveredClasses(cl: ClassLoader, pkg: String) {
        Thread {
            try {
                // 真目标优先：旧版 HashSet 序下真 ScanCallback/fastconnect 类
                // 可能排在 48 上限之外永远装不上
                val names = enumerateClassNames(cl).sortedBy {
                    val l = it.lowercase()
                    when {
                        l.contains("fastconnect") || l.contains("fast_connect") -> 0
                        l.endsWith("scancallback") -> 1
                        l.contains("scan") -> 2
                        else -> 3
                    }
                }
                var hooked = 0
                for (name in names) {
                    if (hooked >= 48) break
                    val lower = name.lowercase()
                    val scanish = lower.contains("scan")
                    val fastish = lower.contains("fastconnect") || lower.contains("fast_connect")
                    if (!scanish && !fastish) continue
                    val cls = try { Class.forName(name, false, cl) } catch (_: Throwable) { continue }
                    try {
                        if (isSubclassOf(cls, "android.bluetooth.le.ScanCallback")) {
                            var any = false
                            for (m in cls.declaredMethods) {
                                try {
                                    when (m.name) {
                                        "onScanResult" -> {
                                            hook(m).intercept(object : XposedInterface.Hooker {
                                                override fun intercept(chain: XposedInterface.Chain): Any? {
                                                    try {
                                                        val r = chain.args.getOrNull(1) as? android.bluetooth.le.ScanResult
                                                        val probe = DeviceProbe.fromScanResult(r)
if ((probe.mac != null || probe.deviceName != null) &&
                                                            decideSource(probe, "scanResult").first == Decision.BLOCK
                                                        ) {
                                                            return null
                                                        }
                                                    } catch (_: Throwable) {}
                                                    return chain.proceed(chain.args.toTypedArray())
                                                }
                                            })
                                            any = true
                                        }
                                        "onBatchScanResults" -> {
                                            hook(m).intercept(object : XposedInterface.Hooker {
                                                override fun intercept(chain: XposedInterface.Chain): Any? {
                                                    var proceeded = false
                                                    try {
                                                        @Suppress("UNCHECKED_CAST")
                                                        val list = chain.args.getOrNull(0) as? List<android.bluetooth.le.ScanResult>
                                                        if (list != null) {
                                                            val kept = list.filter { r ->
                                                                val probe = DeviceProbe.fromScanResult(r)
                                                                (probe.mac == null && probe.deviceName == null) ||
                                                                    decideSource(probe, "scanBatch").first != Decision.BLOCK
                                                            }
                                                            if (kept.size != list.size) {
                                                                val args = chain.args.toTypedArray()
                                                                args[0] = kept
                                                                proceeded = true
                                                                return chain.proceed(args)
                                                            }
                                                        }
                                                    } catch (t: Throwable) {
                                                        // proceed 已执行后抛错不许重入：
                                                        // 第二次会把过滤掉的陌生耳机也放行
                                                        if (proceeded) throw t
                                                    }
                                                    return chain.proceed(chain.args.toTypedArray())
                                                }
                                            })
                                            any = true
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }
                            if (any) {
                                hooked++
                                lg("hooked ScanCallback: $name")
                                log("HOOK", null, "scanCallback=$name")
                            }
                        } else if (fastish) {
                            var any = false
                            for (m in cls.declaredMethods) {
                                val mn = m.name.lowercase()
if (!(mn.contains("show") || mn.contains("popup") || mn.contains("dialog") ||
                                        mn.contains("toast") || mn.contains("notify") || mn.contains("display"))
                                ) continue
                                try {
                                    hook(m).intercept(object : XposedInterface.Hooker {
                                        override fun intercept(chain: XposedInterface.Chain): Any? {
                                            try {
                                                val probe = DeviceProbe.fromValues(true, chain.args)
                                                if ((probe.mac != null || probe.deviceName != null || probe.xiaomiEarbud) &&
                                                    decideSource(probe, "fastconnect:$name.${m.name}").first == Decision.BLOCK
                                                ) {
                                                    return defaultFor(m.returnType)
                                                }
                                            } catch (_: Throwable) {}
                                            return chain.proceed(chain.args.toTypedArray())
                                        }
                                    })
                                    any = true
                                } catch (_: Throwable) {}
                            }
                            if (any) {
                                hooked++
                                lg("hooked fastconnect class: $name")
                                log("HOOK", null, "fastconnect=$name")
                            }
                        }
                    } catch (_: Throwable) {}
                }
                lg("class scan done pkg=$pkg classes=${names.size} hooked=$hooked")
                log("SCAN", null, "pkg=$pkg classes=${names.size} hooked=$hooked")
            } catch (_: Throwable) {}
        }.start()
    }
}

/**
 * 弹窗卡片背景：把图片按「显示区域」选项（缩放 + 焦点）裁剪后画满卡片，
 * 并按卡片原来的逐角圆角裁剪。内容三种：
 * - 静态图：直接画 Bitmap；
 * - GIF：自解码帧 + 自有播放时钟（GifTimeline 管循环/播一次停/往返，
 *   速度按 speedPct 折算），不依赖系统动图Drawable的回调机制；
 * - WebP 等系统动图：AnimatedImageDrawable 作内层，回调标准转发。
 * 作卡片 background 使用，天然画在内容之下。
 */
/** 内存字节喂给 MediaExtractor / MediaMetadataRetriever 的随机访问数据源。 */
private fun mediaDataSourceFor(bytes: ByteArray): android.media.MediaDataSource =
    object : android.media.MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val n = minOf(size.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = bytes.size.toLong()

        override fun close() {}
    }

/**
 * 视频直播放器：MP4 字节常驻内存，MediaExtractor + MediaCodec（缓冲模式、无 Surface）
 * 按原视频时间戳逐帧解出 Bitmap，原帧率播放。模式：循环（放完回跳重解）/ 播一次停
 * （停在最后一帧）/ 往返（正放时缓存帧，放完用缓存倒放、正放，无限往返；缓存超限
 * 退化为循环）。速度按 speedPct 缩放时钟。不可见即暂停（时钟冻结）；暂停超 90 秒
 * 线程自退，防弹窗关掉后在蓝牙进程里空转。
 */
private class VideoBgPlayer(
    private val bytes: ByteArray,
    private val opt: BgOpt,
    private val onFrame: (android.graphics.Bitmap) -> Unit,
    private val onError: (String) -> Unit,
    private val onEvent: (String) -> Unit = {},
) {

    @Volatile private var released = false
    @Volatile private var wantPlay = false
    @Volatile private var finished = false
    @Volatile private var pendingStart = false
    @Volatile private var thread: Thread? = null
    @Volatile private var current: android.graphics.Bitmap? = null

    fun currentFrame(): android.graphics.Bitmap? = current

    fun start() {
        if (finished) return // 播一次已结束：普通 start 不许重播（审计修正）
        wantPlay = true
        synchronized(this) {
            if (!released && !finished && thread?.isAlive != true) {
                pendingStart = false
                thread = Thread({ runLoop() }, "mcf-bg-video").apply {
                    isDaemon = true
                    start()
                }
            } else if (thread?.isAlive == true) {
                // 线程可能正在退出：记下这次 start，finally 里补拉起，
                // 防退出窗口内 start 被吞后永久停住；错误退出无新 start
                // 不 respawn，防解码错误死循环
                pendingStart = true
            }
        }
    }

    fun pause() {
        wantPlay = false
    }

    fun release() {
        released = true
        wantPlay = false
    }

    /** 播放时钟：位置（µs）随真实时间 × 速度推进，暂停冻结。只在解码线程里操作。 */
    private class Clock(private val speedPct: Int) {
        private var basePosUs = 0L
        private var baseStamp = 0L
        private var running = false

        fun restart() {
            basePosUs = 0L
            baseStamp = android.os.SystemClock.uptimeMillis()
            running = true
        }

        fun pos(): Long =
            if (running) {
                basePosUs + (android.os.SystemClock.uptimeMillis() - baseStamp) * 10L * speedPct
            } else {
                basePosUs
            }

        fun pause() {
            if (running) {
                basePosUs = pos()
                running = false
            }
        }

        fun resume() {
            if (!running) {
                baseStamp = android.os.SystemClock.uptimeMillis()
                running = true
            }
        }
    }

    /** 等时钟走到 posUs；暂停时冻结等待，释放或暂停超时（90 秒）返回 false。 */
    private fun waitUntil(clock: Clock, posUs: Long): Boolean {
        var pausedSince = 0L
        while (!released) {
            if (!wantPlay) {
                clock.pause()
                val now = android.os.SystemClock.uptimeMillis()
                if (pausedSince == 0L) pausedSince = now
                if (now - pausedSince > 90_000L) return false
                try {
                    Thread.sleep(30)
                } catch (_: InterruptedException) {
                    return false
                }
                continue
            }
            pausedSince = 0L
            clock.resume()
            val remainMs = (posUs - clock.pos()) / 1000L
            if (remainMs <= 0) return true
            try {
                Thread.sleep(minOf(remainMs, 20L).coerceAtLeast(1L))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    private fun runLoop() {
        val extractor = android.media.MediaExtractor()
        var codec: android.media.MediaCodec? = null
        try {
            extractor.setDataSource(mediaDataSourceFor(bytes))
            var mime = ""
            var format: android.media.MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) {
                    extractor.selectTrack(i)
                    mime = m
                    format = f
                    break
                }
            }
            val fmt = format ?: run {
                onError("no video track")
                return
            }
            val rotation = try {
                fmt.getInteger(android.media.MediaFormat.KEY_ROTATION)
            } catch (_: Throwable) {
                0
            }
            // 只取解码必需字段建新 format：抽取器给的 format 带厂商私有项，
            // 个别机型 configure 会因此失败，净化掉
            val clean = android.media.MediaFormat()
            clean.setString(android.media.MediaFormat.KEY_MIME, mime)
            try {
                clean.setInteger(
                    android.media.MediaFormat.KEY_WIDTH,
                    fmt.getInteger(android.media.MediaFormat.KEY_WIDTH),
                )
                clean.setInteger(
                    android.media.MediaFormat.KEY_HEIGHT,
                    fmt.getInteger(android.media.MediaFormat.KEY_HEIGHT),
                )
            } catch (_: Throwable) {}
            for (csd in listOf("csd-0", "csd-1")) {
                try {
                    if (fmt.containsKey(csd)) clean.setByteBuffer(csd, fmt.getByteBuffer(csd))
                } catch (_: Throwable) {}
            }
            val decoder = android.media.MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(clean, null, null, 0)
            decoder.start()
            onEvent("start mime=$mime rot=$rotation")

            val clock = Clock(opt.speedPct)
            var bufFrames: ArrayList<android.graphics.Bitmap>? =
                if (opt.mode == BgOpt.MODE_PINGPONG) ArrayList() else null
            var bufRels: ArrayList<Long>? =
                if (opt.mode == BgOpt.MODE_PINGPONG) ArrayList() else null
            var bufPx = 0L
            var lastRelUs = 0L

            var round = 0
            while (!released) {
                round++
                if (round > 1) {
                    val bf = bufFrames
                    val br = bufRels
                    if (bf != null && br != null && bf.size >= 2) {
                        // 往返的后续轮次：缓存正放 + 倒放，不再解码
                        if (!playBuffer(bf, br, forward = true, clock)) return
                        if (!playBuffer(bf, br, forward = false, clock)) return
                        continue
                    }
                    extractor.seekTo(0L, android.media.MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    try { decoder.flush() } catch (_: Throwable) {}
                }
                val eos = decodeForward(extractor, decoder, rotation, clock) { bmp, rel ->
                    lastRelUs = rel
                    val bf = bufFrames
                    val br = bufRels
                    if (bf != null && br != null) {
                        val px = bmp.width.toLong() * bmp.height.toLong()
                        if (bufPx + px > 30_000_000L || bf.size >= 240) {
                            bufFrames = null
                            bufRels = null
                        } else {
                            bufPx += px
                            bf.add(bmp)
                            br.add(rel)
                        }
                    }
                }
                if (!eos || released) return
                when (opt.mode) {
                    BgOpt.MODE_ONCE -> {
                        finished = true
                        return
                    }
                    BgOpt.MODE_PINGPONG -> {
                        val bf = bufFrames
                        val br = bufRels
                        if (bf != null && br != null && bf.size >= 2) {
                            if (!playBuffer(bf, br, forward = false, clock)) return
                        }
                        // 缓存被丢弃时退化为循环：下一轮回跳重解
                    }
                    else -> {
                        // 循环轮次间补最后一帧停留，防尾帧一闪而过
                        if (!waitUntil(clock, lastRelUs + 33_000L)) return
                    }
                }
            }
        } catch (t: Throwable) {
            if (!released) onError(t.message ?: "decode error")
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
            var respawn = false
            synchronized(this) {
                if (thread === Thread.currentThread()) thread = null
                // 退出窗口内 start 被吞的修复：线程决定退出后、清空前
                // 到达的 start 只设了 wantPlay，这里补拉起
                respawn = pendingStart && wantPlay && !released && !finished
                pendingStart = false
            }
            if (respawn) start()
        }
    }

    /** 正向解码一遍：按时间戳等待后逐帧交付。返回 true = 正常放到流尾。 */
    private fun decodeForward(
        extractor: android.media.MediaExtractor,
        codec: android.media.MediaCodec,
        rotation: Int,
        clock: Clock,
        deliver: (android.graphics.Bitmap, Long) -> Unit,
    ): Boolean {
        val info = android.media.MediaCodec.BufferInfo()
        var inputDone = false
        var firstPts = -1L
        var delivered = 0
        var convertFails = 0
        val startStamp = android.os.SystemClock.uptimeMillis()
        clock.restart()
        while (!released) {
            // 看门狗：解码器不出帧（格式/厂商坑）时别静默空转，报错退出、海报兜底
            if (delivered == 0 &&
                android.os.SystemClock.uptimeMillis() - startStamp > 8_000L
            ) {
                onError("no frame decoded in 8s")
                return false
            }
            if (!inputDone) {
                val inIdx = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Throwable) {
                    -1
                }
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx) ?: return false
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(
                            inIdx, 0, 0, 0,
                            android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 10_000L)
            } catch (_: Throwable) {
                -1
            }
            if (outIdx >= 0) {
                val eos = info.flags and
                    android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0) {
                    if (firstPts < 0) firstPts = info.presentationTimeUs
                    val rel = info.presentationTimeUs - firstPts
                    val img = try {
                        codec.getOutputImage(outIdx)
                    } catch (_: Throwable) {
                        null
                    }
                    if (img != null) {
                        val bmp = yuvToBitmap(img, rotation)
                        img.close()
                        if (bmp == null) {
                            convertFails++
                            if (convertFails > 30) {
                                onError("frame convert failed x$convertFails")
                                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
                                return false
                            }
                        } else {
                            convertFails = 0
                            if (!waitUntil(clock, rel)) {
                                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
                                return false
                            }
                            delivered++
                            if (delivered == 1) {
                                onEvent("first frame ${bmp.width}x${bmp.height}")
                            }
                            current = bmp
                            onFrame(bmp)
                            deliver(bmp, rel)
                        }
                    }
                }
                try { codec.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
                if (eos) return true
            }
        }
        return false
    }

    /** 按缓存帧的相对时间戳正放/倒放一遍（往返模式用，帧已全部解好）。 */
    private fun playBuffer(
        frames: List<android.graphics.Bitmap>,
        rels: List<Long>,
        forward: Boolean,
        clock: Clock,
    ): Boolean {
        val total = rels.lastOrNull() ?: 0L
        clock.restart()
        if (forward) {
            for (i in frames.indices) {
                if (!waitUntil(clock, rels[i])) return false
                current = frames[i]
                onFrame(frames[i])
            }
        } else {
            for (i in frames.indices.reversed()) {
                if (!waitUntil(clock, total - rels[i])) return false
                current = frames[i]
                onFrame(frames[i])
            }
        }
        val tail = if (rels.size >= 2) {
            (rels.last() - rels[rels.size - 2]).coerceIn(10_000L, 500_000L)
        } else {
            100_000L
        }
        return waitUntil(clock, total + tail)
    }

    /** 解码输出转 Bitmap：整数 BT.601，采样到长边 ≤960 省 CPU，带旋转修正。 */
    private fun yuvToBitmap(
        image: android.media.Image,
        rotation: Int,
    ): android.graphics.Bitmap? {
        return try {
            if (image.format != android.graphics.ImageFormat.YUV_420_888 ||
                image.planes.size < 3) return null
            val crop = image.cropRect
            val w0 = crop.width()
            val h0 = crop.height()
            if (w0 <= 0 || h0 <= 0) return null
            val step = maxOf(1, (maxOf(w0, h0) + 959) / 960)
            val w = (w0 + step - 1) / step
            val h = (h0 + step - 1) / step
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val pixels = IntArray(w * h)
            for (yy in 0 until h) {
                val srcY = crop.top + yy * step
                val yRow = srcY * yPlane.rowStride
                val uRow = (srcY / 2) * uPlane.rowStride
                val vRow = (srcY / 2) * vPlane.rowStride
                var dst = yy * w
                for (xx in 0 until w) {
                    val srcX = crop.left + xx * step
                    val yv = yBuf.get(yRow + srcX * yPlane.pixelStride).toInt() and 0xFF
                    val uv = (uBuf.get(uRow + (srcX / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
                    val vv = (vBuf.get(vRow + (srcX / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
                    val y1192 = 1192 * (yv - 16).coerceAtLeast(0)
                    val r = ((y1192 + 1634 * vv) shr 10).coerceIn(0, 255)
                    val g = ((y1192 - 833 * vv - 400 * uv) shr 10).coerceIn(0, 255)
                    val b = ((y1192 + 2066 * uv) shr 10).coerceIn(0, 255)
                    pixels[dst++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            var bmp = android.graphics.Bitmap.createBitmap(
                w, h, android.graphics.Bitmap.Config.ARGB_8888,
            )
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            if (rotation != 0) {
                val m = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
                bmp = android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * 视频帧包的懒解码帧源：只保存每帧的 JPEG 字节，画到哪帧才解哪帧，
 * 解码结果按 LRU 只留最近 10 帧。弹窗通常只开几秒，没播到的帧永远不解码——省 CPU、省内存。
 */
private class LazyFrames private constructor(
    private val zipFile: java.util.zip.ZipFile?,
    private val entryNames: List<String>,
    private val memFrames: List<ByteArray>?,
    val delays: IntArray,
) {

    constructor(jpegs: List<ByteArray>, delays: IntArray) :
        this(null, emptyList(), jpegs, delays)

    constructor(zip: java.util.zip.ZipFile, names: List<String>, delays: IntArray) :
        this(zip, names, null, delays)

    /** 文件后端的 ZIP 文件（替换/清理时用）；内存后端为 null。 */
    val file: java.io.File? get() = zipFile?.let { java.io.File(it.name) }

    // 后台预解码：播放时主线程只贴图、不再同步解码（原画质帧一张解码几十 ms，
    // 在主线程解必掉帧）。解码只在显示侧采样到长边 ≤2048，存的文件不动。
    private val zipLock = Any()
    // 解码池全局共享（审计修正）：每实例自带 4 线程，预热多 key 时
    // 线程叠加抢 CPU，未 close 被 GC 的实例池线程还永不退出
    private val decodePool get() = sharedDecodePool
    private val queued: MutableSet<Int> =
        java.util.Collections.synchronizedSet(HashSet())

    // 缓存像素预算（位图内存约 = 像素 × 4 字节）。多 key 聚合硬顶
    // 30M 像素（v2.25）；分配改播放优先（v2.32）：均分时预热的闲置
    // 背景把播放中那张的预算砍半，预取窗口缩水、缓存反复淘汰重解，
    // 动画明显卡。播放中的拿大头，闲置只留约 2 帧。
    @Volatile private var playRefs = 0
    private val playLock = Any()
    @Volatile private var closed = false
    @Volatile private var decodeGen = 0
    private val selfPlaying: Boolean get() = playRefs > 0
    fun isPlaying(): Boolean = selfPlaying
    private val pxBudget: Long
        get() = BgBudget.instanceBudgetPx(
            liveInstances.get(), playingInstances.get(), selfPlaying)

    /** 播放状态引用计数（同一帧源可被多张卡片共用）：开始播放时把
     *  其他闲置实例的缓存立刻 trim 到闲置预算，腾出的内存归播放者。 */
    fun setPlaying(on: Boolean) {
        // 引用计数与 close 同锁（审计修正）：close 可由后台线程调用，
        // 与主线程 start/pause 并发时旧版读-改-写丢增减、close 后
        // setPlaying(true) 还把已关实例重新计入播放数
        var trimOthers = false
        var trimSelf = false
        synchronized(playLock) {
            if (closed) return
            val was = selfPlaying
            playRefs = (playRefs + if (on) 1 else -1).coerceAtLeast(0)
            val now = selfPlaying
            if (was == now) return
            if (now) {
                playingInstances.incrementAndGet()
                trimOthers = true
            } else {
                playingInstances.decrementAndGet()
                trimSelf = true
            }
        }
        if (trimOthers) {
            val others = synchronized(registry) { registry.filter { it !== this } }
            for (o in others) try { o.trimCache() } catch (_: Throwable) {}
        }
        // 停播后按新预算 trim 自己，防双播一停一续时聚合长期超顶
        if (trimSelf) trimCache()
    }

    /** 按当前预算淘汰缓存（闲置被播放者挤压时调用）。 */
    private fun trimCache() {
        // 提升代际作废已排队解码：闲置被挤压时旧任务不再解码回填抢 CPU
        decodeGen++
        wanted = emptySet()
        synchronized(this) {
            val pxList = cache.values.map { it.width.toLong() * it.height }
            val evict = BgBudget.evictCount(pxList, pxBudget)
            if (evict > 0) {
                val it = cache.keys.iterator()
                var n = evict
                while (n > 0 && it.hasNext()) {
                    it.next()
                    it.remove()
                    n--
                }
            }
        }
    }

    // 一帧的像素数（首帧解出后实测）：预取窗口按 预算/帧像素 定——窗口比缓存能装的
    // 帧数还大时，还没播到的帧会被先挤出缓存、回头再重解，是掉帧的主因之一
    @Volatile private var framePx: Long = 0L

    // 当前真正需要的帧集合：解码任务执行时已不在集合里（方向翻转/跳帧）就跳过，
    // 不让过期帧白占解码线程
    @Volatile private var wanted: Set<Int> = emptySet()

    /** 预取窗口（不含当前帧）：缓存装得下的帧数留 2 帧余量。 */
    fun windowSize(): Int {
        val px = framePx
        if (px <= 0L) return 10
        return ((pxBudget / px).toInt() - 2).coerceIn(1, 18)
    }

    // 解码缓存按像素预算淘汰（访问序 LRU）：写入后循环淘汰到预算内
    // （至少留最新 1 张）。旧版 removeEldestEntry 一次只淘汰一张且
    // ≤3 张豁免，大帧三张超预算长期驻留。
    private val cache = java.util.LinkedHashMap<Int, android.graphics.Bitmap>(16, 0.75f, true)

    private fun cachePut(i: Int, bmp: android.graphics.Bitmap) {
        if (closed) return // close 后在途解码不许回填缓存
        synchronized(this) {
            cache[i] = bmp
            val pxList = cache.values.map { it.width.toLong() * it.height }
            val evict = BgBudget.evictCount(pxList, pxBudget)
            if (evict > 0) {
                val it = cache.keys.iterator()
                var n = evict
                while (n > 0 && it.hasNext()) {
                    it.next()
                    it.remove()
                    n--
                }
            }
        }
    }

    val size: Int get() = delays.size

    private val closedOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        liveInstances.incrementAndGet()
        synchronized(registry) { registry.add(this) }
    }

    companion object {
        private val liveInstances = java.util.concurrent.atomic.AtomicInteger(0)
        private val playingInstances = java.util.concurrent.atomic.AtomicInteger(0)
        private val registry: MutableSet<LazyFrames> =
            Collections.newSetFromMap(java.util.WeakHashMap())
        private val sharedDecodePool =
            java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
                Thread(r, "mcf-bg-decode").apply { isDaemon = true }
            }

        /** 是否已有实例在播放（闲置预热避让用）。 */
        fun anyPlaying(): Boolean = playingInstances.get() > 0
    }

    private fun readJpeg(i: Int): ByteArray? {
        val zf = zipFile
        if (zf != null) {
            synchronized(zipLock) {
                val e = try { zf.getEntry(entryNames[i]) } catch (_: Throwable) { null }
                    ?: return null
                if (e.size > 16L * 1024 * 1024) return null // 单条目上限，防异常帧包爆内存
                return try {
                    // 流式限读：e.size=-1/谎报时 readBytes 无封顶（审计修正）
                    zf.getInputStream(e).use { ins ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 16L * 1024 * 1024) return null
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }
        return memFrames?.getOrNull(i)
    }

    private fun decodeRaw(i: Int): android.graphics.Bitmap? {
        val jpg = readJpeg(i) ?: return null
        val bmp = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpg, 0, jpg.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            val sample = BgBudget.sampleSize(maxDim, 2048)
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(jpg, 0, jpg.size, opts)
        } catch (_: Throwable) {
            null
        }
        if (bmp != null && bmp.width.toLong() * bmp.height > 8_000_000L) return null
        if (bmp != null && framePx == 0L) {
            framePx = bmp.width.toLong() * bmp.height
        }
        return bmp
    }

    fun frame(i: Int): android.graphics.Bitmap? {
        if (i !in 0 until size) return null
        synchronized(this) { cache[i]?.let { return it } }
        val bmp = decodeRaw(i) ?: return null
        cachePut(i, bmp)
        return bmp
    }

    /** 只取已解码的缓存（不触发解码）：绘制用，未就绪就跳过、绝不卡主线程。 */
    fun frameCached(i: Int): android.graphics.Bitmap? = synchronized(this) { cache[i] }

    /** 后台预解码后续帧（按帧号环形往前取；只适合启动预热，播放中要用 prefetchFrames 沿序列预取）。 */
    fun prefetch(from: Int) {
        if (size < 2) return
        // 预热只解 8 帧（v2.32）：闲置背景预解 16 帧既占预算又抢解码
        // 线程，弹窗真播时窗口预取自会补齐
        val list = ArrayList<Int>(8)
        for (k in 1..8) {
            val idx = (from + k) % size
            if (idx != from) list.add(idx)
        }
        enqueue(list)
    }

    private fun enqueue(indices: List<Int>) {
        if (size < 2) return
        // wanted 合并不替换（v2.32）：旧版每次预取整表替换，排队中还没
        // 解的后续帧被新一轮（尤其重贴触发的从头预取）踢出 wanted 直接
        // 跳过，播到时缓存没有、只能等重解。合并后过期帧至多多解一轮，
        // 集合过大时才重置防无限膨胀。
        wanted = if (wanted.size > 32) indices.toSet() else wanted + indices
        for (idx in indices) {
            if (idx < 0 || idx >= size) continue
            val need = synchronized(this) {
                !cache.containsKey(idx) && queued.add(idx)
            }
            if (!need) continue
            val gen = decodeGen
            try {
                decodePool.execute {
                    try {
                        if (gen == decodeGen && !closed && idx in wanted &&
                            frameCached(idx) == null) {
                            decodeRaw(idx)?.let { bmp -> cachePut(idx, bmp) }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        queued.remove(idx)
                    }
                }
            } catch (_: Throwable) {
                queued.remove(idx)
            }
        }
    }

    /** 按播放序列顺序预解码一组帧（往返逆向段传入的是递减序号）。 */
    fun prefetchFrames(indices: List<Int>) {
        enqueue(indices)
    }

    fun close() {
        if (closedOnce.compareAndSet(false, true)) {
            synchronized(playLock) {
                closed = true
                if (selfPlaying) playingInstances.decrementAndGet()
                playRefs = 0
            }
            decodeGen++
            wanted = emptySet()
            liveInstances.decrementAndGet()
            synchronized(registry) { registry.remove(this) }
            synchronized(this) { cache.clear() }
            // zip 关闭与读取同锁，防并发 readJpeg 读到已关文件
            synchronized(zipLock) {
                try { zipFile?.close() } catch (_: Throwable) {}
            }
        }
    }
}

private class ClippedBgDrawable(
    private val bitmap: android.graphics.Bitmap?,
    private val animated: AnimatedImageDrawable?,
    private val gifBitmaps: List<android.graphics.Bitmap>?,
    private val gifDelays: IntArray?,
    private val lazyFrames: LazyFrames?,
    private val videoBytes: ByteArray?,
    private val opt: BgOpt,
    private val radii: FloatArray,
    private val bgLog: (String) -> Unit = {},
) : Drawable(), Drawable.Callback {

    private val path = Path()
    private val dstRect = RectF()

    // ---- 视频直放（原视频字节在时才建播放器；帧经主线程回调刷新） ----
    @Volatile private var videoFrame: android.graphics.Bitmap? = null
    @Volatile private var videoErrors = 0
    private val videoPlayer: VideoBgPlayer? = if (videoBytes != null) {
        VideoBgPlayer(
            bytes = videoBytes,
            opt = opt,
            onFrame = { bmp ->
                videoFrame = bmp
                gifHandler.post { invalidateSelf() }
            },
            onError = { msg ->
                videoErrors++
                bgLog("error: $msg")
            },
            onEvent = { msg -> bgLog(msg) },
        )
    } else {
        null
    }

    // ---- 自有播放时钟（GIF 帧 / 视频懒帧共用） ----
    private val frameDelays: IntArray? = gifDelays ?: lazyFrames?.delays
    private val frameCount: Int = gifBitmaps?.size ?: lazyFrames?.size ?: 0
    private val gifTimeline: GifTimeline? =
        if (frameCount >= 2 && frameDelays != null) {
            GifTimeline(frameDelays, opt.mode)
        } else {
            null
        }
    private val gifHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var gifPlaying = false
    private var gifWantPlay = false
    private var gifDone = false
    private var gifStartStamp = 0L
    private var gifElapsedBase = 0L
    private var gifFrame = 0
    private var lastLazyBmp: android.graphics.Bitmap? = null
    @Volatile private var released = false
    private var animStartedOnce = false
    private var lazyFailIdx = -1
    private var lazyFailCount = 0
    private val gifTick = object : Runnable {
        override fun run() {
            val tl = gifTimeline ?: return
            if (!gifPlaying) return
            // 背景已被系统换掉/卡片销毁（callback 被摘）：停时钟释放播放
            // 预算（v2.32），旧版 LOOP 模式 tick 空转预取到进程死
            if (callback == null) {
                gifElapsedBase += android.os.SystemClock.uptimeMillis() - gifStartStamp
                gifPlaying = false
                gifWantPlay = false
                try { lazyFrames?.setPlaying(false) } catch (_: Throwable) {}
                try { videoPlayer?.release() } catch (_: Throwable) {}
                try { animated?.stop() } catch (_: Throwable) {}
                return
            }
            val eff = GifTimeline.effective(
                gifElapsedBase + (android.os.SystemClock.uptimeMillis() - gifStartStamp),
                opt.speedPct,
            )
            val idx = tl.frameAt(eff)
            if (idx != gifFrame) {
                gifFrame = idx
                try { val lf = lazyFrames; lf?.prefetchFrames(tl.upcoming(eff, lf.windowSize() + 1)) } catch (_: Throwable) {}
                invalidateSelf()
            }
            if (tl.isFinished(eff)) {
                gifElapsedBase += android.os.SystemClock.uptimeMillis() - gifStartStamp
                gifPlaying = false
                gifDone = true
                try { lazyFrames?.setPlaying(false) } catch (_: Throwable) {}
                return
            }
            val nextEff = tl.nextChangeAt(eff)
            if (nextEff == Long.MAX_VALUE) {
                gifElapsedBase += android.os.SystemClock.uptimeMillis() - gifStartStamp
                gifPlaying = false
                gifDone = true
                try { lazyFrames?.setPlaying(false) } catch (_: Throwable) {}
                return
            }
            val delayReal = ((nextEff - eff) * 100 / opt.speedPct).coerceIn(2L, 60_000L) + 1
            gifHandler.postDelayed(this, delayReal)
        }
    }

    init {
        animated?.callback = this
    }

    /** 当前播放位置（有效 ms）：播放中含本段已走时间，暂停时即冻结位置。 */
    private fun currentEffMs(): Long {
        val base = gifElapsedBase +
            if (gifPlaying) android.os.SystemClock.uptimeMillis() - gifStartStamp else 0L
        return GifTimeline.effective(base, opt.speedPct)
    }

    fun startIfAnimated() {
        if (released) return
        // 系统动图/视频只首启（审计修正）：重试轮次反复 start 会让
        // 播一次模式播完后从头重播；暂停恢复走 setVisible
        if (!animStartedOnce) {
            animStartedOnce = true
            try { animated?.start() } catch (_: Throwable) {}
            try { videoPlayer?.start() } catch (_: Throwable) {}
        }
        // 播放中被重贴/重试轮次反复 start 时不许再预取（v2.32）：旧版
        // 按 gifElapsedBase（播放中恒为起始偏移）从头预取，把后续帧
        // 踢出 wanted、早期帧挤掉缓存里的 upcoming，越播越卡。播放中
        // 预取由 tick 沿序列维护，这里只在未播放时按当前位置预热。
        if (!gifPlaying) {
            try {
                val tl = gifTimeline
                if (tl != null && lazyFrames != null) {
                    lazyFrames.prefetchFrames(
                        tl.upcoming(currentEffMs(), lazyFrames.windowSize() + 1))
                } else {
                    lazyFrames?.prefetch(gifFrame)
                }
            } catch (_: Throwable) {}
        }
        gifWantPlay = true
        startGif()
    }

    /** 背景被换掉时停掉一切播放（视频解码线程、GIF 时钟、系统动图）。 */
    fun release() {
        released = true
        gifWantPlay = false
        pauseGif()
        try { videoPlayer?.release() } catch (_: Throwable) {}
        try { animated?.stop() } catch (_: Throwable) {}
    }

    private fun startGif() {
        // gifDone 守卫：播一次模式播完后，任何迟到的 start 都不许从头重播（「播放两遍」的病根）
        if (gifTimeline == null || gifPlaying || !gifWantPlay || gifDone) return
        gifPlaying = true
        gifStartStamp = android.os.SystemClock.uptimeMillis()
        try { lazyFrames?.setPlaying(true) } catch (_: Throwable) {}
        gifHandler.removeCallbacks(gifTick)
        gifHandler.post(gifTick)
    }

    private fun pauseGif() {
        if (!gifPlaying) return
        gifElapsedBase += android.os.SystemClock.uptimeMillis() - gifStartStamp
        gifPlaying = false
        try { lazyFrames?.setPlaying(false) } catch (_: Throwable) {}
        gifHandler.removeCallbacks(gifTick)
    }

    // AnimatedImageDrawable 靠可见性/状态回调驱动帧推进；作 background 时这些
    // 回调先到本包装层，必须转发给内层，否则动图会停在第一帧（v1.23 的病根）。
    // GIF 时钟同样跟可见性走：不可见就暂停，省电且不空转。
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        if (released) return super.setVisible(visible, restart)
        try { animated?.setVisible(visible, restart) } catch (_: Throwable) {}
        try {
            if (visible) {
                animStartedOnce = true
                videoPlayer?.start()
            } else {
                videoPlayer?.pause()
            }
        } catch (_: Throwable) {}
        if (visible) startGif() else pauseGif()
        return super.setVisible(visible, restart)
    }

    override fun onStateChange(state: IntArray): Boolean {
        try { animated?.state = state } catch (_: Throwable) {}
        return super.onStateChange(state)
    }

    override fun onLevelChange(level: Int): Boolean {
        try { animated?.level = level } catch (_: Throwable) {}
        return super.onLevelChange(level)
    }

    override fun jumpToCurrentState() {
        try { animated?.jumpToCurrentState() } catch (_: Throwable) {}
        super.jumpToCurrentState()
    }

    override fun onBoundsChange(bounds: Rect) {
        try {
            super.onBoundsChange(bounds)
            path.reset()
            if (bounds.width() > 0 && bounds.height() > 0) {
                path.addRoundRect(
                    bounds.left.toFloat(), bounds.top.toFloat(),
                    bounds.right.toFloat(), bounds.bottom.toFloat(),
                    radii, Path.Direction.CW,
                )
            }
        } catch (_: Throwable) {}
    }

    /**
     * 显示区域：先算「刚好填满卡片」的缩放，再按 scalePct 放大，
     * 可见窗口按 focus（千分比）在图上滑动。返回源图上的可见矩形。
     */
    private fun cropRect(sw: Int, sh: Int, dw: Int, dh: Int): Rect {
        val s0 = maxOf(dw.toFloat() / sw, dh.toFloat() / sh)
        val s = s0 * opt.scalePct / 100f
        val vw = (dw / s).coerceIn(1f, sw.toFloat())
        val vh = (dh / s).coerceIn(1f, sh.toFloat())
        val maxOx = (sw - vw).coerceAtLeast(0f)
        val maxOy = (sh - vh).coerceAtLeast(0f)
        val ox = (opt.focusX / 1000f * maxOx).toInt()
        val oy = (opt.focusY / 1000f * maxOy).toInt()
        return Rect(ox, oy, ox + vw.toInt().coerceAtLeast(1), oy + vh.toInt().coerceAtLeast(1))
    }

    override fun draw(canvas: Canvas) {
        // 渲染异常不许漏进宿主：整个绘制包 try，失败就空画一帧
        try {
            drawInner(canvas)
        } catch (_: Throwable) {}
    }

    private fun drawInner(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        // 启动自愈：贴图/可见性回调时序不对、动画没被拉起来时，draw 发现就补启动
        if (isVisible && !released) {
            if (gifTimeline != null && !gifPlaying && !gifDone) {
                gifWantPlay = true
                startGif()
            }
            if (videoPlayer != null && videoFrame == null && videoErrors < 2) {
                try { videoPlayer.start() } catch (_: Throwable) {}
            }
        }
        canvas.save()
        if (!path.isEmpty) canvas.clipPath(path)
        val anim = animated
        val frames = gifBitmaps
        when {
            anim != null -> {
                val iw = anim.intrinsicWidth
                val ih = anim.intrinsicHeight
                if (iw > 0 && ih > 0) {
                    val s0 = maxOf(b.width().toFloat() / iw, b.height().toFloat() / ih)
                    val s = s0 * opt.scalePct / 100f
                    val vw = (b.width() / s).coerceIn(1f, iw.toFloat())
                    val vh = (b.height() / s).coerceIn(1f, ih.toFloat())
                    val ox = opt.focusX / 1000f * (iw - vw).coerceAtLeast(0f)
                    val oy = opt.focusY / 1000f * (ih - vh).coerceAtLeast(0f)
                    anim.bounds = Rect(
                        (b.left - ox * s).toInt(), (b.top - oy * s).toInt(),
                        (b.left + (iw - ox) * s).toInt(), (b.top + (ih - oy) * s).toInt(),
                    )
                } else {
                    anim.bounds = b
                }
                anim.draw(canvas)
            }
            videoPlayer != null -> {
                // 还没解出帧（或解码失败）时先画海报静态图，背景不空
                val bmp = videoFrame ?: bitmap
                if (bmp != null) {
                    val src = cropRect(bmp.width, bmp.height, b.width(), b.height())
                    dstRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                    canvas.drawBitmap(bmp, src, dstRect, null)
                }
            }
            frames != null && frames.isNotEmpty() -> {
                val bmp = frames[gifFrame.coerceIn(0, frames.size - 1)]
                val src = cropRect(bmp.width, bmp.height, b.width(), b.height())
                dstRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                canvas.drawBitmap(bmp, src, dstRect, null)
            }
            lazyFrames != null -> {
                val idx = gifFrame.coerceIn(0, lazyFrames.size - 1)
                val cur = lazyFrames.frameCached(idx)
                if (cur != null) lastLazyBmp = cur
                val bmp = cur ?: lastLazyBmp
                if (bmp == null) {
                    // 首帧还没解出来：后台解并延时重绘，防白底定格；
                    // 同帧连续失败封顶，防损坏帧无限重解/重绘循环
                    if (idx != lazyFailIdx) {
                        lazyFailIdx = idx
                        lazyFailCount = 0
                    }
                    if (lazyFailCount < 5) {
                        lazyFailCount++
                        lazyFrames.prefetchFrames(listOf(idx))
                        gifHandler.postDelayed(
                            { try { invalidateSelf() } catch (_: Throwable) {} },
                            120L * lazyFailCount,
                        )
                    }
                }
                if (bmp != null) {
                    val src = cropRect(bmp.width, bmp.height, b.width(), b.height())
                    dstRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                    canvas.drawBitmap(bmp, src, dstRect, null)
                }
            }
            bitmap != null -> {
                val src = cropRect(bitmap.width, bitmap.height, b.width(), b.height())
                dstRect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                canvas.drawBitmap(bitmap, src, dstRect, null)
            }
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        try { animated?.alpha = alpha } catch (_: Throwable) {}
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        try { animated?.colorFilter = colorFilter } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getOutline(outline: Outline) {
        val maxR = radii.maxOrNull() ?: 0f
        if (maxR > 0f) outline.setRoundRect(bounds, maxR) else super.getOutline(outline)
    }

    override fun invalidateDrawable(who: Drawable) {
        try { invalidateSelf() } catch (_: Throwable) {}
    }

    override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
        try { scheduleSelf(what, `when`) } catch (_: Throwable) {}
    }

    override fun unscheduleDrawable(who: Drawable, what: Runnable) {
        try { unscheduleSelf(what) } catch (_: Throwable) {}
    }
}
