package io.github.wang2035.miconnectfilter

import java.io.File

/**
 * 妙享快连 - 纯逻辑核心（无 Android 依赖，可 JVM 单测）。
 *
 * 判定原则（按顺序，命中即返回）：
 *  1) 模块未启用 -> PASS（不干预）
 *  2) 临时放行窗口内（添加新设备用，最长 5 分钟）-> ALLOW
 *  3) 已配对（bonded）：弹窗场景 + 小米系耳机 + MAC 已知 + 不在白名单 -> BLOCK
 *     （严格白名单写死、无开关，用户拍板）；其余已配对场景一律 ALLOW，
 *     开盖动画 / 降噪卡片 / 跨设备流转不受影响。
 *  4) MAC 在白名单 -> ALLOW
 *  5) 非弹窗场景 -> PASS；非小米系耳机 -> PASS
 *  6) 弹窗场景 + 小米系耳机 + 未确认配对 + 不在白名单：MAC 已知 -> BLOCK；
 *     MAC 拿不到时只有强发现信号才 BLOCK，拿不准一律 PASS。
 *
 * 本核心只做判定；是否拦截由调用方（hook 层）按返回的 BLOCK 执行，
 * 只作用于 Targets 四个目标进程内带设备信息的弹窗入口。
 */
enum class Decision { ALLOW, BLOCK, PASS }

/**
 * 弹窗背景播放/显示选项（每个背景 key 一份，随配置下发）：
 * mode：0=循环 1=播一次停在最后一帧 2=往返（正放完倒放）；speedPct：播放速度百分比；
 * focusX/focusY：显示区域中心（千分比）；scalePct：区域缩放（100=刚好填满卡片，越大越放大）；
 * fontColor：这个背景的弹窗字体颜色（0=系统 1=白字 2=黑字，只对贴了这个背景的弹窗生效）。
 */
data class BgOpt(
    // 默认播一次停在最后一帧（用户 2026-11-16 定），要循环/往返在背景设置里改
    val mode: Int = 1,
    val speedPct: Int = 100,
    val focusX: Int = 500,
    val focusY: Int = 500,
    val scalePct: Int = 100,
    val fontColor: Int = 0,
) {
    /** "mode:speed:fx:fy:scale[:font]"（font=0 时省略，兼容旧格式） */
    fun render(): String {
        val base = "$mode:$speedPct:$focusX:$focusY:$scalePct"
        return if (fontColor != 0) "$base:$fontColor" else base
    }

    companion object {
        const val MODE_LOOP = 0
        const val MODE_ONCE = 1
        const val MODE_PINGPONG = 2
        val DEFAULT = BgOpt()

        fun parse(text: String?): BgOpt {
            if (text.isNullOrBlank()) return DEFAULT
            val p = text.split(':')
            if (p.size < 5) return DEFAULT
            return BgOpt(
                mode = (p[0].toIntOrNull() ?: 1).coerceIn(0, 2),
                speedPct = (p[1].toIntOrNull() ?: 100).coerceIn(25, 300),
                focusX = (p[2].toIntOrNull() ?: 500).coerceIn(0, 1000),
                focusY = (p[3].toIntOrNull() ?: 500).coerceIn(0, 1000),
                scalePct = (p[4].toIntOrNull() ?: 100).coerceIn(100, 300),
                fontColor = if (p.size >= 6) {
                    (p[5].toIntOrNull() ?: 0).coerceIn(0, 2)
                } else {
                    0
                },
            )
        }

        /** "all:<opt>,AABBCC112233:<opt>" <-> 分配表。 */
        fun parseMap(text: String?): Map<String, BgOpt> {
            if (text.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, BgOpt>()
            for (part in text.split(',')) {
                val t = part.trim()
                if (t.isEmpty()) continue
                val i = t.indexOf(':')
                if (i <= 0) continue
                val key = t.substring(0, i).trim().lowercase()
                    .takeIf { it == FilterConfig.BG_ALL_KEY || it.matches(Regex("^[0-9a-f]{12}$")) }
                    ?: continue
                out[if (key == FilterConfig.BG_ALL_KEY) key else key.uppercase()] =
                    parse(t.substring(i + 1))
            }
            return out
        }

        fun renderMap(map: Map<String, BgOpt>): String =
            map.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value.render()}" }
    }
}

/** 蓝牙进程权威连接态（v2.14）：左/右/盒槽值 -1 = 该部位断开，
 *  0..100 = 真实电量；tsMs 为蓝牙进程上报时刻（防陈旧）。
 *  seenMask（v2.22）：本轮连接会话里出现过真实值的部位掩码
 *  （bit0=盒 bit1=左 bit2=右）。耳机拿出来关盖太快、手机还没连上
 *  就关盖时，连接里只有耳机（或单只），盒/另一只从未出现过——
 *  这类部位不许用保住的旧值补「断」，只有本轮见过真实值、之后
 *  断开的部位才补。旧格式无 seenMask 时默认全见过（不门控）。 */
data class ConnState(
    val left: Int, val right: Int, val box: Int, val tsMs: Long,
    val seenMask: Int = 0b111,
    /** 充电掩码（v2.30，bit0=盒 bit1=左 bit2=右）：卡帖原始值 bit7。
     *  旧版 conn3 不带充电信息，开盖权威值刷新时本地无效槽充电位
     *  是 0，融合/耳机/设置重渲染把充电图标抹掉（截图实证）。 */
    val chargeMask: Int = 0,
    /** chargeMask 是否可信（v2.31）：旧 4/5 段格式无充电信息，
     *  chargeMask=0 与「确认未充电」不可区分，合并时不许抹本地充电位。 */
    val chargeKnown: Boolean = true,
) {
    /** 真实槽掩码（bit0=盒 bit1=左 bit2=右，与 FusionBatteryFill 一致）。 */
    val realMask: Int
        get() = (if (box in 0..100) 1 else 0) or
            (if (left in 0..100) 2 else 0) or
            (if (right in 0..100) 4 else 0)
    val anyReal: Boolean get() = realMask != 0
    val allReal: Boolean get() = realMask == 0b111
}

/**
 * 权威连接态裁决（v2.14，纯逻辑可 JVM 测）。右耳连着、左耳与盒断开时，
 * 设置/融合/耳机各进程拿到全 -1 或残留旧值，误判全断联，keep 关就不
 * 显示（真机实证）。蓝牙进程卡帖三值（raw=255,100,255）才是权威：
 * 新鲜（5 分钟内）时以它为准合并六元表与连接态——部分连接缺位照补
 * 不受 keep 挡，确认全断联才走 keep 门控；过期/无状态回退本地判定。
 */
object ConnAuthority {
    const val MAX_AGE_MS = 5L * 60_000L

    fun fresh(state: ConnState?, nowMs: Long): Boolean =
        // 未来时间戳（时钟跳变）只容忍 60 秒偏差，远期 ts 不算新鲜（v2.31）
        state != null && nowMs - state.tsMs in -60_000L..MAX_AGE_MS

    /**
     * 合并六元表 [盒,左,右,盒充,左充,右充]：新鲜时权威槽覆盖本地
     * （真实槽用权威值、断开槽强制 -1，治 metadata 残留旧值）；
     * 充电标志跟值来源走（v2.30 权威态带 chargeMask）。返回 (六元表, 来源)。
     */
    fun mergeSix(
        localSix: List<Int>, state: ConnState?, nowMs: Long,
        localRealWins: Boolean = false,
    ): Pair<List<Int>, String> {
        if (!fresh(state, nowMs)) {
            return localSix to if (state == null) "local" else "stale"
        }
        val st = state!!
        // localRealWins（v2.27，设置详情/融合卡片）：本地槽是系统刚渲染的
        // 真实值（详情页文本/融合 power），开盖后它先变真实、权威态经
        // 闸门+同步滞后数秒仍是部分连接，旧合并把真实槽压回 -1 再补
        // 「断」，卡片定格断联值。本地真实槽不许被权威断开槽覆盖；
        // 本地无效槽仍用权威值（auth-real-refresh 靠它）。默认关，
        // metadata 残留旧值的路径（耳机 app 等）保持权威优先不变。
        fun slot(auth: Int, localIdx: Int): Int {
            val local = localSix.getOrNull(localIdx) ?: -1
            return if (localRealWins && local in 0..100 && auth !in 0..100) local else auth
        }
        // 充电位跟值来源走（v2.30）：权威真实槽用权威充电掩码，
        // 本地真实槽（localRealWins）保留本地充电位，无效/补值槽 0
        // 不伪造充电。旧版一律保留本地，本地无效槽充电位恒 0，
        // 开盖权威值刷新重渲染后充电图标消失。
        fun charge(auth: Int, localIdx: Int, bit: Int): Int {
            val local = localSix.getOrNull(localIdx) ?: -1
            val localCharge = localSix.getOrElse(localIdx + 3) { 0 }.coerceIn(0, 1)
            return when {
                // 真实槽充电取或（v2.35）：权威掩码可能被不带 bit7 的
                // 卡帖源擦成 0（诊断实证），本地系统六元表该槽真实且
                // 充电时不许被权威 0 抹掉；本地无效槽的残留充电位
                // 不算（local 须真实），补值/断开槽仍 0 不伪造。
                auth in 0..100 && st.chargeKnown ->
                    if (st.chargeMask and bit != 0 ||
                        (local in 0..100 && localCharge == 1)) 1 else 0
                auth in 0..100 -> localCharge
                localRealWins && local in 0..100 -> localCharge
                else -> 0
            }
        }
        val six = listOf(
            slot(st.box, 0), slot(st.left, 1), slot(st.right, 2),
            charge(st.box, 0, 1), charge(st.left, 1, 2), charge(st.right, 2, 4),
        )
        val src = when {
            st.allReal -> "auth-full"
            localRealWins && six.take(3).all { it in 0..100 } -> "auth-partial+local-real"
            st.anyReal -> "auth-partial"
            else -> "auth-none"
        }
        return six to src
    }

    /** 补值 seen 门控掩码（v2.25 与新鲜度解耦）：有记录就一直门控——
     *  seen 是会话事实（本轮哪几个部位连上过），不随 5 分钟新鲜度过期；
     *  旧版过期即全见过，关盖太快单耳连、佩戴超 5 分钟后盒/另一耳
     *  又会被旧值补上。无记录才不门控（全见过）。nowMs 保留签名兼容。 */
    fun seenMask(state: ConnState?, nowMs: Long): Int =
        // 远期 ts 记录（时钟跳变残留）不门控；seen 恒含当前真实槽（v2.31）
        state?.takeIf { it.tsMs - nowMs <= 60_000L }
            ?.let { (it.seenMask or it.realMask) and 0b111 } ?: 0b111

