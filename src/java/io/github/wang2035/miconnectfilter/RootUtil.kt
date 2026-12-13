package io.github.wang2035.miconnectfilter

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import java.io.File

/** UI 侧 root 操作（KernelSU 的 su 同样适用）：状态检测与配置同步。 */
object RootUtil {

    fun execSu(cmd: String, timeoutSec: Long = 20, maxOutChars: Int = 2 * 1024 * 1024): Pair<Int, String> =
        runProcess(listOf("su", "-c", cmd), timeoutSec, maxOutChars)

    fun execPlain(vararg cmd: String): Pair<Int, String> = runProcess(cmd.toList(), 10)

    /**
     * 跑外部命令并收全部输出。stderr 合并进 stdout（分开读会管道死锁：
     * 命令往 stderr 写满管道时它堵在写、我们堵在等 stdout 结束，互相等死）；
     * 输出在单独线程里读、调用线程 waitFor 带超时，su 通道卡住时超时强杀，
     * 不让调用线程（配置同步/状态检测/诊断导出）永久挂起。超时返回 -1。
     */
    private fun runProcess(
        cmd: List<String>,
        timeoutSec: Long,
        maxOutChars: Int = 2 * 1024 * 1024,
    ): Pair<Int, String> {
        return try {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().use { r ->
                        val buf = CharArray(8192)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(sb) {
                                val room = maxOutChars - sb.length
                                if (room > 0) sb.append(buf, 0, minOf(n, room))
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
            reader.isDaemon = true
            reader.start()
            val finished = try {
                p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                killTree(p)
                throw e
            }
            if (!finished) killTree(p)
            reader.join(if (finished) 2000 else 300) // 超时路径不多等孙进程管道
            val out = synchronized(sb) { sb.toString() }.trim()
            if (finished) p.exitValue() to out else -1 to out
        } catch (t: Throwable) {
            -1 to ""
        }
    }

    private fun killTree(p: Process) {
        // Android Process 无 toHandle：反射拿 pid，shell 按父 pid 杀孙进程
        try {
            val pid = try {
                p.javaClass.getMethod("pid").invoke(p) as? Number
            } catch (_: Throwable) {
                val f = p.javaClass.getDeclaredField("pid")
                f.isAccessible = true
                f.get(p) as? Number
            }
            if (pid != null) {
                ProcessBuilder("sh", "-c",
                    "for c in /proc/[0-9]*/stat; do " +
                        "set -- \$(cat \$c 2>/dev/null); " +
                        "if [ \$4 = ${pid.toLong()} ]; then kill -9 \$1 2>/dev/null; fi; done")
                    .redirectErrorStream(true).start()
                    .waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
            }
        } catch (_: Throwable) {}
        try { p.destroyForcibly() } catch (_: Throwable) {}
    }

    fun getProp(key: String): String {
        val (c, o) = execPlain("getprop", key)
        return if (c == 0) o else ""
    }

    fun checkRoot(): Boolean {
        val (code, out) = execSu("id")
        return code == 0 && out.contains("uid=0")
    }

    fun checkLspd(): Boolean {
        val (code, _) = execSu("ls -d /data/adb/lspd /data/adb/modules/*lsp* 2>/dev/null")
        return code == 0
    }

    /**
     * 用 root 重启全部作用域应用进程：逐包杀掉主进程 + 全部子进程。
     * 旧版 pidof <包名> 只匹配主进程名，设备互联的 :ui/:core 子进程杀不到，
     * 融合中心界面进程一直跑旧注入代码（v2.0/v2.1 融合电量不显示的根因之一）。
     * 现在按进程名前缀 pkg / pkg:* 全杀。系统进程被 kill 后系统自动拉起，
     * 普通应用下次被唤起时启动，都会在新进程里重新被 LSPosed 注入。
     * 返回每包结果：killed / not-running / failed。
     */
    fun restartScopeApps(
        pkgs: List<String> = HookApps.PACKAGES.sorted(),
    ): List<Pair<String, String>> {
        val script = StringBuilder()
        for (pkg in pkgs) {
            script.append(
                "pids=\$(ps -A -o PID,NAME 2>/dev/null | awk '\$2==\"$pkg\" || index(\$2,\"$pkg:\")==1 {print \$1}'); ",
            )
            script.append("if [ -n \"\$pids\" ]; then kill \$pids 2>/dev/null && echo \"$pkg killed\" || echo \"$pkg failed\"; ")
            script.append("else echo \"$pkg not-running\"; fi; ")
        }
        val (_, out) = execSu(script.toString())
        val map = HashMap<String, String>()
        for (line in out.lines()) {
            val parts = line.trim().split(' ')
            if (parts.size == 2) map[parts[0]] = parts[1]
        }
        return pkgs.map { it to (map[it] ?: "failed") }
    }

    fun clearLog(): Boolean {
        val (code, _) = execSu("rm -f ${ConfSync.LOG_PATH}")
        return code == 0
    }
}

/** UI 偏好（SharedPreferences）与 hook 配置文件之间的同步。 */
object ConfSync {
    const val PREFS = "mcf_ui"
    const val CONF_PATH = "/data/local/tmp/miconnectfilter.conf"
    const val LOG_PATH = "/data/local/tmp/miconnectfilter.log"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** prefs 类型安全读（旧版本存错类型时 getX 抛 ClassCastException）。 */
    fun safeBool(p: SharedPreferences, key: String, def: Boolean): Boolean = try {
        p.getBoolean(key, def)
    } catch (_: Throwable) { def }

    fun safeLong(p: SharedPreferences, key: String, def: Long): Long = try {
        p.getLong(key, def)
    } catch (_: Throwable) { def }

    fun safeString(p: SharedPreferences, key: String, def: String?): String? = try {
        p.getString(key, def)
    } catch (_: Throwable) { def }

    /** 白名单条目存为 "MAC|备注名" 集合。 */
    fun readWhitelist(p: SharedPreferences): List<Pair<String, String>> {
        val set = try {
            p.getStringSet("whitelist", emptySet()) ?: emptySet()
        } catch (_: Throwable) {
            emptySet()
        }
        val out = ArrayList<Pair<String, String>>()
        for (e in set) {
            val i = e.indexOf('|')
            val mac = MacUtil.normalize(if (i >= 0) e.substring(0, i) else e) ?: continue
            val label = if (i >= 0) e.substring(i + 1) else ""
            out.add(mac to label)
        }
        return out.sortedBy { it.first }
    }

    fun writeWhitelist(p: SharedPreferences, list: List<Pair<String, String>>) {
        val set = list.map { "${it.first}|${it.second}" }.toSet()
        p.edit().putStringSet("whitelist", set).apply()
    }

    fun addToWhitelist(ctx: Context, mac: String, label: String): Boolean {
        val norm = MacUtil.normalize(mac) ?: return false
        val p = prefs(ctx)
        val list = readWhitelist(p).toMutableList()
        if (list.any { it.first == norm }) return false
        list.add(norm to label.trim())
        writeWhitelist(p, list)
        return true
    }

    /** 按 MAC 批量移除白名单条目，返回实际删除条数。 */
    fun removeFromWhitelist(ctx: Context, macs: Collection<String>): Int {
        val norm = macs.mapNotNull { MacUtil.normalize(it) }.toSet()
        if (norm.isEmpty()) return 0
        val p = prefs(ctx)
        val list = readWhitelist(p)
        val kept = list.filter { it.first !in norm }
        if (kept.size == list.size) return 0
        writeWhitelist(p, kept)
        return list.size - kept.size
    }

    /** 当前有效的临时放行截止时间；已过期自动归零。 */
    fun effectiveBypassUntil(p: SharedPreferences): Long {
        val until = safeLong(p, "bypass_until", 0L)
        if (until == 0L) return 0L
        val now = System.currentTimeMillis()
        if (until <= now) {
            p.edit().putLong("bypass_until", 0L).apply()
            return 0L
        }
        // 远期值钳制并回写（v2.36）：旧版每次同步重新钳成 now+5 分钟，
        // 等于永久放行
        val cap = now + 5L * 60 * 1000 + 30_000L
        if (until > cap) {
            p.edit().putLong("bypass_until", cap).apply()
            return cap
        }
        return until
    }

    fun buildConf(ctx: Context, seq: Long = currentSeq()): String {
        val p = prefs(ctx)
        return FilterConfig.render(
            enabled = safeBool(p, "enabled", true),
            whitelist = readWhitelist(p).map { it.first }.toSet(),
            bypassUntilMs = effectiveBypassUntil(p),
            debug = safeBool(p, "debug", false),
            bgMap = BgStore.versionMap(ctx),
            bgOpts = BgStore.optsMap(ctx),
            batterySync = safeBool(p, "battery_sync", true),
            battery3 = BatteryStore.map3(ctx),
            batteryKeep = safeBool(p, "battery_keep", true),
            seq = seq,
            conn3 = ConnStore.map(ctx),
        )
    }

    /** 当前配置（与 buildConf 同源）。 */
    fun currentValues(ctx: Context): FilterConfig {
        val p = prefs(ctx)
        return FilterConfig(
            enabled = safeBool(p, "enabled", true),
            whitelist = readWhitelist(p).map { it.first }.toSet(),
            bypassUntilMs = effectiveBypassUntil(p),
            debug = safeBool(p, "debug", false),
            bgMap = BgStore.versionMap(ctx),
            bgOpts = BgStore.optsMap(ctx),
            batterySync = safeBool(p, "battery_sync", true),
            battery3 = BatteryStore.map3(ctx),
            batteryKeep = safeBool(p, "battery_keep", true),
            seq = currentSeq(),
            conn3 = ConnStore.map(ctx),
        )
    }

    // 配置序号：每次真正同步递增，目标进程凭它丢弃迟到的旧配置（广播与
    // am 两条通道到达顺序不定，旧版无序号、旧配置后到会覆盖新配置）
    @Volatile private var seqCounter = 0L
    private val seqLock = Any()

    fun freshSeq(): Long = synchronized(seqLock) {
        val next = maxOf(System.currentTimeMillis(), seqCounter + 1)
        seqCounter = next
        next
    }

    fun currentSeq(): Long = seqCounter

    /**
     * 广播通道：把当前配置发给每个目标包的 hook 进程（进程内内存接收，
     * 不依赖文件与 SELinux）。App 直发一遍，再用 root 的 am broadcast 发一遍
     * （特权发送方对系统进程更稳）。每次 sync 都发，暂停拦截点下去立刻到达。
     */
    @Volatile private var lastBcSig: String? = null
    @Volatile private var lastBcAt: Long = 0L
    private val bcLock = Any()

    /**
     * 可选作用域（小米耳机/设置）是否已勾选：优先 root 直读 LSPosed
     * /data/adb/lspd/config/modules_config.db 的 scope 表（daemon 源码
     * ConfigManager.getModuleScope 同款查询：scope JOIN modules 按
     * module_pkg_name 查 app_pkg_name）。v2.8 只靠心跳判定，用户已勾选
     * 并打开过耳机 app 仍报未启用（心跳只在详情页电量事件/安装后 2 秒
     * 发，appContext 没就绪就丢、之后同原因节流），太迟钝。db 读不到
     * （无 root/文件不存在/表结构变了）才回退心跳新鲜度，诊断注明来源。
     * 结果缓存进 prefs（scope_checked_csv/source/at），后台刷新不阻塞调用方。
     */
    @Volatile private var scopeRefreshAt: Long = 0L
    private val scopeLock = Any()
    private val scopeSyncLock = Any()

    /** 后台刷新作用域勾选缓存（30 秒节流）；force 时立即刷。 */
    fun refreshScopeFromDb(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        synchronized(scopeLock) {
            if (!force && now - scopeRefreshAt < 30_000L) return
            scopeRefreshAt = now
        }
        val appCtx = ctx.applicationContext
        Thread { refreshScopeFromDbSync(appCtx) }
            .apply { isDaemon = true; name = "mcf-scope-db" }.start()
    }

    /** 同步刷新（诊断导出/重启名单用，调用方须在后台线程）。失败原因
     *  始终落 prefs scope_db_reason，诊断 scope 行直接带出，不再只有一个
     *  source=heartbeat 猜不到卡在哪（库不存在/无 sqlite3/查询失败）。 */
    fun refreshScopeFromDbSync(ctx: Context) {
        // 整段单飞（审计修正）：并发刷新写同一拷贝库文件会撕裂
        synchronized(scopeSyncLock) { refreshScopeFromDbSyncLocked(ctx) }
    }

    private fun refreshScopeFromDbSyncLocked(ctx: Context) {
        synchronized(scopeLock) { scopeRefreshAt = System.currentTimeMillis() }
        try {
            val (checked, reason) = readScopeFromDb(ctx.applicationContext)
            val p = prefs(ctx)
            val e = p.edit().putString("scope_db_reason", reason)
            if (checked != null) {
                e.putString("scope_checked_csv", checked.sorted().joinToString(","))
                    .putString("scope_source", "db")
                    .putLong("scope_checked_at", System.currentTimeMillis())
            } else if (safeString(p, "scope_source", null) == null) {
                e.putString("scope_source", "heartbeat")
            }
            e.apply()
        } catch (t: Throwable) {
            try {
                prefs(ctx).edit()
                    .putString("scope_db_reason", "refresh-exception:${t.javaClass.simpleName}:${t.message}")
                    .apply()
            } catch (_: Throwable) {}
        }
    }

    fun scopeDbReason(ctx: Context): String =
        safeString(prefs(ctx), "scope_db_reason", null) ?: "never-tried"

    /**
     * root 侧读作用域库。旧法 root cp 到应用 cache 再只读打开真机读不到：
     * root 建的文件 SELinux 标签非 app_data_file，应用进程读不了；WAL 库
     * 只读打开还要写 -shm。新法：脚本先定位库（标准路径+find 兜底），
     * 有 sqlite3 就 root 直接查询回包名；没有就 base64 回传 db(+wal)，
     * 应用自己落盘（标签正确）后读写打开查询（wal 可恢复）。
     * 返回 (已勾选集合或 null, 原因)；空集是有效结论「都没勾选」。
     */
    private fun readScopeFromDb(ctx: Context): Pair<Set<String>?, String> {
        // 上次命中的库路径优先（缓存 scope_db_path），标准路径次之，
        // find 全盘兜底只在都找不到时才跑（v2.12 提速）
        val cachedPath = safeString(prefs(ctx), "scope_db_path", null)
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_./-]+")) }
        val locate = "DB=\"\"; " +
            (if (cachedPath != null) "[ -f \"$cachedPath\" ] && DB=\"$cachedPath\"; " else "") +
            "[ -z \"\$DB\" ] && for p in /data/adb/lspd/config/modules_config.db " +
            "/data/adb/lspd/modules_config.db /data/misc/lspd/config/modules_config.db; do " +
            "[ -f \"\$p\" ] && DB=\"\$p\" && break; done; " +
            "[ -z \"\$DB\" ] && DB=\$(find /data/adb -maxdepth 4 -name modules_config.db 2>/dev/null | head -n 1); "
        // 第一阶段探查（v2.14）：定位库 + PRAGMA 探列。用户 LSPosed 2.x
        // 的 modules 表没有 enabled 列，写死查询恒 SQLiteException；先探
        // 实际表结构再由 ScopeDbQuery 拼查询，两条路共用同一构造。
        val probeScript = locate +
            "if [ -z \"\$DB\" ]; then echo MCF_MODE=nopath; " +
            "ls -la /data/adb/lspd/config 2>&1 | head -n 5 | sed 's/^/MCF_ERR=/'; exit 0; fi; " +
            "echo MCF_PATH=\$DB; " +
            "if command -v sqlite3 >/dev/null 2>&1; then echo MCF_HAS_SQLITE=1; " +
            "sqlite3 -readonly \"\$DB\" \"PRAGMA table_info(modules);\" 2>/dev/null | " +
            "cut -d'|' -f2 | sed 's/^/MCF_MCOL=/'; " +
            "sqlite3 -readonly \"\$DB\" \"PRAGMA table_info(scope);\" 2>/dev/null | " +
            "cut -d'|' -f2 | sed 's/^/MCF_SCOL=/'; " +
            "else echo MCF_HAS_SQLITE=0; fi; true"
        val (probeCode, probeOut) = RootUtil.execSu(probeScript, 15)
        if (probeCode != 0 && !probeOut.contains("MCF_")) {
            return null to "su-fail code=$probeCode out=${probeOut.replace('\n', ' ').take(160)}"
        }
        val probe = ScopeDbQuery.parseProbe(probeOut)
        if (probe.noPath || probe.path.isNullOrBlank()) {
            return null to "db-not-found err=${probe.err}"
        }
        val dbPath = probe.path
        if (!dbPath.matches(Regex("[A-Za-z0-9_./-]+"))) {
            return null to "db-path-invalid"
        }
        try {
            prefs(ctx).edit().putString("scope_db_path", dbPath).apply()
        } catch (_: Throwable) {}
        val schemaDesc = ScopeDbQuery.describe(probe.modulesCols, probe.scopeCols)
        // 第二阶段 A：有 sqlite3 且探列能拼出查询 → root 直查
        var sqliteErr = ""
        if (probe.hasSqlite) {
            val built = ScopeDbQuery.build(
                ConfigBus.MODULE_PACKAGE, probe.modulesCols, probe.scopeCols,
            )
            if (built != null) {
                val qScript = "OUT=\$(sqlite3 -readonly \"$dbPath\" \"${built.sql};\" 2>&1); RC=\$?; " +
                    "echo MCF_RC=\$RC; " +
                    "if [ \$RC -eq 0 ]; then printf '%s\\n' \"\$OUT\" | sed '/^\$/d;s/^/MCF_PKG=/'; " +
                    "else echo MCF_ERR=sqlite:\$OUT; fi; true"
                val (_, qOut) = RootUtil.execSu(qScript, 15)
                if (qOut.contains("MCF_RC=0")) {
                    val pkgs = qOut.lineSequence().map { it.trim() }
                        .filter { it.startsWith("MCF_PKG=") }
                        .map { it.removePrefix("MCF_PKG=") }
                        .filter { it.isNotBlank() }.toSet()
                    return pkgs to "ok-sqlite path=$dbPath checked=${pkgs.size} " +
                        "enabledCol=${built.enabledCol ?: "absent"} $schemaDesc"
                }
                sqliteErr = qOut.lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("MCF_ERR=") }
                    ?.removePrefix("MCF_ERR=")?.take(160) ?: "sqlite-rc-fail"
            } else {
                sqliteErr = "schema-unknown $schemaDesc"
            }
        }
        // 第二阶段 B：base64 回传 db(+wal)，应用落盘后本地探列+同一查询构造
        val b64Script = "echo MCF_PATH=$dbPath; echo MCF_MODE=base64; " +
            "echo MCF_DB64=\$(base64 \"$dbPath\" 2>/dev/null | tr -d '\\n'); " +
            "[ -f \"$dbPath-wal\" ] && echo MCF_WAL64=\$(base64 \"$dbPath-wal\" 2>/dev/null | tr -d '\\n'); true"
        val (code, out) = RootUtil.execSu(b64Script, 15, maxOutChars = 16 * 1024 * 1024)
        if (code != 0 && !out.contains("MCF_MODE=")) {
            return null to "su-fail code=$code out=${out.replace('\n', ' ').take(160)}"
        }
        val parsed = ScopeDbParse.parse(out)
        val db64 = parsed.db64 ?: return null to parsed.reason +
            if (sqliteErr.isEmpty()) "" else " sqlite-err=$sqliteErr"
        // base64 回传：应用自己落盘，SELinux 标签正确；读写打开让 wal 恢复
        return try {
            // v2.12 真机实证：旧目录 cache/lspd_scope 被 root 先建占位
            // （属主 root），应用写文件 EACCES。换新目录名由应用自建，
            // 失败再依次退到 files 子目录、cache 根文件，自愈坏目录；
            // root 只回传 base64 文本，不再往应用目录写任何文件。
            val dbBytes = android.util.Base64.decode(db64, android.util.Base64.DEFAULT)
            val walBytes = if (!parsed.wal64.isNullOrBlank()) {
                android.util.Base64.decode(parsed.wal64, android.util.Base64.DEFAULT)
            } else null
            val candidates = listOf(
                java.io.File(ctx.cacheDir, "lspd_scope2"),
                java.io.File(ctx.filesDir, "lspd_scope"),
                ctx.cacheDir,
            )
            var dbFile: java.io.File? = null
            var lastErr: Throwable? = null
            for (dir in candidates) {
                try {
                    if (!dir.exists()) dir.mkdirs()
                    val f = java.io.File(dir, "modules_config_scope.db")
                    java.io.File(dir, "modules_config_scope.db-shm").delete()
                    f.writeBytes(dbBytes)
                    val walFile = java.io.File(dir, "modules_config_scope.db-wal")
                    if (walBytes != null) walFile.writeBytes(walBytes) else walFile.delete()
                    dbFile = f
                    break
                } catch (t: Throwable) { lastErr = t }
            }
            val dbFileOk = dbFile ?: throw (lastErr ?: IllegalStateException("no writable dir"))
            var db: android.database.sqlite.SQLiteDatabase? = null
            try {
                db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFileOk.absolutePath, null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
                )
                // 本地探列（权威）+ 与 sqlite3 直查共用同一查询构造
                fun tableCols(table: String): List<String> {
                    val cols = mutableListOf<String>()
                    db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                        val nameIdx = c.getColumnIndex("name")
                        while (c.moveToNext()) {
                            (if (nameIdx >= 0) c.getString(nameIdx) else c.getString(1))
                                ?.let { cols.add(it) }
                        }
                    }
                    return cols
                }
                val mcols = tableCols("modules")
                val scols = tableCols("scope")
                val built = ScopeDbQuery.build(ConfigBus.MODULE_PACKAGE, mcols, scols)
                    ?: return null to "${parsed.reason} schema-unknown " +
                        ScopeDbQuery.describe(mcols, scols) +
                        if (sqliteErr.isEmpty()) "" else " sqlite-err=$sqliteErr"
                val set = HashSet<String>()
                db.rawQuery(built.sql, null)
                    .use { c -> while (c.moveToNext()) c.getString(0)?.let { set.add(it) } }
                set to "${parsed.reason} query-ok checked=${set.size} " +
                    "enabledCol=${built.enabledCol ?: "absent"} " +
                    ScopeDbQuery.describe(mcols, scols)
            } finally {
                try { db?.close() } catch (_: Throwable) {}
                // 拷贝库查完删除，不长期留在 cache/files
                try {
                    dbFileOk.delete()
                    java.io.File(dbFileOk.path + "-wal").delete()
                    java.io.File(dbFileOk.path + "-shm").delete()
                } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            null to "${parsed.reason} decode/query-fail:${t.javaClass.simpleName}:${t.message}"
        }
    }

    /** db 已勾选包集合；null=库读不到（来源非 db 或无缓存）。 */
    fun scopeCheckedSet(ctx: Context, refresh: Boolean = true): Set<String>? {
        if (refresh) refreshScopeFromDb(ctx)
        val p = prefs(ctx)
        if (safeString(p, "scope_source", null) != "db") return null
        // 缓存时效（v2.36）：超过 24 小时且刷新没成功视为未知，
        // 取消勾选后不许靠旧缓存继续广播/重启
        val at = safeLong(p, "scope_checked_at", 0L)
        val age = System.currentTimeMillis() - at
        if (at <= 0L || age < 0L || age > 24L * 3600 * 1000) return null
        val csv = safeString(p, "scope_checked_csv", null) ?: return null
        return csv.split(',').filter { it.isNotBlank() }.toSet()
    }

    /** db 判定：true 已勾选 / false 未勾选 / null 读不到（回退心跳）。 */
    fun scopeChecked(ctx: Context, pkg: String, refresh: Boolean = true): Boolean? =
        scopeCheckedSet(ctx, refresh)?.let { pkg in it }

    fun scopeSource(ctx: Context): String =
        safeString(prefs(ctx), "scope_source", null) ?: "unknown"

    /** 心跳是否新鲜（3 天内有诊断回传）：已注入的证据，辅助判定。 */
    fun heartbeatFresh(ctx: Context, pkg: String): Boolean {
        val key = when (pkg) {
            Targets.EARPHONE -> "earphone_diag_at"
            Targets.SETTINGS -> "settings_diag_at"
            else -> return false
        }
        val at = safeLong(prefs(ctx), key, 0L)
        val age = System.currentTimeMillis() - at
        return at > 0L && age in 0 until 24L * 3600 * 1000
    }

    /** 可选作用域是否启用：db 勾选为准，读不到回退心跳。未启用时模块侧
     *  不对它发广播、不重启它、不留残留。拉取回复是例外：它主动来拉说明
     *  已勾选且在运行，定向回给它（includeEarphone/includeSettings）。 */
    fun optionalEnabled(ctx: Context, pkg: String, refresh: Boolean = true): Boolean =
        ScopeClassify.enabled(scopeChecked(ctx, pkg, refresh), heartbeatFresh(ctx, pkg))

    fun earphoneEnabled(ctx: Context, refresh: Boolean = true): Boolean =
        optionalEnabled(ctx, Targets.EARPHONE, refresh)

    fun settingsEnabled(ctx: Context, refresh: Boolean = true): Boolean =
        optionalEnabled(ctx, Targets.SETTINGS, refresh)

    /** 进程是否在运行（root ps 查进程名前缀，含子进程）。 */
    fun processRunning(pkg: String): Boolean {
        val (_, out) = RootUtil.execSu(
            "ps -A -o NAME 2>/dev/null | grep -E '^$pkg(:|\$)' | head -1",
            10,
        )
        return out.isNotBlank()
    }

    /** 配置广播收件名单：过滤目标 4 个恒发；可选作用域仅启用时发。 */
    fun configTargets(
        ctx: Context,
        includeEarphone: Boolean = false,
        includeSettings: Boolean = false,
    ): List<String> {
        val out = Targets.PACKAGES.toMutableList()
        // 广播路径只读缓存不触发 su 探库（审计修正）：电量回传频繁时
        // 周期性 su 弹授权；刷新只在打开页面/诊断/重启时做
        if (includeEarphone || earphoneEnabled(ctx, refresh = false)) out.add(Targets.EARPHONE)
        if (includeSettings || settingsEnabled(ctx, refresh = false)) out.add(Targets.SETTINGS)
        return out
    }

    private val bcSendLock = Any()

    fun sendConfigBroadcast(
        ctx: Context, force: Boolean = false, seq: Long = freshSeq(),
        includeEarphone: Boolean = false, includeSettings: Boolean = false,
        snapshot: FilterConfig? = null,
    ) {
        // 发送串行化（审计修正）：并发时旧 seq 后发会被接收侧丢弃、
        // 最新内容被去重吞掉
        synchronized(bcSendLock) { sendConfigBroadcastLocked(
            ctx, force, seq, includeEarphone, includeSettings, snapshot) }
    }

    private fun sendConfigBroadcastLocked(
        ctx: Context, force: Boolean, seq: Long,
        includeEarphone: Boolean, includeSettings: Boolean,
        snapshot: FilterConfig?,
    ) {
        try {
            // 与文件通道同一份快照（v2.31），同 seq 内容不撕裂
            val v = snapshot ?: currentValues(ctx)
            val wlCsv = v.whitelist.sorted().joinToString(",")
            val bgCsv = FilterConfig.renderBgMap(v.bgMap)
            val bgOptsCsv = BgOpt.renderMap(v.bgOpts)
            val battery3Csv = FilterConfig.renderBattery3Map(v.battery3)
            val conn3Csv = FilterConfig.renderConn3Map(v.conn3)
            // 去重：内容一字未变且 10 秒内刚广播过就跳过。每次 sync 都十二连发，
            // 各目标进程被反复唤醒处理同一份配置（广播风暴），弹窗路径也跟着受累；
            // 新起的进程有主动拉取 + 私有缓存兜底，不靠这波重复广播。
            // conn3 签名剔除时间戳（v2.25）：时间戳每刷新必变，带进去
            // 去重永不命中，接收侧每条 conn3 都触发全量同步广播
            val targets0 = configTargets(ctx, includeEarphone, includeSettings)
            val sig = "${v.enabled}|$wlCsv|${v.bypassUntilMs}|${v.debug}|$bgCsv|$bgOptsCsv|${v.batterySync}|$battery3Csv|${v.batteryKeep}|${FilterConfig.conn3Sig(v.conn3)}|${targets0.joinToString(",")}"
            val nowMs = System.currentTimeMillis()
            // 去重判断与登记必须原子：并发 sync（电量回传线程/设置页操作/拉取回复）
            // 同时进来时，非原子判断会让两边都以为没发过，重复广播一轮。
            val shouldSend = synchronized(bcLock) {
                if (!force && sig == lastBcSig && nowMs - lastBcAt < 10_000L) {
                    false
                } else {
                    lastBcSig = sig
                    lastBcAt = nowMs
                    true
                }
            }
            if (!shouldSend) return
            val targets = targets0
            for (pkg in targets) {
                val intent = Intent(ConfigBus.ACTION).apply {
                    setPackage(pkg)
                    putExtra("token", ConfigBus.TOKEN)
                    putExtra("enabled", v.enabled)
                    putExtra("whitelist", wlCsv)
                    putExtra("bypass_until", v.bypassUntilMs)
                    putExtra("debug", v.debug)
                    putExtra("bg_map", bgCsv)
                    putExtra("bg_opts", bgOptsCsv)
                    putExtra("battery_sync", v.batterySync)
                    putExtra("battery3", battery3Csv)
                    putExtra("conn3", conn3Csv)
                    putExtra("battery_keep", v.batteryKeep)
                    putExtra("seq", seq)
                }
                try { ctx.sendBroadcast(intent) } catch (_: Throwable) {}
            }
            val am = StringBuilder()
            for (pkg in targets) {
                if (am.isNotEmpty()) am.append("; ")
                am.append("am broadcast -a ").append(ConfigBus.ACTION)
                    .append(" -p ").append(pkg)
                    .append(" --es token ").append(ConfigBus.TOKEN)
                    .append(" --ez enabled ").append(if (v.enabled) "true" else "false")
                    .append(" --es whitelist '").append(wlCsv).append("'")
                    .append(" --el bypass_until ").append(v.bypassUntilMs)
                    .append(" --ez debug ").append(if (v.debug) "true" else "false")
                    .append(" --es bg_map '").append(bgCsv).append("'")
                    .append(" --es bg_opts '").append(bgOptsCsv).append("'")
                    .append(" --ez battery_sync ").append(if (v.batterySync) "true" else "false")
                    .append(" --es battery3 '").append(battery3Csv).append("'")
                    .append(" --es conn3 '").append(conn3Csv).append("'")
                    .append(" --ez battery_keep ").append(if (v.batteryKeep) "true" else "false")
                    .append(" --el seq ").append(seq)
            }
            submitAmBroadcast(am.toString())
        } catch (_: Throwable) {}
    }

    /** 给单个（用户自行加进作用域的）包定向发一份配置。
     *  redactWhitelist=true 时不下发白名单（非作用域应用只需要电量三值）。 */
    fun sendConfigBroadcastTo(ctx: Context, pkg: String, redactWhitelist: Boolean = false) {
        try {
            val v = currentValues(ctx)
            val intent = Intent(ConfigBus.ACTION).apply {
                setPackage(pkg)
                putExtra("token", ConfigBus.TOKEN)
                putExtra("enabled", v.enabled)
                putExtra(
                    "whitelist",
                    if (redactWhitelist) "" else v.whitelist.sorted().joinToString(","),
                )
                putExtra("bypass_until", v.bypassUntilMs)
                putExtra("debug", v.debug)
                putExtra("bg_map", FilterConfig.renderBgMap(v.bgMap))
                putExtra("bg_opts", BgOpt.renderMap(v.bgOpts))
                putExtra("battery_sync", v.batterySync)
                putExtra("battery3", FilterConfig.renderBattery3Map(v.battery3))
                putExtra("conn3", FilterConfig.renderConn3Map(v.conn3))
                putExtra("battery_keep", v.batteryKeep)
                putExtra("seq", freshSeq())
            }
            ctx.sendBroadcast(intent)
        } catch (_: Throwable) {}
    }

    private val syncLock = Any()

    // am 广播冗余通道合并（v2.25）：旧版每次广播新起线程跑 su，
    // 并发 sync 时线程无界堆积。单线程 + latest-wins：只留最新一份
    // 命令（配置快照以最新为准），队列深度恒 ≤1。
    private val amLock = Any()
    private var amPending: String? = null
    private var amRunning = false

    private fun submitAmBroadcast(cmd: String) {
        synchronized(amLock) {
            amPending = cmd
            if (amRunning) return
            amRunning = true
        }
        Thread {
            while (true) {
                val next = synchronized(amLock) {
                    val c = amPending
                    amPending = null
                    if (c == null) amRunning = false
                    c
                } ?: break
                try { RootUtil.execSu(next) } catch (_: Throwable) {}
            }
        }.apply { isDaemon = true; name = "mcf-am-bc" }.start()
    }

    // 配置同步合并（v2.25）：单线程执行 + latest-wins，见 SyncCoalescer。
    private val syncCoalescer = SyncCoalescer()

    /** 异步同步：并发请求合并成至多两轮，不再每条回传新起线程堆在锁上。 */
    @Volatile private var syncResultCb: ((Boolean) -> Unit)? = null

    fun syncAsync(
        ctx: Context, force: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (onResult != null) syncResultCb = onResult
        if (!syncCoalescer.offer(force)) return
        val appCtx = ctx.applicationContext ?: ctx
        try {
            Thread {
                var ok = false
                do {
                    try {
                        ok = sync(appCtx, force = syncCoalescer.takeForce())
                    } catch (_: Throwable) {
                        ok = false
                    }
                } while (syncCoalescer.finish())
                val cb = syncResultCb
                syncResultCb = null
                try { cb?.invoke(ok) } catch (_: Throwable) {}
            }.apply { isDaemon = true; name = "mcf-sync" }.start()
        } catch (_: Throwable) {
            syncCoalescer.reset()
        }
    }

    /** 双通道同步：文件（普通进程读）+ 广播（系统进程内存收）。
     *  全程串行：并发 sync 共用同一临时文件会拷到撕裂内容；落盘走
     *  临时文件 + mv 原子替换，读方永远看到完整一份。文件 644 只读。 */
    fun sync(ctx: Context, force: Boolean = false, suTimeoutSec: Long = 20): Boolean =
        synchronized(syncLock) {
            val seq = freshSeq()
            val snapshot = currentValues(ctx)
            val fileOk = try {
                val tmp = File(ctx.cacheDir, "miconnectfilter.conf")
                tmp.writeText(FilterConfig.render(
                    snapshot.enabled, snapshot.whitelist, snapshot.bypassUntilMs,
                    snapshot.debug, snapshot.bgMap, snapshot.bgOpts,
                    snapshot.batterySync, snapshot.battery3, snapshot.batteryKeep,
                    seq, snapshot.conn3,
                ))
                val (code, _) = RootUtil.execSu(
                    "cp ${tmp.absolutePath} $CONF_PATH.new && chmod 644 $CONF_PATH.new && " +
                        "mv $CONF_PATH.new $CONF_PATH",
                    suTimeoutSec,
                )
                code == 0
            } catch (_: Throwable) {
                false
            }
            sendConfigBroadcast(ctx, force, seq, snapshot = snapshot)
            fileOk
        }
}

