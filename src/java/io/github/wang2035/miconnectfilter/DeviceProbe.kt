package io.github.wang2035.miconnectfilter

import android.app.Notification
import android.bluetooth.le.ScanResult
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import java.util.IdentityHashMap

/**
 * 从 Intent / Notification / 方法参数里提取设备画像（运行在目标进程内）。
 *
 * 提取策略（深度受限、防循环）：
 *  - BluetoothDevice 对象：直接取 address / name / bondState（最可靠）
 *  - String：用正则扫 MAC，同时收集文本用于品牌/场景判定
 *  - Bundle / Intent extras：递归展开
 *  - 其它 Parcelable：只收其 toString 文本，不反射私有字段，避免破坏系统进程稳定性
 *
 * 配对判定：拿到 MAC 后用 BluetoothAdapter 的配对表复核（30 秒缓存快照）；
 * 严格白名单下已配对但不在名单的小米耳机弹窗仍拦，非弹窗的已配对流程放行。
 */
object DeviceProbe {

    private const val MAX_DEPTH = 4

    private val POPUP_MARKERS = listOf(
        "fastconnect", "fast_connect", "fastpair", "fast_pair", "quickconnect",
        "popup", "popwindow", "discovery", "discover", "nearby", "earphone",
        "headset", "buds", "妙享", "快连", "发现弹窗",
    )
    private val DISCOVERY_MARKERS = listOf(
        "fastconnect", "fast_connect", "fastpair", "discovery", "discover", "scanresult",
    )

    class Acc {
        val macs = LinkedHashSet<String>()
        val macCandidates = LinkedHashSet<String>()
        val texts = StringBuilder()
        var deviceName: String? = null
        var bondState: Int? = null
        var sawXiaomiVendor: Boolean = false
        // 第一个 BluetoothDevice 对象的字段同源保存：Intent 里混多台设备时，
        // MAC/名字/配对状态必须来自同一台，不许跨设备拼凑判定
        var devMac: String? = null
        var devName: String? = null
        var devBondState: Int? = null

        var nodes = 0

        fun addText(s: String?) {
            if (s.isNullOrEmpty()) return
            // 单串截断（审计修正）：超大字符串整串入内存+全文正则卡热路径
            val t = if (s.length > 2048) s.substring(0, 2048) else s
            if (texts.length < 8192) {
                texts.append(t, 0, minOf(t.length, 8192 - texts.length)).append('\n')
            }
            for (m in MacUtil.extractMacs(t)) macs.add(m)
            for (m in MacUtil.extractMacCandidates(t)) macCandidates.add(m)
            // 小米厂商 ID 0x038F 只认结构化字段（扫描记录 MSD key / 厂商数据
            // 字节），不认文本子串：任意文本里出现 038F 字样不算小米耳机
        }
    }