    /**
     * 会话 seen 累积（蓝牙进程上报时算）：会话以全断联→连接为界——
     * 上一状态确认全断联（或无状态）时新连接重置 seen 为当前真实槽；
     * 连接中 seen 只增不减；全断联时保留 seen（全断联保留显示靠它，
     * 下一轮连接才重置）。上一状态过期但仍有真实槽时继承 seen：
     * 佩戴中长时间无卡帖不算新会话，别把开盖时见过的盒清掉。
     */
    fun nextSeen(prev: ConnState?, realMask: Int, sessionStartMs: Long = 0L): Int = when {
        realMask == 0 -> ((prev?.seenMask ?: 0b111) or (prev?.realMask ?: 0)) and 0b111
        // 进程重启后缓存里的上一状态是重启前的会话事实（v2.33）：蓝牙
        // 进程被重启作用域杀掉重拉时，conn3 从私有缓存回来 seen=7，
        // 之后单耳连接继承全见过、没连的部位全补「断」（诊断实证
        // conn3=-1,100,-1 seen=7）。上一状态早于本进程启动即视为
        // 无上一状态，新会话 seen 只认当前真实槽。
        prev == null || !prev.anyReal || prev.tsMs < sessionStartMs ->
            realMask and 0b111
        else -> (prev.seenMask or prev.realMask or realMask) and 0b111
    }

    /**
     * 上报充电掩码裁决（v2.35）：两路上报源一带 bit7 一不带——
     * saveLastBattery 缓存写入原始值带充电位（228=100|0x80），
     * 通知卡帖三值已抹 bit7（恒 100）。旧版两路都当权威充电，
     * 卡帖在缓存写入后 2ms 上报 chargeMask=0 覆盖，限速闸门只留
     * 最新，下发恒 0，融合重写据此藏充电图标（diag_12 实证：
     * 228,100,100→mask=2，紧跟 card post 100,100,100→mask=0）。
     * 充电未知源保留上一掩码中仍真实的槽；断开槽清充电位；
     * 已知源（缓存写入/全断联）以其为准，充电停止靠它清。
     */
    fun nextChargeMask(
        prev: ConnState?, realMask: Int, reportedMask: Int, chargeKnown: Boolean,
    ): Int = (if (chargeKnown) reportedMask else (prev?.chargeMask ?: 0)) and
        realMask and 0b111

    /** 本地六元表真实槽掩码（bit0=盒 bit1=左 bit2=右，六元表序盒/左/右）。 */
    fun localRealMask(six: List<Int>): Int =
        (if (six.getOrNull(0) in 0..100) 1 else 0) or
            (if (six.getOrNull(1) in 0..100) 2 else 0) or
            (if (six.getOrNull(2) in 0..100) 4 else 0)

    /** 关盖跃迁（v2.34）：本地上一轮全真实、这一轮变部分连接（至少一
     *  槽真实）= 仓内耳/盒刚断开的本地证据。此时权威态若仍全真实，
     *  是关盖 conn3 还没经闸门+同步到达 milink，旧权威值不许把本地
     *  无效槽压回真实+充电定格；缺位按 seen 补「断」。开盖方向
     *  （本地部分→权威全真实）不触发，auth-real-refresh 照常。 */
    fun localCloseTransition(prevMask: Int?, localMask: Int): Boolean =
        prevMask == 0b111 && localMask != 0 && localMask != 0b111

    /** 连接态裁决：新鲜时任一真实槽 = 已连接（部分或全），全断开 = false；
     *  过期/无状态回退本地判定。返回 (connected, 来源)。 */
    fun connected(
        state: ConnState?,
        nowMs: Long,
        local: Boolean?,
    ): Pair<Boolean?, String> {
        if (!fresh(state, nowMs)) {
            return local to if (state == null) "local" else "stale"
        }
        val st = state!!
        val src = when {
            st.allReal -> "auth-full"
            st.anyReal -> "auth-partial"
            else -> "auth-none"
        }
        return st.anyReal to src
    }
}