/**
 * 三值电量存档（设置页进程持有）：蓝牙扩展进程的 hook 捕获三值后广播回传
 * 到这里，落 prefs 并经配置通道同步给全部进程；通知栏与融合中心补值读它。
 * 应用内不显示（用户要求），这里只存值。
 */
object BatteryStore {
    private const val KEY3 = "battery3_map"
    private val lock = Any()

    /** key 形式 MAC -> "左,右,盒"。 */
    fun map3(ctx: Context): Map<String, String> =
        FilterConfig.parseBattery3Map(
            ConfSync.safeString(ConfSync.prefs(ctx), KEY3, "") ?: ""
        )

    /** 写入一台设备的最新三值；值没变返回 false。 */
    fun update3(ctx: Context, mac: String, tripleCsv: String): Boolean =
        synchronized(lock) { update3Locked(ctx, mac, tripleCsv) }

    private fun update3Locked(ctx: Context, mac: String, tripleCsv: String): Boolean {
        val key = MacUtil.keyOf(mac) ?: return false
        val parsed = FilterConfig.parseBattery3Map("$key:$tripleCsv")
        val norm = parsed[key] ?: return false
        val p = ConfSync.prefs(ctx)
        val cur = FilterConfig.parseBattery3Map(ConfSync.safeString(p, KEY3, "") ?: "")
        if (cur[key] == norm) return false
        val next = LinkedHashMap(cur)
        next.remove(key)
        next[key] = norm
        while (next.size > 32) next.remove(next.keys.first())
        // commit 同步落盘：apply 是异步刷盘，应用进程被系统杀掉时可能没刷出去，
        // 落盘里就一直留着旧三值（如 95,95,90），之后每次同步都把进程回滚
        p.edit().putString(KEY3, FilterConfig.renderBattery3Map(next)).commit()
        return true
    }

}