    private fun walk(acc: Acc, value: Any?, depth: Int, seen: IdentityHashMap<Any, Boolean>) {
        if (value == null || depth > MAX_DEPTH) return
        if (++acc.nodes > 256) return // 广度封顶，防大 Bundle/列表卡热路径
        try {
            when (value) {
                is BluetoothDevice -> {
                    val mac = try { MacUtil.normalize(value.address) } catch (_: Throwable) { null }
                    val name = try { value.name } catch (_: Throwable) { null }
                    val bond = try { value.bondState } catch (_: Throwable) { null }
                    if (mac != null) acc.macs.add(mac)
                    if (name != null) {
                        if (acc.deviceName == null) acc.deviceName = name
                        acc.addText(name)
                    }
                    if (bond != null) acc.bondState = bond
                    if (acc.devMac == null && mac != null) {
                        acc.devMac = mac
                        acc.devName = name
                        acc.devBondState = bond
                    }
                }
                is CharSequence -> acc.addText(value.toString())
                is Intent -> {
                    if (seen.put(value, true) != null) return
                    acc.addText(value.action)
                    acc.addText(value.component?.className)
                    acc.addText(value.dataString)
                    walk(acc, value.extras, depth + 1, seen)
                }
                is Bundle -> {
                    if (seen.put(value, true) != null) return
                    for (key in value.keySet()) {
                        if (acc.nodes > 256) break
                        try {
                            acc.addText(key)
                            @Suppress("DEPRECATION")
                            walk(acc, value.get(key), depth + 1, seen)
                        } catch (_: Throwable) {}
                    }
                }
                is Notification -> {
                    if (seen.put(value, true) != null) return
                    try { acc.addText(value.channelId) } catch (_: Throwable) {}
                    try { acc.addText(value.tickerText?.toString()) } catch (_: Throwable) {}
                    walk(acc, value.extras, depth + 1, seen)
                }
                is Array<*> -> for (e in value) {
                    if (acc.nodes > 256) break
                    walk(acc, e, depth + 1, seen)
                }
                is Iterable<*> -> for (e in value) {
                    if (acc.nodes > 256) break
                    walk(acc, e, depth + 1, seen)
                }
                is ByteArray -> {
                    // 厂商数据里找小米 0x038F（小端 8F 03），只扫前 4KB
                    for (i in 0 until minOf(value.size, 4096) - 1) {
                        if (value[i] == 0x8F.toByte() && value[i + 1] == 0x03.toByte()) {
                            acc.sawXiaomiVendor = true; break
                        }
                    }
                    // 广播/厂商数据里常嵌经典地址（正序或逆序 6 字节）：与配对表
                    // 对上才采信，认出「BLE 广播地址背后的自家耳机」
                    bondedSnapshot()
                    val patterns = bondedPatternsCache
                    if (!patterns.isNullOrEmpty() && value.size >= 6) {
                        for ((bm, bytes) in patterns) {
                            for (rev in listOf(false, true)) {
                                val pat = if (rev) bytes.reversed() else bytes
                                var i = 0
                                while (i + 6 <= minOf(value.size, 4096)) {
                                    var ok = true
                                    for (j in 0 until 6) {
                                        if (value[i + j] != pat[j]) { ok = false; break }
                                    }
                                    if (ok) { acc.macs.add(bm); break }
                                    i++
                                }
                            }
                        }
                    }
                }
                is Number, is Boolean -> Unit
                else -> acc.addText(value.toString())
            }
        } catch (_: Throwable) {}
    }

    // 配对表缓存：扫描回调里逐条走 binder 查 bondedDevices 全表太贵（设备互联
    // 扫描密集时是持续功耗/延迟），30 秒内复用同一份快照（MAC 集合 + 名字集合）。
    // 查不到（适配器不可用/异常）返回 null 且不更新缓存，保持原有 null 语义。
    private const val BONDED_TTL_MS = 30_000L
    private val bondedLock = Any()
    @Volatile private var bondedCacheAtMs = 0L
    @Volatile private var bondedMacsCache: Set<String>? = null
    @Volatile private var bondedNamesCache: Set<String>? = null
    @Volatile private var bondedFailAtMs = -10_000L
    @Volatile private var bondedPatternsCache: List<Pair<String, List<Byte>>>? = null