data class FilterConfig(
    val enabled: Boolean = true,
    val whitelist: Set<String> = emptySet(),
    val bypassUntilMs: Long = 0L,
    val debug: Boolean = false,
    /**
     * 弹窗背景图分配表：key = "all"（全部设备）或设备 MAC 去分隔符大写（如 AABBCC112233），
     * value = 该图版本号（设置页每次更换/清除递增，hook 据此刷新缓存）。
     * 弹窗按设备 MAC 先查专属图，没有再用 "all"。
     */
    val bgMap: Map<String, Long> = emptyMap(),
    /** 每张背景图的播放/显示选项（模式/速度/区域），key 同 bgMap。 */
    val bgOpts: Map<String, BgOpt> = emptyMap(),
    /** 电量同步总开关（默认开）：捕获、断联保住三值、通知/融合中心补值都受它控制，关了全部停。 */
    val batterySync: Boolean = true,
    /** 最后捕获的三值电量：key = MAC 去分隔符大写，value = "左,右,盒"（每值 0-100）。
     *  通知栏卡片与融合中心缺位补值都读这份。 */
    val battery3: Map<String, String> = emptyMap(),
    /** 全断联（耳机全回仓关盖）后依旧显示断联时电量（默认开）：关了则全断联时恢复原样，
     *  缓存清除不再拦截、通知卡不保留、融合中心全断联不补。受 batterySync 前提控制。 */
    val batteryKeep: Boolean = true,
    /** 配置序号（设置页每次同步递增）：广播/am 两条通道到达顺序不定，
     *  目标进程凭它丢弃迟到的旧配置，防旧覆盖新。0 = 无序号（旧文件/缓存）。 */
    val seq: Long = 0L,
    /** 蓝牙进程权威连接态（v2.14）：key = MAC 去分隔符大写，
     *  value = "左,右,盒,时间戳ms"，槽值 -1 = 该部位断开/无效，
     *  0..100 = 真实值。设置/融合/耳机各进程只看自己数据会误判：
     *  右耳连着、左耳与盒断开时它们拿到全 -1，以为全断联，keep 关
     *  就不显示；蓝牙进程的卡帖三值才是权威，部分连接据此判定。 */
    val conn3: Map<String, String> = emptyMap(),
) {
    fun isBypassActive(nowMs: Long): Boolean = bypassUntilMs > nowMs

    /** 这台设备最后捕获的三值电量 "左,右,盒"；没捕获过返回 null。 */
    fun battery3For(mac: String?): String? = MacUtil.keyOf(mac)?.let { battery3[it] }

    /** 蓝牙进程权威连接态；没上报过返回 null。 */
    fun conn3For(mac: String?): ConnState? =
        MacUtil.keyOf(mac)?.let { conn3[it] }?.let { parseConnState(it) }

    /** 某张背景图的选项（没设过用默认：循环、原速、居中填满）。 */
    fun bgOptFor(key: String): BgOpt = bgOpts[key] ?: BgOpt.DEFAULT

    /** 候选 key 顺序：专属在前、"all" 兜底。专属图被删/拉不到时 hook 按序回退。 */
    fun bgKeysFor(mac: String?): List<String> = bgKeysFor(mac, emptyList())

    /**
     * 背景选图：单台优先、未命中才用全部设备（all）。
     * 弹窗 DEVICE 现在常是 BLE 广播地址，经典地址在地址表（allMacs）里，
     * 只认 mac 会让单台背景永远对不上（v2.23 修）：mac 与 extraMacs
     * 任一命中单台 key 即选单台。
     */
    fun bgKeysFor(mac: String?, extraMacs: List<String>): List<String> {
        val out = ArrayList<String>(2)
        val candidates = ArrayList<String>()
        MacUtil.keyOf(mac)?.let { candidates.add(it) }
        for (m in extraMacs) MacUtil.keyOf(m)?.let { if (it !in candidates) candidates.add(it) }
        for (k in candidates) if (bgMap.containsKey(k)) { out.add(k); break }
        if (out.isEmpty()) {
            // BLE 广播地址变体：首字节与经典地址差 0x40（如 A0:… ↔ E0:…，
            // v2.24 实锤第二次弹窗 DEVICE 变 E0、地址表没跟到窗口层，
            // 单台背景对不上）。候选逐个翻 0x40 再对单台 key。
            for (k in candidates) {
                val first = k.substring(0, 2).toIntOrNull(16) ?: continue
                val variant = "%02X".format(first xor 0x40) + k.substring(2)
                if (bgMap.containsKey(variant)) { out.add(variant); break }
            }
        }
        if (bgMap.containsKey(BG_ALL_KEY)) out.add(BG_ALL_KEY)
        return out
    }

    companion object {
        const val BG_ALL_KEY = "all"
        const val FONT_WHITE = 1
        const val FONT_BLACK = 2

        /** "all:3,AABBCC112233:5" <-> 分配表。 */
        fun parseBgMap(text: String?): Map<String, Long> {
            if (text.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, Long>()
            for (part in text.split(',', ';', ' ')) {
                val p = part.trim()
                if (p.isEmpty()) continue
                val i = p.lastIndexOf(':')
                if (i <= 0) continue
                val key = p.substring(0, i).trim().lowercase()
                    .takeIf { it == BG_ALL_KEY || it.matches(Regex("^[0-9a-f]{12}$")) } ?: continue
                val v = p.substring(i + 1).toLongOrNull() ?: continue
                if (v > 0) out[if (key == BG_ALL_KEY) key else key.uppercase()] = v
            }
            return out
        }

        fun renderBgMap(map: Map<String, Long>): String =
            map.entries.filter { it.value > 0 }
                .sortedBy { it.key }
                .joinToString(",") { "${it.key}:${it.value}" }

        /** 三值电量表文本形式：KEY12:左,右,盒;KEY12:左,右,盒（每值 0-100，非法条目丢弃）。 */
        fun parseBattery3Map(csv: String): Map<String, String> {
            if (csv.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (part in csv.split(';')) {
                val kv = part.split(':', limit = 2)
                if (kv.size != 2) continue
                val key = kv[0].trim().uppercase()
                // 按位解析不许 mapNotNull 丢坏 token：丢一位后面两位就错位接受。
                // 充电 bit（0x80）掩掉后接受，不整条丢弃。
                val raw = kv[1].split(',').map { it.trim().toIntOrNull() }
                if (key.length == 12 && key.all { it.isDigit() || it in 'A'..'F' } &&
                    raw.size == 3 && raw.all {
                        it != null && (it in 0..100 || it in 128..228)
                    }
                ) {
                    out[key] = raw.joinToString(",") { ((it ?: 0) and 0x7F).toString() }
                }
            }
            return out
        }

        fun renderBattery3Map(map: Map<String, String>): String =
            map.entries.sortedBy { it.key }.joinToString(";") { "${it.key}:${it.value}" }

        /** 权威连接态表文本形式：KEY12:左,右,盒,时间戳ms;...（槽 -1=断开）。 */
        fun parseConn3Map(csv: String): Map<String, String> {
            if (csv.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (part in csv.split(';')) {
                val kv = part.split(':', limit = 2)
                if (kv.size != 2) continue
                val key = kv[0].trim().uppercase()
                if (key.length != 12 || !key.all { it.isDigit() || it in 'A'..'F' }) continue
                val st = parseConnState(kv[1].trim()) ?: continue
                val old = out[key]?.let { parseConnState(it) }
                if (old == null || st.tsMs >= old.tsMs) out[key] = renderConnState(st)
            }
            return out
        }

        fun renderConn3Map(map: Map<String, String>): String =
            map.entries.sortedBy { it.key }.joinToString(";") { "${it.key}:${it.value}" }

        /** 同步去重签名用：剔除时间戳（v2.25）。conn3 每刷新一次时间戳
         *  就变，带时间戳进签名则去重永不命中、接收侧每条都全量同步。 */
        fun conn3Sig(map: Map<String, String>): String =
            map.entries.sortedBy { it.key }.joinToString(";") { (k, v) ->
                val st = parseConnState(v)
                if (st == null) "$k:$v" else "$k:${st.left},${st.right},${st.box},${st.seenMask and 0b111},${st.chargeMask and 0b111}"
            }

        fun parseConnState(text: String): ConnState? {
            val p = text.split(',').map { it.trim() }
            // 4 段旧格式（无 seenMask）、5 段（+seen）、6 段（+charge）都认；
            // 7 段以上取已知字段（未来加字段旧版不整条丢，v2.31）
            if (p.size < 4) return null
            val l = p[0].toIntOrNull() ?: return null
            val r = p[1].toIntOrNull() ?: return null
            val b = p[2].toIntOrNull() ?: return null
            val ts = p[3].toLongOrNull() ?: return null
            val seen = if (p.size >= 5) p[4].toIntOrNull() ?: return null else 0b111
            val charge = if (p.size >= 6) p[5].toIntOrNull() ?: return null else 0
            if (listOf(l, r, b).any { it !in -1..100 } || ts <= 0L) return null
            if (seen !in 0..0b111 || charge !in 0..0b111) return null
            val real = (if (b in 0..100) 1 else 0) or (if (l in 0..100) 2 else 0) or
                (if (r in 0..100) 4 else 0)
            return ConnState(l, r, b, ts, (seen or real) and 0b111, charge,
                chargeKnown = p.size >= 6)
        }

        fun renderConnState(st: ConnState): String =
            "${st.left},${st.right},${st.box},${st.tsMs},${st.seenMask and 0b111},${st.chargeMask and 0b111}"

        /** 两份连接态表按时间戳合并：同设备新者胜，防旧广播覆盖新状态。 */
        fun mergeConn3(
            local: Map<String, String>,
            incoming: Map<String, String>,
        ): Map<String, String> {
            if (local.isEmpty()) return incoming
            if (incoming.isEmpty()) return local
            val out = LinkedHashMap(incoming)
            val nowMs = System.currentTimeMillis()
            fun saneTs(v: String?): Long {
                val ts = v?.let { parseConnState(it)?.tsMs } ?: return -1L
                // 远期 ts（时钟跳变）不许压住正常新记录（v2.31）
                return if (ts - nowMs > 60_000L) -1L else ts
            }
            for ((k, v) in local) {
                val lt = saneTs(v)
                if (lt < 0L) continue
                if (lt > saneTs(out[k])) out[k] = v
            }
            return out
        }

        /** bypass_until 上限钳制：临时放行最长 5 分钟，配置文件写坏/被改成
         *  远期时间戳时不许变成永久放行（conf 文件权限 644，防误改防伪造）。 */
        fun clampBypass(untilMs: Long): Long {
            if (untilMs <= 0L) return 0L
            val cap = System.currentTimeMillis() + FilterCore.MAX_BYPASS_MINUTES * 60_000L
            return minOf(untilMs, cap)
        }

        fun parse(text: String): FilterConfig {
            var enabled = true
            var wl: Set<String> = emptySet()
            var bypass = 0L
            var debug = false
            var bgMap: Map<String, Long> = emptyMap()
            var bgOpts: Map<String, BgOpt> = emptyMap()
            var batterySync = true
            var batteryKeep = true
            var battery3: Map<String, String> = emptyMap()
            var conn3: Map<String, String> = emptyMap()
            var seq = 0L
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "enabled" -> enabled = (value == "1" || value.equals("true", true))
                    "whitelist" -> wl = value.split(',', ';', ' ')
                        .mapNotNull { MacUtil.normalize(it) }.toSet()
                    "bypass_until" -> bypass = value.toLongOrNull() ?: 0L
                    "debug" -> debug = (value == "1" || value.equals("true", true))
                    "bg_map" -> bgMap = parseBgMap(value)
                    "bg_opts" -> bgOpts = BgOpt.parseMap(value)
                    "battery_sync" -> batterySync = (value == "1" || value.equals("true", true))
                    "battery_keep" -> batteryKeep = (value == "1" || value.equals("true", true))
                    "battery3" -> battery3 = parseBattery3Map(value)
                    "conn3" -> conn3 = parseConn3Map(value)
                    "seq" -> seq = (value.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    // v1.21 的单图写法，读到就当「全部设备」
                    "bg_version" -> {
                        val v = value.toLongOrNull() ?: 0L
                        if (v > 0 && bgMap.isEmpty()) bgMap = mapOf(BG_ALL_KEY to v)
                    }
                }
            }
            return FilterConfig(enabled, wl, clampBypass(bypass), debug, bgMap, bgOpts, batterySync, battery3, batteryKeep, seq, conn3)
        }

        /** 广播通道用的构造：入参来自 Intent extras，已在 UI 侧算好。 */
        fun of(enabled: Boolean, whitelistCsv: String, bypassUntilMs: Long, debug: Boolean, bgMapCsv: String = "", bgOptsCsv: String = "", batterySync: Boolean = true, battery3Csv: String = "", batteryKeep: Boolean = true, seq: Long = 0L, conn3Csv: String = ""): FilterConfig =
            FilterConfig(
                enabled = enabled,
                whitelist = whitelistCsv.split(',', ';', ' ')
                    .mapNotNull { MacUtil.normalize(it) }.toSet(),
                bypassUntilMs = clampBypass(bypassUntilMs),
                debug = debug,
                bgMap = parseBgMap(bgMapCsv),
                bgOpts = BgOpt.parseMap(bgOptsCsv),
                batterySync = batterySync,
                battery3 = parseBattery3Map(battery3Csv),
                batteryKeep = batteryKeep,
                seq = seq.coerceAtLeast(0L),
                conn3 = parseConn3Map(conn3Csv),
            )

        fun load(file: File): FilterConfig = try {
            if (file.exists()) parse(file.readText()) else FilterConfig()
        } catch (_: Throwable) {
            FilterConfig()
        }

        fun render(enabled: Boolean, whitelist: Set<String>, bypassUntilMs: Long, debug: Boolean, bgMap: Map<String, Long> = emptyMap(), bgOpts: Map<String, BgOpt> = emptyMap(), batterySync: Boolean = true, battery3: Map<String, String> = emptyMap(), batteryKeep: Boolean = true, seq: Long = 0L, conn3: Map<String, String> = emptyMap()): String {
            val sb = StringBuilder()
            sb.append("# miconnectfilter conf v1\n")
            sb.append("enabled=").append(if (enabled) "1" else "0").append('\n')
            sb.append("whitelist=").append(
                whitelist.mapNotNull { MacUtil.normalize(it) }.sorted().joinToString(",")
            ).append('\n')
            sb.append("bypass_until=").append(clampBypass(bypassUntilMs)).append('\n')
            sb.append("debug=").append(if (debug) "1" else "0").append('\n')
            sb.append("bg_map=").append(renderBgMap(bgMap)).append('\n')
            sb.append("bg_opts=").append(BgOpt.renderMap(bgOpts)).append('\n')
            sb.append("battery_sync=").append(if (batterySync) "1" else "0").append('\n')
            sb.append("battery3=").append(renderBattery3Map(battery3)).append('\n')
            sb.append("battery_keep=").append(if (batteryKeep) "1" else "0").append('\n')
            sb.append("seq=").append(seq.coerceAtLeast(0L)).append('\n')
            sb.append("conn3=").append(renderConn3Map(conn3)).append('\n')
            return sb.toString()
        }
    }
}

/**
 * 配置广播通道：系统进程（蓝牙域）被 SELinux 挡住读 /data/local/tmp 的配置文件时，
 * hook 改走进程内广播接收配置——设置页每次同步都把当前配置广播给全部目标包，
 * hook 收到即更新内存配置，优先级高于文件。开机由 BootResyncReceiver 再发一次。
 */
object ConfigBus {
    const val ACTION = "io.github.wang2035.miconnectfilter.action.CONFIG_SYNC"
    const val REQUEST_ACTION = "io.github.wang2035.miconnectfilter.action.CONFIG_REQUEST"
    const val BATTERY_ACTION = "io.github.wang2035.miconnectfilter.action.BATTERY_SYNC"
    const val TOKEN = "mcf-cfg-v1"
    const val MODULE_PACKAGE = "io.github.wang2035.miconnectfilter"

    /** 弹窗背景图 Provider：hook 进程经 content:// 拉取设置页选好的图片字节（按 key 取图）。 */
    const val BG_AUTHORITY = "io.github.wang2035.miconnectfilter.bg"
    fun bgUri(key: String): String = "content://$BG_AUTHORITY/bg/$key"
}

object MacUtil {
    private val HEX12 = Regex("^[0-9A-F]{12}$")
    // 前后不许紧挨十六进制字符或分隔符：长串时间戳/ID 里截出假 MAC 的路堵死
    private val MAC_IN_TEXT = Regex("(?i)(?<![0-9A-F:-])([0-9A-F]{2}[:-]){5}[0-9A-F]{2}(?![0-9A-F:-])")

    /** 背景图分配表的 key：MAC 去分隔符大写（AABBCC112233）；非法返回 null。 */
    fun keyOf(raw: String?): String? = normalize(raw)?.replace(":", "")

    /** 分配表 key 还原成标准 MAC（"all" 返回 null）。 */
    fun macOfKey(key: String?): String? {
        if (key == null || key.length != 12) return null
        if (!key.all { it.isDigit() || it in 'A'..'F' || it in 'a'..'f' }) return null
        val u = key.uppercase()
        return (0 until 6).joinToString(":") { u.substring(it * 2, it * 2 + 2) }
    }

    /** 任意写法的 MAC -> 标准 AA:BB:CC:DD:EE:FF；非法返回 null。 */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        val cleaned = raw.trim().uppercase().replace(":", "").replace("-", "")
            .replace(".", "").replace(" ", "")
        if (!HEX12.matches(cleaned)) return null
        return cleaned.chunked(2).joinToString(":")
    }


    /** 从任意文本里提取全部 MAC（冒号/横线分隔写法）。 */
    fun extractMacs(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (m in MAC_IN_TEXT.findAll(text)) normalize(m.value)?.let { out.add(it) }
        return out.toList()
    }

    // 粘连写法候选：MAC 前后紧挨十六进制字符时严格正则提不到（如
    // "dev00:BB:43:1C:F9:ECFF"）。候选本身不可信（长 ID/时间戳也能截出），
    // 只有与白名单/配对表对上才采信，见 Probe.macCandidates 的使用处。
    private val MAC_CANDIDATE = Regex("(?i)([0-9A-F]{2}[:-]){5}[0-9A-F]{2}")

    /** 文本里全部 MAC 形候选（含粘连写法，未校验真伪）。 */
    fun extractMacCandidates(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for (m in MAC_CANDIDATE.findAll(text)) normalize(m.value)?.let { out.add(it) }
        return out.toList()
    }
}

/** 已配对列表的一条记录（显示名 + 已归一化 MAC）。 */
data class PairedEntry(val name: String?, val mac: String)

/**
 * 与系统蓝牙设置页对齐的合并：同一台物理设备可能有两条配对记录
 * （经典蓝牙与 BLE 各配一次，地址不同），设置页按设备只显示一行，
 * 这里按显示名合并成一组；点一次把组内全部 MAC 加进白名单，
 * 弹窗事件报哪个地址都能命中。名字为空的记录无法判断同机，不合并。
 */
object PairedGrouping {
    fun group(entries: List<PairedEntry>): List<List<PairedEntry>> {
        val map = LinkedHashMap<String, MutableList<PairedEntry>>()
        for (e in entries) {
            val key = e.name?.trim()?.takeIf { it.isNotEmpty() } ?: e.mac
            map.getOrPut(key) { mutableListOf() }.add(e)
        }
        return map.values.map { it.toList() }
    }

    enum class WlStatus { ALL, PARTIAL, NONE }

    /** 一组地址相对白名单的加入状态，供列表把「已加入/未加入」一眼区分。 */
    fun status(macs: List<String>, whitelist: Set<String>): WlStatus {
        if (macs.isEmpty()) return WlStatus.NONE
        val hit = macs.count { it in whitelist }
        return when {
            hit == 0 -> WlStatus.NONE
            hit == macs.size -> WlStatus.ALL
            else -> WlStatus.PARTIAL
        }
    }
}

/** hook 层从 Intent / Notification / 方法参数里提取出的设备画像。 */
data class Probe(
    val mac: String? = null,
    /** true=已确认在配对表；false=已确认未配对；null=没查到（调用方查询失败等） */
    val bonded: Boolean? = null,
    val deviceName: String? = null,
    /** 能识别为小米系耳机（品牌名/型号名/厂商数据 0x038F 等） */
    val xiaomiEarbud: Boolean = false,
    /** 当前入口是发现/快连弹窗类入口（弹窗 Activity、快连通知、发现回调等） */
    val popupContext: Boolean = false,
    /** 强发现信号：扫描/发现路径且设备明确未配对（BOND_NONE） */
    val strongDiscovery: Boolean = false,
    /** 粘连写法提取的 MAC 候选（未校验）：只在与白名单/配对表对上时采信。 */
    val macCandidates: List<String> = emptyList(),
    /**
     * 同一事件里提取到的全部地址（headset_addresses 数组、厂商数据里嵌的
     * 经典地址等）。弹窗 DEVICE 可能是 BLE 广播地址（未配对、不在白名单），
     * 但同 Intent 的地址表里带着经典地址——任一地址在白名单即自家耳机。
     */
    val allMacs: List<String> = emptyList(),
)

object FilterCore {
    const val MAX_BYPASS_MINUTES = 5

    private val BRAND_WORDS = listOf(
        "xiaomi", "redmi", "poco", "小米", "红米", "flipbuds", "airdots",
        "mi true wireless", "mi earbuds", "mi buds",
    )
    private val EARBUD_WORDS = listOf(
        "buds", "airdots", "flipbuds", "earbuds", "earphone", "headset",
        "耳机", "air 3", "air 4", "air 5", "air 6",
    )

    fun isXiaomiEarbudName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val n = name.lowercase()
        val brand = BRAND_WORDS.any { n.contains(it) } ||
            n.startsWith("mi ") || n == "mi" || n.contains("小米")
        if (!brand) return false
        // 品牌命中且带耳机类词，或品牌本身就是耳机产品线词（flipbuds/airdots）
        return EARBUD_WORDS.any { n.contains(it) } ||
            n.contains("flipbuds") || n.contains("airdots")
    }

    fun clampBypassMinutes(m: Int): Int = m.coerceIn(1, MAX_BYPASS_MINUTES)

    fun decide(cfg: FilterConfig, probe: Probe, nowMs: Long): Decision =
        decideWithReason(cfg, probe, nowMs).first

    /** 带原因的判定，原因字符串直接进排查日志（如 unbonded-xiaomi-popup）。 */
    fun decideWithReason(cfg: FilterConfig, probe: Probe, nowMs: Long): Pair<Decision, String> {
        if (!cfg.enabled) return Decision.PASS to "disabled"
        if (cfg.isBypassActive(nowMs)) return Decision.ALLOW to "bypass-active"
        val mac = MacUtil.normalize(probe.mac)
        // 地址表任一命中白名单即放行：弹窗报 BLE 广播地址时经典地址在
        // headset_addresses 里，只认 DEVICE 地址会把自家耳机当陌生耳机拦
        if (probe.allMacs.any { MacUtil.normalize(it)?.let { a -> cfg.whitelist.contains(a) } == true }) {
            return Decision.ALLOW to "whitelisted-address-list"
        }
        if (probe.bonded == true) {
            val xiaomiish = probe.xiaomiEarbud || isXiaomiEarbudName(probe.deviceName)
            // 严格执行写死（用户 11:46 拍板，无开关）：弹窗场景 + 已配对 + 不在白名单 → 拦
            if (probe.popupContext && xiaomiish && mac != null &&
                !cfg.whitelist.contains(mac)
            ) {
                return Decision.BLOCK to "strict-bonded-not-whitelisted"
            }
            return Decision.ALLOW to "bonded"
        }
        if (mac != null && cfg.whitelist.contains(mac)) return Decision.ALLOW to "whitelisted"
        // MAC 只以粘连写法出现、严格提取不到时，候选与白名单对上即放行：
        // 自家耳机绝不能因为文本粘连被当成无 MAC 强信号拦掉
        if (mac == null && probe.macCandidates.any {
                MacUtil.normalize(it)?.let { c -> cfg.whitelist.contains(c) } == true
            }
        ) {
            return Decision.ALLOW to "whitelisted-candidate"
        }
        if (!probe.popupContext) return Decision.PASS to "not-popup"
        if (!probe.xiaomiEarbud && !isXiaomiEarbudName(probe.deviceName)) {
            return Decision.PASS to "not-xiaomi-earbud"
        }
        // 到这里：弹窗场景 + 小米系耳机 + 未确认配对 + 不在白名单
        if (mac != null) {
            // MAC 明确：调用方已先查过配对表（bonded==true 在上面已放行），
            // 这里 bonded 为 false/null 都按未配对处理——配对表查询在系统进程内是可靠的。
            return Decision.BLOCK to "unbonded-xiaomi-popup"
        }
        // MAC 不明确：只有强发现信号才拦，拿不准放行，保已配对流程。
        return if (probe.strongDiscovery) Decision.BLOCK to "strong-discovery-no-mac"
        else Decision.PASS to "unknown-pass"
    }

    /**
     * 源头层判定（广播分发 / 扫描回调 / fastconnect 触发方法）。
     *
     * 源头拦错的代价是自家耳机弹窗永不触发（且没有 startActivity 记录可查），
     * 所以这里只拦「能确认」的陌生小米耳机：MAC 已知、不在白名单、明确未配对。
     * 无 MAC、配对状态不明、已配对（哪怕不在白名单）一律放行——已配对非白名单
     * 的严格拦截交给 startActivity/窗口等弹窗层，那里拦的是弹窗本身、不伤连接流程；
     * 陌生耳机也还有 startActivity 层兜底。
     */
    fun decideSourceWithReason(cfg: FilterConfig, probe: Probe, nowMs: Long): Pair<Decision, String> {
        if (!cfg.enabled) return Decision.PASS to "disabled"
        if (cfg.isBypassActive(nowMs)) return Decision.ALLOW to "bypass-active"
        val mac = MacUtil.normalize(probe.mac)
        if (probe.allMacs.any { MacUtil.normalize(it)?.let { a -> cfg.whitelist.contains(a) } == true }) {
            return Decision.ALLOW to "whitelisted-address-list"
        }
        if (mac != null && cfg.whitelist.contains(mac)) return Decision.ALLOW to "whitelisted"
        if (mac == null && probe.macCandidates.any {
                MacUtil.normalize(it)?.let { c -> cfg.whitelist.contains(c) } == true
            }
        ) {
            return Decision.ALLOW to "whitelisted-candidate"
        }
        if (probe.bonded == true) return Decision.ALLOW to "bonded-source"
        if (!probe.popupContext) return Decision.PASS to "not-popup"
        if (!probe.xiaomiEarbud && !isXiaomiEarbudName(probe.deviceName)) {
            return Decision.PASS to "not-xiaomi-earbud"
        }
        if (mac == null) return Decision.PASS to "source-no-mac"
        if (probe.bonded != false) return Decision.PASS to "source-bonded-unknown"
        return Decision.BLOCK to "unbonded-xiaomi-popup"
    }
}