/**
 * 蓝牙进程权威连接态存档（v2.14）：蓝牙进程卡帖三值（槽真实/断开）经
 * BATTERY_SYNC 回传到这里，落 prefs 并随配置广播下发；设置/融合/耳机
 * 判定部分连接优先用它，治各进程只看自己数据误判全断联。
 */
object ConnStore {
    private const val KEY = "conn3_map"
    private val lock = Any()

    fun map(ctx: Context): Map<String, String> =
        FilterConfig.parseConn3Map(
            ConfSync.safeString(ConfSync.prefs(ctx), KEY, "") ?: ""
        )

    /** 写入一台设备的最新连接态（"左,右,盒,时间戳"）；旧时间戳不覆盖新状态。 */
    fun update(ctx: Context, mac: String, connCsv: String): Boolean =
        synchronized(lock) { updateLocked(ctx, mac, connCsv) }

    private fun updateLocked(ctx: Context, mac: String, connCsv: String): Boolean {
        val key = MacUtil.keyOf(mac) ?: return false
        val st = FilterConfig.parseConnState(connCsv) ?: return false
        // 远期 ts 不落盘（v2.31 时钟跳变），防压住正常新记录
        if (st.tsMs - System.currentTimeMillis() > 60_000L) return false
        val p = ConfSync.prefs(ctx)
        val cur = FilterConfig.parseConn3Map(ConfSync.safeString(p, KEY, "") ?: "")
        val curTs = cur[key]?.let { FilterConfig.parseConnState(it)?.tsMs } ?: -1L
        if (st.tsMs <= curTs) return false
        val next = LinkedHashMap(cur)
        next.remove(key)
        next[key] = FilterConfig.renderConnState(st)
        while (next.size > 32) next.remove(next.keys.first())
        p.edit().putString(KEY, FilterConfig.renderConn3Map(next)).commit()
        return true
    }
}