    /** 配对快照 (MAC 集合, 名字集合)；30 秒内用缓存，过期同步刷新；查不到返回 null。 */
    private fun bondedSnapshot(): Pair<Set<String>, Set<String>>? {
        val now = SystemClock.elapsedRealtime()
        val macs = bondedMacsCache
        val names = bondedNamesCache
        if (macs != null && names != null && now - bondedCacheAtMs < BONDED_TTL_MS) {
            return macs to names
        }
        synchronized(bondedLock) {
            val now2 = SystemClock.elapsedRealtime()
            val m2 = bondedMacsCache
            val n2 = bondedNamesCache
            if (m2 != null && n2 != null && now2 - bondedCacheAtMs < BONDED_TTL_MS) {
                return m2 to n2
            }
            // 刷新失败回退旧快照：旧版直接返回 null，判定侧把新配对耳机当
            // 未配对拦（配对后 30 秒内弹窗被误拦就是这么来的）
            // 旧快照最大年龄 10 分钟：取消配对不许无限期沿用（v2.36）
            val stale = if (m2 != null && n2 != null &&
                now2 - bondedCacheAtMs < 600_000L) m2 to n2 else null
            // 失败负缓存退避（审计修正）：旧版失败不记时间戳，
            // 每次探针立刻重试 binder IPC
            if (now2 - bondedFailAtMs < 5_000L) return stale
            return try {
                val adapter = BluetoothAdapter.getDefaultAdapter() ?: run {
                    bondedFailAtMs = now2
                    return stale
                }
                val bonded = adapter.bondedDevices ?: run {
                    bondedFailAtMs = now2
                    return stale
                }
                val newMacs = HashSet<String>()
                val newNames = HashSet<String>()
                for (dev in bonded) {
                    try { MacUtil.normalize(dev.address)?.let { newMacs.add(it) } } catch (_: Throwable) {}
                    try {
                        // 别名与原名都入集：弹窗可能显示原广播名，只存别名会认不出自家耳机
                        if (android.os.Build.VERSION.SDK_INT >= 30) {
                            dev.alias?.lowercase()?.let { newNames.add(it) }
                        }
                        dev.name?.lowercase()?.let { newNames.add(it) }
                    } catch (_: Throwable) {}
                }
                bondedMacsCache = newMacs
                bondedNamesCache = newNames
                bondedPatternsCache = newMacs.mapNotNull { bm ->
                    val bytes = bm.split(':').mapNotNull { it.toIntOrNull(16)?.toByte() }
                    if (bytes.size == 6) bm to bytes else null
                }
                bondedCacheAtMs = now2
                newMacs to newNames
            } catch (_: Throwable) {
                bondedFailAtMs = now2
                stale
            }
        }
    }

    /** 系统配对表里的全部设备名（小写），供只有名字、没有 MAC 的场景（悬浮窗文字）复核。 */
    fun bondedNames(): Set<String>? = bondedSnapshot()?.second

    /** 按名字查配对表：true=同名设备已配对；false=配对表可查且无此名；null=查不了。 */
    fun resolveBondedByName(name: String?): Boolean? {
        if (name.isNullOrBlank()) return null
        val names = bondedNames() ?: return null
        return names.contains(name.trim().lowercase())
    }

    /**
     * 悬浮窗/对话框文字 -> 画像。窗口里通常只有设备名（偶尔有 MAC），
     * 配对复核走 MAC 优先、名字兜底；bonded 能确认 false 时视为已核实未配对，
     * 调用方据此把 strongDiscovery 置 true（已展示的弹窗 + 已核实未配对，足够拦截）。
     */
    fun fromTexts(texts: List<String>): Probe {
        val acc = Acc()
        for (t in texts) acc.addText(t)
        // 粘连候选与配对表对上才采信为 MAC（白名单校验在判定层做）
        val bondedMacs = bondedSnapshot()?.first
        val mac = acc.macs.firstOrNull()
            ?: acc.macCandidates.firstOrNull { bondedMacs?.contains(it) == true }
        // 设备名：文字里第一条能被识别为小米耳机的，或最长的一条候选
        val name = texts.firstOrNull { FilterCore.isXiaomiEarbudName(it) }
            ?: acc.deviceName
            ?: texts.maxByOrNull { it.length }
        val bonded: Boolean? = resolveBonded(mac) ?: resolveBondedByName(name)
        val xiaomi = acc.sawXiaomiVendor || FilterCore.isXiaomiEarbudName(name) ||
            texts.any { FilterCore.isXiaomiEarbudName(it) }
        return Probe(
            mac = mac,
            bonded = bonded,
            deviceName = name,
            xiaomiEarbud = xiaomi,
            popupContext = true,
            strongDiscovery = bonded == false,
            macCandidates = acc.macCandidates.toList(),
            allMacs = acc.macs.toList(),
        )
    }