/**
 * 目标包（LSPosed 推荐作用域与 hook 生效范围一致，共 4 个）：
 *  - com.xiaomi.bluetooth：实证弹窗宿主 + 电量捕获/通知卡补值，六层过滤全留；
 *  - com.milink.service：设备互联，融合中心电量显示侧 + 便宜兜底过滤层；
 *  - com.xiaomi.mi_connect_service：便宜兜底过滤层；
 *  - com.android.bluetooth：蓝牙栈，只留 startActivity 兜底。
 * 判定只按耳机设备信息逐条走，不禁用 MiLink、不碰互传等流程。
 */
object Targets {
    val PACKAGES: Set<String> = setOf(
        // OS3 设备互联主体
        "com.milink.service",
        // 备选（v1.2 追加）：实测弹窗不在上面两个进程里时，最可能的宿主——
        // 蓝牙扩展与蓝牙栈才是耳机发现广播/快连弹窗的实际处理方
        // （同类模块 HyperEars 的必选作用域就是 com.android.bluetooth + com.milink.service，
        //   连接弹窗还需 com.xiaomi.bluetooth；MiuiBluetooth 的弹窗决策也在该包内）
        "com.xiaomi.bluetooth",
        "com.android.bluetooth",
        "com.xiaomi.mi_connect_service",
    )