object DeviceNames {
    fun displayName(dev: android.bluetooth.BluetoothDevice): String? {
        val alias = try {
            if (android.os.Build.VERSION.SDK_INT >= 30) dev.alias else null
        } catch (_: Throwable) { null }
        val raw = try { dev.name } catch (_: Throwable) { null }
        return alias?.takeIf { it.isNotBlank() } ?: raw?.takeIf { it.isNotBlank() }
    }

    @Volatile private var bondedCache: Map<String, String> = emptyMap()
    @Volatile private var bondedCacheAt: Long = 0L

    /** 当前已配对设备的 MAC -> 显示名；无蓝牙权限时返回空表（调用方静默跳过）。
     *  30 秒缓存：refreshWhitelist 在主线程调用，bondedDevices 是 binder IPC，
     *  每次刷新都查会拖慢点击响应（v2.12 审计）。 */
    fun bondedNameMap(): Map<String, String> {
        val now = System.currentTimeMillis()
        if (now - bondedCacheAt < 30_000L) return bondedCache
        val result = try {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: return emptyMap()
            val out = HashMap<String, String>()
            for (dev in adapter.bondedDevices ?: emptySet()) {
                val name = displayName(dev) ?: continue
                val mac = MacUtil.normalize(dev.address) ?: continue
                out[mac] = name
            }
            out
        } catch (_: Throwable) {
            emptyMap()
        }
        bondedCache = result
        bondedCacheAt = now
        return result
    }
}