    /** 查系统配对表：true=已配对；false=配对表可查且不在表里；null=查不了。走 30 秒缓存快照。 */
    fun resolveBonded(mac: String?): Boolean? {
        if (mac == null) return null
        val snap = bondedSnapshot()
        if (snap != null) return snap.first.contains(mac)
        // 配对表查不到：退回单设备 bondState 复核，确认已配对才 true，其余保持 null
        return try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
            val remote = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { null }
                ?: return null
            if (remote.bondState == BluetoothDevice.BOND_BONDED) true else null
        } catch (_: Throwable) {
            null
        }
    }

    /** BLE 扫描结果 -> 画像：小米耳机的广播里带厂商 ID 0x038F，是最可靠的识别点。 */
    fun fromScanResult(result: ScanResult?): Probe {
        if (result == null) return Probe()
        val acc = Acc()
        walk(acc, result.device, 0, IdentityHashMap())
        try {
            val record = result.scanRecord
            if (record != null) {
                record.deviceName?.let {
                    if (acc.deviceName == null) acc.deviceName = it
                    acc.addText(it)
                }
                val msd = record.manufacturerSpecificData
                if (msd != null) {
                    for (i in 0 until msd.size()) {
                        if (msd.keyAt(i) == 0x038F) acc.sawXiaomiVendor = true
                    }
                }
            }
        } catch (_: Throwable) {}
        val probe = buildProbe(acc, sitePopup = true)
        return probe.copy(strongDiscovery = probe.bonded == false || acc.bondState == BluetoothDevice.BOND_NONE)
    }

    fun fromValues(sitePopup: Boolean, values: List<Any?>): Probe {
        val acc = Acc()
        val seen = IdentityHashMap<Any, Boolean>()
        for (v in values) walk(acc, v, 0, seen)
        return buildProbe(acc, sitePopup)
    }

    fun fromIntent(intent: Intent?, sitePopup: Boolean = false): Probe {
        val acc = Acc()
        walk(acc, intent, 0, IdentityHashMap())
        return buildProbe(acc, sitePopup)
    }

    fun fromNotification(notification: Notification?, tag: String?): Probe {
        val acc = Acc()
        acc.addText(tag)
        walk(acc, notification, 0, IdentityHashMap())
        val text = acc.texts.toString().lowercase()
        val sitePopup = POPUP_MARKERS.any { text.contains(it) }
        return buildProbe(acc, sitePopup)
    }

    private fun buildProbe(acc: Acc, sitePopup: Boolean): Probe {
        val text = acc.texts.toString()
        val lower = text.lowercase()
        // 有结构化设备对象时 MAC/名字/配对状态同源取它，不与文本里的其它设备拼凑。
        // 无结构化对象且严格提取不到时，粘连候选与配对表对上才采信。
        val bondedMacs = if (acc.devMac == null && acc.macs.isEmpty()) bondedSnapshot()?.first else null
        val mac = acc.devMac ?: acc.macs.firstOrNull()
            ?: acc.macCandidates.firstOrNull { bondedMacs?.contains(it) == true }
        val bondState = if (acc.devMac != null) acc.devBondState else acc.bondState
        val bonded: Boolean? = when {
            bondState == BluetoothDevice.BOND_BONDED -> true
            bondState == BluetoothDevice.BOND_NONE || bondState == BluetoothDevice.BOND_BONDING ->
                resolveBonded(mac) ?: false
            else -> resolveBonded(mac)
        }
        val popup = sitePopup || POPUP_MARKERS.any { lower.contains(it) }
        var strong = DISCOVERY_MARKERS.any { lower.contains(it) } &&
            (bondState == BluetoothDevice.BOND_NONE)
        // 纯文字的发现提示（通知/弹窗里只有“发现 Redmi Buds，点击连接”这类文案、没有 MAC）：
        //带发现语义且没有“已连接”时，也算强发现信号；已连接类文案不拦。
        if (!strong && popup) {
            val discoveryText = lower.contains("发现") || lower.contains("点击连接") ||
                lower.contains("快速连接") || lower.contains("tap to connect") ||
                lower.contains("click to connect")
            val connectedText = lower.contains("已连接") || lower.contains("已配对")
            if (discoveryText && !connectedText) strong = true
        }
        val xiaomi = acc.sawXiaomiVendor || FilterCore.isXiaomiEarbudName(acc.deviceName) ||
            FilterCore.isXiaomiEarbudName(text)
        return Probe(
            mac = mac,
            bonded = bonded,
            deviceName = if (acc.devMac != null) acc.devName ?: acc.deviceName else acc.deviceName,
            xiaomiEarbud = xiaomi,
            popupContext = popup,
            strongDiscovery = strong,
            macCandidates = acc.macCandidates.toList(),
            allMacs = acc.macs.toList(),
        )
    }
}