    /** 推荐作用域 = 全部支持包。v1.7 曾精简为 4 个，结果把真实弹窗宿主
     * （通信共享）挤出了推荐，用户重勾后模块根本没注入，日志全空、拦截失效；
     * v1.11 起恢复全量推荐，不再精简。2026-11-22 按用户要求删掉 OS4 上
     * 不存在的两个包（通信共享、MIUI 蓝牙扩展 com.miui.bluetoothext）。 */
    val RECOMMENDED: Set<String> = PACKAGES

    /** 友好名，供设置页状态汇总。 */
    val LABELS: Map<String, String> = mapOf(
        "com.milink.service" to "设备互联 MiLink",
        "com.xiaomi.bluetooth" to "MIUI 蓝牙扩展",
        "com.android.bluetooth" to "蓝牙栈",
        "com.xiaomi.mi_connect_service" to "小米互联服务",
    )

    /** 小米耳机 app（v2.8）：只做断联电量显示，过滤层绝不进这个进程。
     *  用户在 LSPosed 取消勾选时模块代码根本不注入，模块侧也不主动
     *  对它发广播/重启（靠心跳新鲜度判定，见 ConfSync.earphoneEnabled）。 */
    const val EARPHONE = "com.mi.earphone"

    /** 设置（v2.9）：只做蓝牙设备详情页断联电量，过滤层绝不进这个进程，
     *  也不写蓝牙框架（用户明确否决）。取消勾选时完全不启用、不留残留，
     *  与耳机 app 同标准（判定见 ConfSync.optionalEnabled）。 */
    const val SETTINGS = "com.android.settings"
}

/** 需要 hook 的应用全集（过滤目标 4 个 + 小米耳机 + 设置）：重启作用域、
 *  已装统计、LSPosed 推荐作用域都按这份名单。过滤判定/过滤层仍只认
 *  Targets 四个；耳机/设置是可选作用域，未勾选时不广播、不重启。 */
object HookApps {
    val PACKAGES: Set<String> = Targets.PACKAGES + Targets.EARPHONE + Targets.SETTINGS
    val LABELS: Map<String, String> = Targets.LABELS +
        (Targets.EARPHONE to "小米耳机") + (Targets.SETTINGS to "设置")
}

/**
 * 可选作用域状态分类（纯逻辑，可 JVM 测）：勾选判定优先读 LSPosed
 * modules_config.db 的 scope 表（root 直读，见 ConfSync.refreshScopeFromDb），
 * 读不到时回退心跳新鲜度。checked=null 表示两条路都拿不到结论。
 */
object ScopeClassify {
    /** 界面/诊断用状态文案：区分未勾选/已勾选未运行/运行中未注入/已注入。 */
    fun label(checked: Boolean?, running: Boolean, heartbeatFresh: Boolean): String = when {
        checked == false -> "未勾选"
        heartbeatFresh -> "已注入"
        checked == true && running -> "运行中未注入"
        checked == true -> "已勾选未运行"
        running -> "运行中（勾选未知）"
        else -> "未运行（勾选未知）"
    }

    /** 是否启用：db 说勾选了就算启用（心跳迟到不误判未启用，v2.8 教训）；
     *  db 说没勾选就不启用；db 读不到回退心跳。 */
    fun enabled(checked: Boolean?, heartbeatFresh: Boolean): Boolean =
        checked ?: heartbeatFresh

    /** 重启名单：按 LSPosed 实际勾选（checked=作用域库已勾选包集合），
     *  只重启勾了的作用域应用；checked=null 表示库读不到，回退全部重启。 */
    fun restartList(checked: Set<String>?, all: Set<String>): List<String> =
        // 库读不到回退只重启必选 4 包（v2.31）：可选作用域未勾选时
        // 误杀耳机/设置违反「取消勾选不启用不残留」
        checked?.let { all.intersect(it).sorted() }
            ?: all.filter { it != Targets.EARPHONE && it != Targets.SETTINGS }.sorted()
}

/**
 * root 侧读 LSPosed 作用域库的输出解析（纯逻辑，可 JVM 测）。
 * v2.9/v2.10 旧法是 root cp db 到应用 cache 再只读打开，真机读不到
 * （诊断 source=heartbeat）：root 建的文件 SELinux 标签不是 app_data_file，
 * 应用进程读不了；且 WAL 模式库只读打开需要写 -shm，同样会失败。
 * v2.11 改 root 侧直接查：有 sqlite3 就 root 查询回包名行，没有就
 * base64 回传 db(+wal) 由应用自己落盘（标签正确）后读写打开查询。
 * 脚本输出带 MCF_ 前缀标记行，这里解析成结论或待解码数据，并给出
 * 可进诊断的失败原因（库不存在/查询失败/无标记），不再只有一个 null。
 */
object ScopeDbParse {
    data class Result(
        val checked: Set<String>?,
        val db64: String?,
        val wal64: String?,
        val reason: String,
        val path: String? = null,
    )

    fun parse(out: String): Result {
        var mode: String? = null
        var path: String? = null
        var db64: String? = null
        var wal64: String? = null
        val pkgs = LinkedHashSet<String>()
        val errs = mutableListOf<String>()
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("MCF_MODE=") -> mode = line.removePrefix("MCF_MODE=")
                line.startsWith("MCF_PATH=") -> path = line.removePrefix("MCF_PATH=")
                line.startsWith("MCF_PKG=") ->
                    line.removePrefix("MCF_PKG=").takeIf { it.isNotBlank() }?.let { pkgs.add(it) }
                line.startsWith("MCF_DB64=") -> db64 = line.removePrefix("MCF_DB64=")
                line.startsWith("MCF_WAL64=") -> wal64 = line.removePrefix("MCF_WAL64=")
                line.startsWith("MCF_ERR=") -> errs.add(line.removePrefix("MCF_ERR="))
            }
        }
        val errText = errs.joinToString(" | ").take(200)
        return when (mode) {
            "sqlite" -> Result(pkgs, null, null, "ok-sqlite path=$path checked=${pkgs.size}", path)
            "base64" -> if (!db64.isNullOrBlank()) {
                Result(null, db64, wal64, "ok-base64 path=$path" +
                    if (errText.isEmpty()) "" else " sqlite-err=$errText", path)
            } else {
                Result(null, null, null, "base64-empty path=$path err=$errText")
            }
            "nopath" -> Result(null, null, null, "db-not-found err=$errText")
            else -> Result(null, null, null,
                "no-marker out=${out.replace('\n', ' ').take(160)}")
        }
    }
}

/**
 * 作用域库查询自适应 schema（v2.14，纯逻辑可 JVM 测）。真机实锤：
 * 用户 LSPosed 2.x 的 modules 表没有 enabled 列，写死
 * `AND modules.enabled = 1` 的查询直接 SQLiteException，勾选永远读不到。
 * 先 PRAGMA table_info 探列再拼查询：有 enabled 列才加条件，没有就只按
 * module_pkg_name 查；包名列/连接键列名差异同样探查后拼，探不到返回
 * null 走回退，dbReason 带实际表结构。sqlite3 直查与 base64 落盘两条路
 * 共用同一查询构造（包名内嵌转义，两路同一条 SQL）。
 */
object ScopeDbQuery {
    data class Built(val sql: String, val enabledCol: String?)

    data class Probe(
        val path: String?,
        val hasSqlite: Boolean,
        val modulesCols: List<String>,
        val scopeCols: List<String>,
        val err: String,
        val noPath: Boolean,
    )

    private fun pick(cols: List<String>, candidates: List<String>): String? {
        val byLower = cols.associateBy { it.lowercase() }
        return candidates.firstNotNullOfOrNull { byLower[it] }
    }