/**
 * 弹窗背景图的本地存储（设置页写、BgProvider 读）：每台设备一张图，
 * 文件 bg_<key>.img（key = "all" 或 MAC 去分隔符大写），prefs 记 bg_mime_<key>、
 * bg_ver_<key>。hook 靠配置里的分配表（key->版本号）挑图并刷新缓存。
 */
object BgStore {
    const val ALL = "all"
    private val lock = Any()

    /** 原子落盘（v2.31）：临时文件+rename，BgProvider 并发读不撕裂。 */
    private fun atomicWrite(dst: File, write: (File) -> Unit) {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        write(tmp)
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }
    private const val LEGACY_FILE = "popup_bg.img"
    private val KEY_OK = Regex("^[A-Za-z0-9_]+$")

    fun validKey(key: String?): String? =
        key?.takeIf { it.matches(KEY_OK) && (it == ALL || MacUtil.macOfKey(it) != null) }

    fun fileFor(ctx: Context, key: String): File = File(ctx.filesDir, "bg_$key.img")

    fun exists(ctx: Context, key: String): Boolean = fileFor(ctx, key).exists()

    fun isGif(ctx: Context, key: String): Boolean =
        ConfSync.prefs(ctx).getString("bg_mime_$key", "") == "image/gif"

    /** 动态图（GIF / 动态 WebP / 视频）：播放控制走帧序列、系统动图或视频直放。 */
    fun isAnimated(ctx: Context, key: String): Boolean {
        val m = ConfSync.prefs(ctx).getString("bg_mime_$key", "")
        return m == "image/gif" || m == "image/webp" || m == "video/frames" || m == "video/mp4"
    }