    fun build(modulePkg: String, modulesCols: List<String>, scopeCols: List<String>): Built? {
        val pkgCandidates = listOf(
            "module_pkg_name", "module_package_name", "module_package",
            "package_name", "pkg_name",
        )
        val appPkgCol = pick(scopeCols, listOf(
            "app_pkg_name", "app_package_name", "app_package",
            "package_name", "pkg_name",
        )) ?: return null
        val enabledCol = pick(modulesCols, listOf("enabled", "enable", "is_enabled"))
        val pkgLit = modulePkg.replace("'", "''")
        // v2.16 真机实锤 schema：modules=[module_pkg_name,apk_path]
        // scope=[module_pkg_name,app_pkg_name,user_id]，scope 自带模块包名、
        // 无 mid 连接键，不 JOIN 直接查；modules 有 enabled 列时按包名
        // JOIN 过滤启用状态。
        val scopeModulePkgCol = pick(scopeCols, pkgCandidates)
            ?.takeIf { it != appPkgCol }
        if (scopeModulePkgCol != null) {
            val modulesPkgCol = pick(modulesCols, pkgCandidates)
            val sql = if (enabledCol != null && modulesPkgCol != null) {
                "SELECT scope.\"$appPkgCol\" FROM scope INNER JOIN modules " +
                    "ON scope.\"$scopeModulePkgCol\" = modules.\"$modulesPkgCol\" " +
                    "WHERE scope.\"$scopeModulePkgCol\" = '$pkgLit' " +
                    "AND modules.\"$enabledCol\" = 1"
            } else {
                "SELECT \"$appPkgCol\" FROM scope " +
                    "WHERE \"$scopeModulePkgCol\" = '$pkgLit'"
            }
            return Built(sql, if (enabledCol != null && modulesPkgCol != null) enabledCol else null)
        }
        val modulePkgCol = pick(modulesCols, pkgCandidates) ?: return null
        val modulesKey = pick(modulesCols, listOf("mid", "id", "_id")) ?: return null
        val scopeKey = pick(scopeCols, listOf("mid", "module_id", "module_mid")) ?: return null
        val sql = "SELECT scope.\"$appPkgCol\" FROM scope INNER JOIN modules " +
            "ON scope.\"$scopeKey\" = modules.\"$modulesKey\" " +
            "WHERE modules.\"$modulePkgCol\" = '$pkgLit'" +
            if (enabledCol != null) " AND modules.\"$enabledCol\" = 1" else ""
        return Built(sql, enabledCol)
    }

    /** 实际表结构摘要，进 dbReason 方便真机对照。 */
    fun describe(modulesCols: List<String>, scopeCols: List<String>): String =
        "modules=[${modulesCols.joinToString(",")}] scope=[${scopeCols.joinToString(",")}]"

    /** 解析探查脚本输出：MCF_PATH/MCF_HAS_SQLITE/MCF_MCOL/MCF_SCOL/MCF_ERR。 */
    fun parseProbe(out: String): Probe {
        var path: String? = null
        var hasSqlite = false
        var noPath = false
        val mcols = mutableListOf<String>()
        val scols = mutableListOf<String>()
        val errs = mutableListOf<String>()
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("MCF_PATH=") -> path = line.removePrefix("MCF_PATH=")
                line == "MCF_HAS_SQLITE=1" -> hasSqlite = true
                line == "MCF_MODE=nopath" -> noPath = true
                line.startsWith("MCF_MCOL=") ->
                    line.removePrefix("MCF_MCOL=").takeIf { it.isNotBlank() }?.let { mcols.add(it) }
                line.startsWith("MCF_SCOL=") ->
                    line.removePrefix("MCF_SCOL=").takeIf { it.isNotBlank() }?.let { scols.add(it) }
                line.startsWith("MCF_ERR=") -> errs.add(line.removePrefix("MCF_ERR="))
            }
        }
        return Probe(path, hasSqlite, mcols, scols, errs.joinToString(" | ").take(200), noPath)
    }
}

/**
 * 「全断联时保留电量」开关门控（纯逻辑，可 JVM 测）。四处显示共用同一
 * 语义：keep 关=全断联各处恢复原样、部分连接缺位照补；keep 开=全断联
 * 各处保留。融合/耳机/设置走 FusionBatteryFill（三槽全无效才看 keep），
 * 通知卡走这里：缓存清除拦截与通知取消拦截都必须 sync&&keep 才否决，
 * 缺位补值只看 sync。v2.11 审计四处一致，抽纯函数钉死防再漂移。
 */
object BatteryKeepGate {
    fun vetoCacheClear(batterySync: Boolean, batteryKeep: Boolean): Boolean =
        batterySync && batteryKeep

    fun vetoNotifyCancel(batterySync: Boolean, batteryKeep: Boolean): Boolean =
        batterySync && batteryKeep

    fun fillPartialCard(batterySync: Boolean): Boolean = batterySync
}

/**
 * 设置蓝牙设备详情页断联电量（v2.15，纯逻辑可 JVM 测）。
 * 反编译 com.android.settings v17 定案：详情页电量区由
 * bluetooth.tws.MiuiHeadsetBattery 渲染，字段 mLeftBattery/
 * mRightBattery/mBoxBattery（255=无效，bit7=充电，低 7 位百分比），
 * updateUi() post 10ms 后把无效槽 TextView（leftBattery/rightBattery/
 * boxBattery）写「-」、真实槽写「N%」；initBatteryDefault 与
 * onDeviceDisconnectted 直接全写「-」。列表摘要不显示断联电量
 * （v2.15 用户纠正，只显示在详情页）。
 * 这里只算三槽要补的文本：判定与融合中心一致（FusionBatteryFill
 * 逐槽补、权威连接态 conn3、部分连接缺位照补、全断联 keep 门控），
 * 补的槽文本「N%断」，真实槽返回 null 不碰。
 * six 为 [盒,左,右,盒充,左充,右充]。
 */
/**
 * 视图树先序遍历（v2.21，纯逻辑可 JVM 测）。
 * v2.20 真机实锤：普查只数了 3 个窗口根、候选清单异常
 * ——遍历在根节点就抛异常中断。真凶是文本控件方法缓存用了
 * ConcurrentHashMap.getOrPut 存 null（ConcurrentHashMap 不许 null
 * 值，put 抛 NPE），collectTextRefs/census 共用 textRefOf，
 * 第一个非 TextView 根节点就炸，整棵树没下到内容层。
 * 这里抽通用遍历：迭代栈逐层下钻、children 抛异常只跳过该
 * 节点子树、节点数上限防环，census 与补值扫描共用同一实现。
 */
object ViewTreeWalk {
    /** 返回先序 (节点, 父节点) 列表，根的父为 null。 */
    fun <T> preorder(
        root: T,
        maxNodes: Int = 5000,
        children: (T) -> List<T>,
    ): List<Pair<T, T?>> {
        val out = ArrayList<Pair<T, T?>>()
        val stack = ArrayDeque<Pair<T, T?>>()
        stack.addLast(root to null)
        while (stack.isNotEmpty() && out.size < maxNodes) {
            val (node, parent) = stack.removeLast()
            out.add(node to parent)
            val kids = try { children(node) } catch (_: Throwable) { emptyList() }
            for (i in kids.indices.reversed()) {
                stack.addLast(kids[i] to node)
            }
        }
        return out
    }
}

object SettingsBattery {
    /**
     * 连接态裁决（v2.11 真机纠正）：CachedBluetoothDevice.isConnected()
     * 不可信——耳机全断联时它仍报 true。以框架判定为准；框架拿不到时
     * Cached 的 false 可采信，Cached 的 true 不采信、按未知处理。
     */
    fun resolveConnected(framework: Boolean?, cached: Boolean?): Boolean? =
        framework ?: if (cached == false) false else null

    /**
     * 详情页原始字段 + 当前渲染文本 → 六元表。文本是渲染事实：
     * 「-」/空/已补的「N%断」一律无效槽（initBatteryDefault 时字段
     * 还是初始 0、onDeviceDisconnectted 时字段可能是旧真实值，
     * 只看字段会误判真实）；文本「N%」才认字段值（255 仍无效）。
     */
    /** 详情页文本「N%」→ 原始读数（视图树扫描路径无字段时用）；
     *  「-」/「N%断」/其他一律 null（无效槽）。 */
    fun rawFromText(text: String?): Int? {
        val m = Regex("^(\\d+)%$").matchEntire(text?.trim().orEmpty()) ?: return null
        val v = m.groupValues[1].toIntOrNull() ?: return null
        return if (v in 0..100) v else null
    }

    /**
     * 详情页电量控件文本定位（v2.19，真机 no-views 后改实证定位）：
     * 布局 headsetlayout.xml 实证每列同父容器内有数值 TextView
     * （「-」/「N%」）与标签 TextView（左/右/充电盒）；真机按
     * leftBattery 等 id 找不到控件（运行时资源 id 与离机包对不上），
     * 改按标签文本+同父数值控件配对。texts 为视图树先序全部
     * TextView 文本，parents 为各自父容器标识（-1 无父）。
     * 返回 [左,右,盒] 数值控件下标，找不到为 null。
     */
    fun locateByLabels(texts: List<String>, parents: List<Int>): List<Int?> {
        val labelSets = listOf(setOf("左", "左耳"), setOf("右", "右耳"), setOf("充电盒"))
        fun valueLike(t: String): Boolean {
            val x = t.trim()
            if (x == "-") return true
            val m = Regex("^(\\d{1,3})%断?$").matchEntire(x) ?: return false
            return (m.groupValues[1].toIntOrNull() ?: -1) in 0..100
        }
        fun parentOf(i: Int): Int = parents.getOrElse(i) { -1 }
        val used = HashSet<Int>()
        return labelSets.map { labels ->
            var found: Int? = null
            for (li in texts.indices) {
                if (texts[li].trim() !in labels) continue
                // 同父容器内的数值控件优先（布局实证结构）
                val sibling = texts.indices
                    .filter { it != li && it !in used && parentOf(it) >= 0 &&
                        parentOf(it) == parentOf(li) && valueLike(texts[it]) }
                    .minByOrNull { kotlin.math.abs(it - li) }
                // 兜底：树序相邻 3 个以内的数值控件
                val near = if (sibling == null) texts.indices
                    .filter { it != li && it !in used && valueLike(texts[it]) &&
                        kotlin.math.abs(it - li) <= 3 }
                    .minByOrNull { kotlin.math.abs(it - li) } else null
                found = sibling ?: near
                if (found != null) break
            }
            found?.also { used.add(it) }
        }
    }

    fun sixFromDetail(
        leftRaw: Int?, rightRaw: Int?, boxRaw: Int?,
        leftText: String?, rightText: String?, boxText: String?,
    ): List<Int> {
        fun slot(raw: Int?, text: String?): Pair<Int, Int> {
            val t = text?.trim().orEmpty()
            if (!t.matches(Regex("\\d+%"))) return -1 to 0
            if (raw == null || raw == 255 || raw !in 0..255) return -1 to 0
            val v = raw and 0x7F
            if (v !in 0..100) return -1 to 0
            return v to if (raw and 0x80 != 0) 1 else 0
        }
        val l = slot(leftRaw, leftText)
        val r = slot(rightRaw, rightText)
        val b = slot(boxRaw, boxText)
        return listOf(b.first, l.first, r.first, b.second, l.second, r.second)
    }