    /** 视频背景：帧包（video/frames，旧版抽帧）或原视频直放（video/mp4）。 */
    fun isVideo(ctx: Context, key: String): Boolean {
        val m = ConfSync.prefs(ctx).getString("bg_mime_$key", "")
        return m == "video/frames" || m == "video/mp4"
    }

    /** 原视频直放（导入存的是 MP4 原文件，hook 边解边播）。 */
    fun isNativeVideo(ctx: Context, key: String): Boolean =
        ConfSync.prefs(ctx).getString("bg_mime_$key", "") == "video/mp4"

    /** 直放视频的海报帧文件（列表缩略图/设置预览用，导入时存好，避免每次现抓）。
     *  存的是 PNG，后缀就写 .png（旧版 .jpg 后缀存 PNG 内容，已纠正）。 */
    fun posterFile(ctx: Context, key: String): File = File(ctx.filesDir, "bg_${key}_poster.png")

    private fun legacyPosterFile(ctx: Context, key: String): File =
        File(ctx.filesDir, "bg_${key}_poster.jpg")

    fun savePoster(ctx: Context, key: String, bmp: android.graphics.Bitmap) {
        try {
            posterFile(ctx, key).outputStream().use {
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        } catch (_: Throwable) {
        }
    }

    fun posterBitmap(ctx: Context, key: String): android.graphics.Bitmap? = try {
        val f = posterFile(ctx, key).takeIf { it.exists() } ?: legacyPosterFile(ctx, key)
        if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.absolutePath) else null
    } catch (_: Throwable) {
        null
    }

    fun mimeFor(ctx: Context, key: String): String =
        ConfSync.prefs(ctx).getString("bg_mime_$key", null) ?: "image/*"

    /** 已有图片的 key 列表（"all" 在前，其余按 key 排序）。 */
    fun keys(ctx: Context): List<String> {
        val p = ConfSync.prefs(ctx)
        val out = ArrayList<String>()
        for (k in p.all.keys) {
            if (!k.startsWith("bg_ver_")) continue
            val key = k.removePrefix("bg_ver_")
            if (validKey(key) != null && exists(ctx, key)) out.add(key)
        }
        return out.sortedWith(compareBy({ it != ALL }, { it }))
    }

    /** 配置下发用的分配表：只含图片文件还在的 key（删图即从表里消失，hook 不再尝试拉取）。 */
    fun versionMap(ctx: Context): Map<String, Long> {
        val p = ConfSync.prefs(ctx)
        val out = LinkedHashMap<String, Long>()
        for (k in p.all.keys) {
            if (!k.startsWith("bg_ver_")) continue
            val key = k.removePrefix("bg_ver_")
            if (validKey(key) == null) continue
            if (!exists(ctx, key)) continue
            val v = ConfSync.safeLong(p, k, 0L)
            if (v > 0) out[key] = v
        }
        return out
    }

    /** 保存图片字节并递增该 key 的版本号。返回新版本号。 */
    fun save(ctx: Context, key: String, bytes: ByteArray, mime: String): Long =
        synchronized(lock) { saveLocked(ctx, key, bytes, mime) }

    private fun saveLocked(ctx: Context, key: String, bytes: ByteArray, mime: String): Long {
        atomicWrite(fileFor(ctx, key)) { it.writeBytes(bytes) }
        try { posterFile(ctx, key).delete() } catch (_: Throwable) {}
        try { legacyPosterFile(ctx, key).delete() } catch (_: Throwable) {}
        val p = ConfSync.prefs(ctx)
        val v = ConfSync.safeLong(p, "bg_ver_$key", 0L) + 1
        p.edit().putString("bg_mime_$key", mime).putLong("bg_ver_$key", v)
            .remove("bg_frames_$key").apply()
        return v
    }