    /**
     * 返回 ([左,右,盒] 补值文本，真实槽为 null；无补值时整体 null, 原因码)。
     */
    fun detailTexts(
        six: List<Int>,
        keptLrb: Triple<Int, Int, Int>?,
        whitelisted: Boolean,
        batterySync: Boolean,
        connected: Boolean?,
        batteryKeep: Boolean,
        seenMask: Int = 0b111,
        localSix: List<Int> = six,
        authRealMask: Int = 0b111,
    ): Pair<List<String?>?, String> {
        if (!batterySync) return null to "sync-off"
        if (!whitelisted) return null to "not-whitelisted"
        // kept 为空不直接撒手（v2.31）：conn3 有、battery3 无时开盖
        // 真实值刷新仍要做，补值部分自然无值可补
        val kept = keptLrb ?: Triple(-1, -1, -1)
        // 开关语义（v2.12 用户最终拍板）：battery_sync 是总开关；
        // 全断联时 keep 开→四处都显示保住电量，keep 关→四处都不显示；
        // 部分连接缺位补值只看 sync。
        val filled = FusionBatteryFill.fill(
            six, kept, whitelisted = true, batterySync = true,
            connected = connected, batteryKeep = batteryKeep,
            seenMask = seenMask,
        )
        // v2.26 开盖刷新：权威态已变真实值（six 为合并后六元表）但
        // 详情页本地文本还停在「-」/「N%断」（localSix 无效槽）时，
        // fill 因无缺位返回 null，旧版直接撒手、页面定格「-」。
        // 这类槽写权威真实值「N%」（不标断），让真实值让位刷新。
        fun realText(slotIdx: Int): String? {
            // v2.28：纯「N%」只许写权威态确认真实的槽。旧版只看合并
            // 六元表，自己上一轮写进页面的「100%」被读回当本地真实，
            // 合并后全真实、fill 不成立，补值槽永远不再标「断」
            // （诊断 auth-partial+local-real no-fill 实证）。
            if (authRealMask and (1 shl slotIdx) == 0) return null
            val merged = six.getOrNull(slotIdx)
            val local = localSix.getOrNull(slotIdx)
            return if (merged != null && merged in 0..100 &&
                (local == null || local !in 0..100)
            ) "$merged%" else null
        }
        // 可疑槽（v2.28）：权威态新鲜（authRealMask 非全）且该槽断开，
        // 合并六元表却有值——只能是自己旧写的纯百分比被读回当真实
        // （进程重启后 own 记录丢失也走这条）。按补值槽处理标「断」，
        // seen 门控与全断联 keep 语义与 fill 一致。
        val keptBySlot = listOf(kept.third, kept.first, kept.second)
        fun suspectText(slotIdx: Int): String? {
            if (authRealMask == 0b111) return null
            if (authRealMask and (1 shl slotIdx) != 0) return null
            val merged = six.getOrNull(slotIdx)
            if (merged == null || merged !in 0..100) return null
            if (seenMask and (1 shl slotIdx) == 0) return "-"
            if (authRealMask == 0 && !batteryKeep) return "-"
            val k = if (keptBySlot[slotIdx] in 0..255) keptBySlot[slotIdx] and 0x7F else -1
            return if (k in 0..100) "$k%断" else null
        }
        if (filled == null) {
            val texts = listOf(
                suspectText(1) ?: realText(1),
                suspectText(2) ?: realText(2),
                suspectText(0) ?: realText(0),
            )
            if (texts.any { it != null }) {
                return texts to "auth-real-refresh six=$six authMask=$authRealMask"
            }
            return null to "no-fill six=$six conn=$connected keep=$batteryKeep seen=$seenMask"
        }
        val v = filled.values // [盒,左,右,...]
        val mask = filled.filledMask
        fun text(slotIdx: Int, bit: Int): String? =
            if (mask and bit != 0) "${v[slotIdx]}%断"
            else suspectText(slotIdx) ?: realText(slotIdx)
        val texts = listOf(
            text(1, FusionBatteryFill.SLOT_LEFT),
            text(2, FusionBatteryFill.SLOT_RIGHT),
            text(0, FusionBatteryFill.SLOT_BOX),
        )
        return texts to "filled mask=$mask v=$v"
    }
}

/**
 * 小米耳机 app 电量补值的纯逻辑（v2.8，可 JVM 测）。
 * 反编译 com.mi.earphone 1.39.0 定案：详情页电量区 BatteryInfoContainer
 * 观察 LiveDataBus 的 DeviceElectricInfo，infoList 按 index 0=左 1=右 2=盒，
 * voltage 即百分比、isCharge 为充电标志；断联或 infoList 为空时整区隐藏。
 * 这里只做两件纯事：把三槽读数排成 FusionBatteryFill 的六元表序
 * [盒,左,右,盒充,左充,右充]（无效槽 -1），以及从设备全部地址
 * （经典/BLE 都算，弹窗回归教训）里认出白名单那台。补不补、补哪槽
 * 仍由 FusionBatteryFill 统一判定，与融合中心完全一致。
 */
object EarphoneBattery {
    /** left/right/box 为原始读数（null 或越界 = 无效槽），充电标志同序。 */
    fun six(
        left: Int?, right: Int?, box: Int?,
        leftCharging: Boolean, rightCharging: Boolean, boxCharging: Boolean,
    ): List<Int> {
        fun v(x: Int?): Int = x?.takeIf { it in 0..100 } ?: -1
        fun c(valid: Boolean, charging: Boolean): Int = if (valid && charging) 1 else 0
        val l = v(left); val r = v(right); val b = v(box)
        return listOf(
            b, l, r,
            c(b >= 0, boxCharging), c(l >= 0, leftCharging), c(r >= 0, rightCharging),
        )
    }

    /** 设备全部地址里任一命中白名单即认这台，返回白名单里的规范 MAC。 */
    fun matchedMac(addresses: Collection<String?>, whitelist: Set<String>): String? {
        for (a in addresses) {
            val mac = MacUtil.normalize(a) ?: continue
            if (mac in whitelist) return mac
        }
        return null
    }
}


/**
 * 电量回传广播的限速闸门（纯逻辑，可 JVM 测）。
 *
 * 背景（2026-12-12 实证）：配置接收愈合在多个目标进程里同时回传电量，
 * 新旧值乒乓成广播风暴，AMS 以 RemoteServiceException 杀掉发送进程
 * （「蓝牙出现异常/设备互联出现异常」弹窗）。愈合已收窄到只在抓电量的
 * com.xiaomi.bluetooth 进程做；这道闸门是第二重保险：同一设备两次
 * BATTERY_SYNC 广播至少间隔 minIntervalMs，窗口内的新值只留最新一份
 * 排队，到期由调用方 drain 后补发——任何路径都刷不出风暴。
 */
class BatteryBcGate(private val minIntervalMs: Long) {
    data class Item(val mac: String, val csv: String?, val disc: Boolean, val conn: String?)

    private class Slot {
        var lastSentAt: Long = Long.MIN_VALUE / 2
        var pendingCsv: String? = null
        var pendingDisc: Boolean = false
        var pendingConn: String? = null
        val hasPending: Boolean get() = pendingCsv != null || pendingDisc || pendingConn != null
    }

    private val slots = HashMap<String, Slot>()

    /** 三值回传：返回要立即广播的 csv；null 表示已排队（只保留最新一份）。
     *  有断开信号排队时不许插队先发：断开与三值必须同批到达设置页，
     *  否则断开信号迟到、设置页按旧时序强制同步，信号语义就乱了。 */
    @Synchronized
    fun offerTriple(mac: String, csv: String, nowMs: Long): String? {
        val s = slots.getOrPut(MacUtil.normalize(mac) ?: mac) { Slot() }
        if (!s.pendingDisc && s.pendingConn == null && nowMs - s.lastSentAt >= minIntervalMs) {
            s.lastSentAt = nowMs
            s.pendingCsv = null
            return csv
        }
        s.pendingCsv = csv
        return null
    }

    /** 断开回传：true 立即广播；false 已排队。有三值排队时同样不许插队。 */
    @Synchronized
    fun offerDisc(mac: String, nowMs: Long): Boolean {
        val s = slots.getOrPut(MacUtil.normalize(mac) ?: mac) { Slot() }
        if (s.pendingCsv == null && s.pendingConn == null && nowMs - s.lastSentAt >= minIntervalMs) {
            s.lastSentAt = nowMs
            s.pendingDisc = false
            return true
        }
        s.pendingDisc = true
        return false
    }

    /** 权威连接态 conn3 回传（v2.25 入闸门）：旧版 reportConnState 直发
     *  绕过闸门，卡帖连发时 conn3 广播无下限。语义同 triple：窗口内
     *  只留最新一份排队，与 triple/disc 同批 drain 不插队。 */
    @Synchronized
    fun offerConn(mac: String, connCsv: String, nowMs: Long): String? {
        val s = slots.getOrPut(MacUtil.normalize(mac) ?: mac) { Slot() }
        if (s.pendingCsv == null && !s.pendingDisc && nowMs - s.lastSentAt >= minIntervalMs) {
            s.lastSentAt = nowMs
            s.pendingConn = null
            return connCsv
        }
        s.pendingConn = connCsv
        return null
    }

    /** 取出所有到期排队项；取出即记为已发。 */
    @Synchronized
    fun drain(nowMs: Long): List<Item> {
        val out = ArrayList<Item>()
        for ((mac, s) in slots) {
            if (s.hasPending && nowMs - s.lastSentAt >= minIntervalMs) {
                out.add(Item(mac, s.pendingCsv, s.pendingDisc, s.pendingConn))
                s.pendingCsv = null
                s.pendingDisc = false
                s.pendingConn = null
                s.lastSentAt = nowMs
            }
        }
        return out
    }

    @Synchronized
    fun hasPending(): Boolean = slots.values.any { it.hasPending }
}


/**
 * 诊断回传节流（纯逻辑，v2.25）：同原因 60 秒去重之外再加全局最小
 * 间隔——旧版原因一变就发，判定在两种原因间乒乓时诊断广播无下限。
 * force（安装心跳）可绕同原因去重，但仍受全局最小间隔约束；
 * 没发出去不记账（调用方拿到 true 才真发，与旧语义一致）。
 */
class DiagGate(
    private val minIntervalMs: Long = 2_000L,
    private val sameReasonMs: Long = 60_000L,
) {
    private var lastReason: String = ""
    private var lastAtMs: Long = Long.MIN_VALUE / 2

    @Synchronized
    fun offer(reason: String, nowMs: Long, force: Boolean = false): Boolean {
        if (nowMs - lastAtMs < minIntervalMs) return false
        if (!force && reason == lastReason && nowMs - lastAtMs < sameReasonMs) return false
        lastReason = reason
        lastAtMs = nowMs
        return true
    }
}