    /** 从文件存背景（大帧包流式落盘用，不经内存整包）；记账与 save 一致。 */
    fun saveFile(ctx: Context, key: String, src: File, mime: String): Long =
        synchronized(lock) { saveFileLocked(ctx, key, src, mime) }

    private fun saveFileLocked(ctx: Context, key: String, src: File, mime: String): Long {
        atomicWrite(fileFor(ctx, key)) { src.copyTo(it, overwrite = true) }
        try { posterFile(ctx, key).delete() } catch (_: Throwable) {}
        try { legacyPosterFile(ctx, key).delete() } catch (_: Throwable) {}
        val p = ConfSync.prefs(ctx)
        val v = ConfSync.safeLong(p, "bg_ver_$key", 0L) + 1
        p.edit().putString("bg_mime_$key", mime).putLong("bg_ver_$key", v)
            .remove("bg_frames_$key").apply()
        return v
    }

    /** 清除某 key 的背景：删文件、递增版本号（hook 收到新版本后拉不到图，自然不显示）。 */
    fun clear(ctx: Context, key: String): Long =
        synchronized(lock) { clearLocked(ctx, key) }

    private fun clearLocked(ctx: Context, key: String): Long {
        try { fileFor(ctx, key).delete() } catch (_: Throwable) {}
        try { posterFile(ctx, key).delete() } catch (_: Throwable) {}
        try { legacyPosterFile(ctx, key).delete() } catch (_: Throwable) {}
        val p = ConfSync.prefs(ctx)
        val v = ConfSync.safeLong(p, "bg_ver_$key", 0L) + 1
        p.edit().remove("bg_mime_$key").remove("bg_opt_$key").remove("bg_frames_$key")
            .putLong("bg_ver_$key", v).apply()
        return v
    }

    /** 把背景从一组 key 搬到另一组 key（文件/海报/帧信息一起搬；播放设置由调用方随后写入新 key）。 */
    fun move(ctx: Context, fromKeys: List<String>, toKeys: List<String>) =
        synchronized(lock) { moveLocked(ctx, fromKeys, toKeys) }

    private fun moveLocked(ctx: Context, fromKeys: List<String>, toKeys: List<String>) {
        val src = fromKeys.firstOrNull { exists(ctx, it) } ?: return
        val mime = mimeFor(ctx, src) ?: "application/octet-stream"
        val frames = frameInfo(ctx, src)
        val posterSrc = posterFile(ctx, src).takeIf { it.exists() } ?: legacyPosterFile(ctx, src)
        val hasPoster = posterSrc.exists()
        for (k in toKeys) {
            if (k == src) continue
            atomicWrite(fileFor(ctx, k)) { fileFor(ctx, src).copyTo(it, overwrite = true) }
            val p = ConfSync.prefs(ctx)
            val v = ConfSync.safeLong(p, "bg_ver_$k", 0L) + 1
            p.edit().putString("bg_mime_$k", mime).putLong("bg_ver_$k", v)
                .remove("bg_frames_$k").apply()
            if (frames != null) setFrameInfo(ctx, k, frames.first, frames.second)
            if (hasPoster) {
                posterSrc.copyTo(posterFile(ctx, k), overwrite = true)
            } else {
                try { posterFile(ctx, k).delete() } catch (_: Throwable) {}
                try { legacyPosterFile(ctx, k).delete() } catch (_: Throwable) {}
            }
        }
        for (k in fromKeys) {
            if (k !in toKeys) clearLocked(ctx, k)
        }
    }

    /** 某 key 的播放/显示选项。 */
    fun optFor(ctx: Context, key: String): BgOpt =
        BgOpt.parse(ConfSync.prefs(ctx).getString("bg_opt_$key", null))

    fun setOpt(ctx: Context, key: String, opt: BgOpt) {
        ConfSync.prefs(ctx).edit().putString("bg_opt_$key", opt.render()).apply()
    }

    /** 配置下发用的选项表：只含图片还在的 key、且与默认不同的。 */
    fun optsMap(ctx: Context): Map<String, BgOpt> {
        val out = LinkedHashMap<String, BgOpt>()
        for (key in keys(ctx)) {
            val opt = optFor(ctx, key)
            if (opt != BgOpt.DEFAULT) out[key] = opt
        }
        return out
    }

    /** GIF 帧信息（帧数 to 总时长 ms），导入时解码一次缓存下来，列表显示用；非 GIF 返回 null。 */
    fun frameInfo(ctx: Context, key: String): Pair<Int, Long>? {
        val s = ConfSync.prefs(ctx).getString("bg_frames_$key", null) ?: return null
        val p = s.split(':')
        if (p.size < 2) return null
        val n = p[0].toIntOrNull() ?: return null
        val ms = p[1].toLongOrNull() ?: return null
        return n to ms
    }

    fun setFrameInfo(ctx: Context, key: String, frames: Int, totalMs: Long) {
        ConfSync.prefs(ctx).edit().putString("bg_frames_$key", "$frames:$totalMs").apply()
    }

    /** 这张图在界面上的称呼：全部设备 / 白名单里的设备名（或 MAC）。 */
    fun labelFor(ctx: Context, key: String): String {
        if (key == ALL) return "全部设备"
        val mac = MacUtil.macOfKey(key) ?: return key
        val hit = ConfSync.readWhitelist(ConfSync.prefs(ctx)).firstOrNull { it.first == mac }
        val label = hit?.second?.takeIf { it.isNotBlank() && it != mac }
        return label ?: mac
    }

    /** v1.21 的单图（popup_bg.img + bg_version）迁移成「全部设备」图，只做一次。 */
    fun migrateIfNeeded(ctx: Context) {
        try {
            val p = ConfSync.prefs(ctx)
            val legacy = File(ctx.filesDir, LEGACY_FILE)
            if (!legacy.exists()) return
            val allFile = fileFor(ctx, ALL)
            if (!allFile.exists()) {
                legacy.copyTo(allFile, overwrite = true)
                val v = p.getLong("bg_version", 0L)
                p.edit()
                    .putString("bg_mime_$ALL", p.getString("bg_mime", "image/jpeg") ?: "image/jpeg")
                    .putLong("bg_ver_$ALL", if (v > 0) v else 1L)
                    .apply()
            }
            legacy.delete()
            p.edit().remove("bg_version").remove("bg_mime").apply()
        } catch (_: Throwable) {}
    }
}