/**
 * 配置同步合并器（纯逻辑，v2.25）：单线程执行 + latest-wins。
 * 旧版每条电量回传都新起线程跑 sync，线程在 syncLock 上无界堆积；
 * 现在同时只跑一轮，跑的过程中新到的请求只记 pending（force 取或），
 * 本轮结束再补跑一轮，队列深度恒 ≤1。
 */
class SyncCoalescer {
    private var running = false
    private var pending = false
    private var currentForce = false
    private var pendingForce = false

    /** 返回 true 表示调用方应启动一轮同步；false 表示已合并进待跑轮次。 */
    @Synchronized
    fun offer(force: Boolean): Boolean {
        if (running) {
            pending = true
            pendingForce = pendingForce || force
            return false
        }
        running = true
        currentForce = force
        return true
    }

    /** 本轮开始时取走本轮 force 标记（待跑轮次的 force 不串轮）。 */
    @Synchronized
    fun takeForce(): Boolean {
        val f = currentForce
        currentForce = false
        return f
    }

    /** 线程启动失败时复位（v2.31），防 running 永真吞掉后续同步。 */
    @Synchronized
    fun reset() {
        running = false; pending = false; currentForce = false; pendingForce = false
    }

    /** 本轮结束：有合并请求返回 true（调用方再跑一轮），否则停机。 */
    @Synchronized
    fun finish(): Boolean {
        if (pending) {
            pending = false
            currentForce = pendingForce
            pendingForce = false
            return true
        }
        running = false
        return false
    }
}

/** 背景帧包内存预算纯逻辑（v2.25）。 */
object BgBudget {
    /** 解码采样倍数：长边压到 ≤ limit。旧条件 maxDim/(sample*2)>=limit
     *  差一档，4095 长边 sample=1 全尺寸解（预算按 2048 算、实际近 2 倍）。 */
    fun sampleSize(maxDim: Int, limit: Int): Int {
        if (maxDim <= 0 || limit <= 0) return 1
        var sample = 1
        while (maxDim / sample > limit && sample < (1 shl 30)) sample *= 2
        return sample
    }

    /** 缓存淘汰数：按插入序（最旧在前）的像素表，淘汰到总像素 ≤ budget，
     *  至少留最新 1 张。旧版 removeEldestEntry 一次只淘汰一张且 ≤3 张
     *  豁免，大帧三张就能超预算长期驻留。 */
    fun evictCount(pxOldestFirst: List<Long>, budgetPx: Long): Int {
        var total = pxOldestFirst.sum()
        var evict = 0
        while (total > budgetPx && evict < pxOldestFirst.size - 1) {
            total -= pxOldestFirst[evict]
            evict++
        }
        return evict
    }

    /**
     * 单个 LazyFrames 实例的解码缓存预算（v2.32）：总顶 30M 像素不变，
     * 但不再按存活实例数均分——预热的闲置背景（用户有 2 张）会把正在
     * 播放那张的预算砍半，预取窗口缩到个位数，解码稍慢就掉帧、缓存
     * 还反复淘汰重解。改播放优先：播放中的拿走大头（每个闲置实例只
     * 留 3M 像素约 2 帧保首帧即显），闲置的在别人播放时只留 3M，
     * 没人播放时才均分。总量仍 ≤30M，OOM 硬顶不破。
     */
    fun instanceBudgetPx(liveInstances: Int, playingInstances: Int, selfPlaying: Boolean): Long {
        val live = maxOf(1, liveInstances)
        val playing = playingInstances.coerceIn(0, live)
        if (playing == 0) return 30_000_000L / live
        // 闲置预留总额封顶 9M（每闲置至多 3M），剩余全归播放池均分：
        // 总量恒 ≤30M，多 key 预热/双卡同播也不破顶（审计修正）
        val idle = live - playing
        val idleReserve = minOf(9_000_000L, 3_000_000L * idle)
        return if (selfPlaying) {
            (30_000_000L - idleReserve) / playing
        } else {
            if (idle > 0) idleReserve / idle else 3_000_000L
        }
    }

    /** 多 key 聚合预算：总量超 cap 时，从最旧 key 起淘汰（保留 keepKey），
     *  返回要淘汰的 key。sizes 为 key->字节/像素（插入序旧→新）。 */
    fun evictKeys(sizes: Map<String, Long>, cap: Long, keepKey: String): List<String> {
        var total = sizes.values.sum()
        if (total <= cap) return emptyList()
        val out = ArrayList<String>()
        for ((k, v) in sizes) {
            if (total <= cap) break
            if (k == keepKey) continue
            out.add(k)
            total -= v
        }
        return out
    }
}

/**
 * 设备融合中心逐槽补值（纯逻辑，2026-12-12 v2.1）。
 *
 * 融合中心耳机卡片的电量六元表 [盒,左,右,盒充,左充,右充]，无效槽为 -1。
 * v2.0 只在三槽全 -1（全断联）时整表补，单耳连接时缺位槽没人补、卡片
 * 显示「-」（用户截图实证）。改逐槽补，与通知栏卡片缺位补值一致：
 *  - 真实值槽（0..100）完全不碰，包括它的充电标志；
 *  - 无效槽用保住的三值填，充电标志填 0（保住值的充电 bit 掩掉，不误报充电）；
 *  - 部分连接时缺位槽本身就是该部位断开的证据，不要求整机断联；
 *  - 三槽全无效时只有确认整机断开（connected=false）才补：状态未知或
 *    已连接（刚连上 power 还没到）都不补，防误补误标；
 *  - 「全断联保留」开关关时三槽全无效不补（与通知卡恢复原样一致），
 *    部分连接缺位补值不受该开关影响。
 * filledMask 记补了哪几槽：bit0=盒 bit1=左 bit2=右，视图层据此只给
 * 补的槽缀「断」。没补任何槽返回 null（调用方原样返回系统结果）。
 */
object FusionBatteryFill {
    const val SLOT_BOX = 1
    const val SLOT_LEFT = 2
    const val SLOT_RIGHT = 4

    data class Result(val values: List<Int>, val filledMask: Int)

    /**
     * six：系统六元表（元素可为 null/越界，一律按无效槽处理）；
     * keptLrb：保住的三值 (左,右,盒)，无记录为 null；
     * connected：整机连接态 true/false/null(未知)，仅三槽全无效时才看。
     */
    fun fill(
        six: List<Int?>,
        keptLrb: Triple<Int, Int, Int>?,
        whitelisted: Boolean,
        batterySync: Boolean,
        connected: Boolean?,
        batteryKeep: Boolean = true,
        seenMask: Int = 0b111,
    ): Result? {
        if (!batterySync || !whitelisted) return null
        val kept = keptLrb ?: return null
        // 槽序与六元表一致：0=盒 1=左 2=右
        val cur = (0..2).map { six.getOrNull(it)?.takeIf { v -> v in 0..100 } }
        if (cur.all { it != null }) return null
        // 确认全断联且 keep 关：四处都不显示（v2.31）——本地一槽残留
        // 真实值时旧版按部分连接补其余槽，与耳机 app 不一致
        if (connected == false && !batteryKeep) return null
        if (cur.all { it == null } && connected != false) return null
        val keptBySlot = listOf(kept.third, kept.first, kept.second)
        val out = IntArray(6)
        var mask = 0
        for (i in 0..2) {
            val c = cur[i]
            if (c != null) {
                out[i] = c
                out[i + 3] = six.getOrNull(i + 3) ?: 0
            } else {
                val k = if (keptBySlot[i] in 0..255) keptBySlot[i] and 0x7F else -1
                // seen 门控（v2.22）：本轮会话从未出现过真实值的部位
                // （关盖太快盒没连上）不补旧值，保持 -1 显示「-」
                if (k in 0..100 && (seenMask and (1 shl i)) != 0) {
                    out[i] = k
                    out[i + 3] = 0
                    mask = mask or (1 shl i)
                } else {
                    out[i] = -1
                    out[i + 3] = 0
                }
            }
        }
        if (mask == 0) return null
        return Result(out.toList(), mask)
    }

    /**
     * 剔除本地六元表里「自己刚补过」的值（v2.28）：数据出口补过的
     * 三值会再进详情卡入口，补值槽数值与真实值无异，localRealWins
     * 把它当真实槽压过权威断开槽，合并全真实后旧补值记录被清、
     * 「断」标记消失。上一轮补值记录（subValues 六元表序+mask）
     * 命中的槽按无效处理，让权威态重新裁决。纯逻辑可 JVM 测。
     */
    fun sanitizeFilledLocal(
        localSix: List<Int>, subValues: List<Int>?, subMask: Int,
        subAgeMs: Long = 0L,
    ): List<Int> {
        // 只剔 5 秒内自己刚补的值（v2.31）：无年龄限制时后来真实值
        // 与旧补值同数值会被反复剔成无效、重补「断」自我续命
        if (subValues == null || subMask == 0 || subAgeMs !in 0..5_000L) return localSix
        return (0..5).map { i ->
            val v = localSix.getOrElse(i) { -1 }
            if (i < 3 && subMask and (1 shl i) != 0 && v == subValues.getOrNull(i)) -1 else v
        }
    }

    /**
     * 视图层标记用的有效 mask（v2.4）。
     * 详情卡入口自己补值时 fillMask 就是答案；但首次渲染的数据已在
     * getBluetoothDeviceBattery 出口补过，入口再补 mask=0，此时复用
     * 5 秒内同设备刚补的 mask（sameTriple 确认是同一轮渲染的三值）。
     * 标记只按 mask 定位槽位，不靠数值相等猜哪个槽是补的——三值同为
     * 100 时数值匹配分不清真实槽与补值槽，正是 v2.3 漏标/误标的来源。
     */
    fun effectiveMask(
        fillMask: Int, subMask: Int, subAgeMs: Long, sameTriple: Boolean,
        authAllReal: Boolean = false,
    ): Int {
        // v2.27 开盖刷新：权威态已全真实时绝不复用旧补值 mask——开盖后
        // 真实三值与补值三值数值相同（100/100/95），旧逻辑 sameTriple
        // 命中就把真实槽继续标「断」（还带充电图标），卡片定格断联值。
        if (authAllReal) return 0
        if (fillMask != 0) return fillMask
        if (sameTriple && subAgeMs in 0..5_000L) return subMask
        return 0
    }
}
