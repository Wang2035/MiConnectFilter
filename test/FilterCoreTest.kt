import io.github.wang2035.miconnectfilter.*

var failures = 0
fun check(name: String, cond: Boolean) {
    if (cond) println("PASS $name") else { println("FAIL $name"); failures++ }
}

fun writeTmp(content: String): java.io.File {
    val f = java.io.File.createTempFile("mcf-test", ".conf")
    f.writeText(content)
    f.deleteOnExit()
    return f
}

fun main() {
    val now = 1_700_000_000_000L
    val myMac = "AA:BB:CC:11:22:33"
    val otherMac = "11:22:33:44:55:66"

    // --- MAC normalize ---
    check("normalize colon", MacUtil.normalize("aa:bb:cc:11:22:33") == myMac)
    check("normalize dash", MacUtil.normalize("AA-BB-CC-11-22-33") == myMac)
    check("normalize plain", MacUtil.normalize("aabbcc112233") == myMac)
    check("normalize spaces", MacUtil.normalize(" AA BB CC 11 22 33 ") == myMac)
    check("normalize invalid short", MacUtil.normalize("AA:BB:CC") == null)
    check("normalize invalid hex", MacUtil.normalize("GG:BB:CC:11:22:33") == null)
    check("normalize null", MacUtil.normalize(null) == null)
    check("extract macs", MacUtil.extractMacs("dev $otherMac and aa-bb-cc-11-22-33 x") ==
        listOf(otherMac, myMac))
    check("extract none", MacUtil.extractMacs("no mac here").isEmpty())

    // --- config parse/render ---
    val cfgText = FilterConfig.render(true, setOf(myMac.lowercase()), now + 60_000, false)
    val cfg = FilterConfig.parse(cfgText)
    check("render/parse enabled", cfg.enabled)
    check("render/parse whitelist normalized", cfg.whitelist == setOf(myMac))
    check("render/parse bypass", cfg.bypassUntilMs == now + 60_000)
    val cfg2 = FilterConfig.parse("enabled=0\nwhitelist=$otherMac, $myMac\nbypass_until=0\ndebug=1\n")
    check("parse disabled", !cfg2.enabled)
    check("parse whitelist 2", cfg2.whitelist == setOf(otherMac, myMac))
    check("parse debug", cfg2.debug)
    check("parse bg default empty", cfg2.bgMap.isEmpty())
    val myKey = MacUtil.keyOf(myMac)!!
    val cfgBg = FilterConfig.parse(
        FilterConfig.render(true, setOf(myMac), 0L, false, mapOf("all" to 7L, myKey to 3L)),
    )
    check("render/parse bg_map", cfgBg.bgMap == mapOf("all" to 7L, myKey to 3L))
    val cfgBg2 = FilterConfig.of(true, "", 0L, false, "all:9")
    check("of bg_map", cfgBg2.bgMap == mapOf("all" to 9L))
    check("bgKeysFor order specific-then-all", cfgBg.bgKeysFor(myMac) == listOf(myKey, "all"))
    check("bgKeysFor all only", cfgBg.bgKeysFor(otherMac) == listOf("all"))
    check("bgKeysFor empty", FilterConfig().bgKeysFor(myMac).isEmpty())
    check("bgKeysFor BLE mac + allMacs specific first", cfgBg.bgKeysFor("C8:C5:9B:EC:A1:C6", listOf(myMac)) == listOf(myKey, "all"))
    check("bgKeysFor specific only via allMacs no all", FilterConfig(bgMap = mapOf(myKey to 3L)).bgKeysFor("C8:C5:9B:EC:A1:C6", listOf(myMac)) == listOf(myKey))
    check("bgKeysFor no match no all empty", FilterConfig(bgMap = mapOf(myKey to 3L)).bgKeysFor(otherMac, listOf("C8:C5:9B:EC:A1:C6")).isEmpty())
    // v2.24：BLE 变体首字节差 0x40（A0:90:B5:DB:48:0D ↔ E0:90:B5:DB:48:0D），无地址表也要命中单台
    val cfgVar = FilterConfig(bgMap = mapOf("A090B5DB480D" to 1L))
    check("bgKeysFor BLE variant xor40 specific", cfgVar.bgKeysFor("E0:90:B5:DB:48:0D") == listOf("A090B5DB480D"))
    check("bgKeysFor variant specific before all", FilterConfig(bgMap = mapOf("all" to 7L, "A090B5DB480D" to 1L)).bgKeysFor("E0:90:B5:DB:48:0D") == listOf("A090B5DB480D", "all"))
    check("bgKeysFor variant no false hit", cfgVar.bgKeysFor("E0:90:B5:DB:48:0E").isEmpty())
    val cfgLegacy = FilterConfig.parse("enabled=1\nbg_version=4\n")
    check("legacy bg_version -> all", cfgLegacy.bgMap == mapOf("all" to 4L))
    check("keyOf/macOfKey roundtrip", MacUtil.macOfKey(myKey) == myMac)

    val base = FilterConfig(enabled = true, whitelist = setOf(myMac), bypassUntilMs = 0)
    fun probe(mac: String? = otherMac, bonded: Boolean? = false, name: String? = "Redmi Buds 5",
              xiaomi: Boolean = true, popup: Boolean = true, strong: Boolean = false) =
        Probe(mac, bonded, name, xiaomi, popup, strong)

    // --- decision matrix ---
    check("whitelist allowed", FilterCore.decide(base, probe(mac = myMac), now) == Decision.ALLOW)
    check("bonded allowed (paired flows, non-popup)", FilterCore.decide(base, probe(bonded = true, popup = false), now) == Decision.ALLOW)
    check("bonded popup blocked (strict hardcoded)", FilterCore.decide(base, probe(bonded = true), now) == Decision.BLOCK)
    check("bonded allowed even no name", FilterCore.decide(base,
        Probe(otherMac, true, null, false, true), now) == Decision.ALLOW)
    check("other xiaomi unbonded popup blocked", FilterCore.decide(base, probe(), now) == Decision.BLOCK)
    check("other xiaomi not popup passes", FilterCore.decide(base, probe(popup = false), now) == Decision.PASS)
    check("non-xiaomi popup passes", FilterCore.decide(base,
        probe(name = "Galaxy Buds2", xiaomi = false), now) == Decision.PASS)
    check("xiaomi phone name not earbud passes", FilterCore.decide(base,
        probe(name = "Xiaomi 15 Pro", xiaomi = false), now) == Decision.PASS)
    check("name-only xiaomi earbud blocked", FilterCore.decide(base,
        Probe(otherMac, false, "Xiaomi Buds 4 Pro", false, true), now) == Decision.BLOCK)
    check("no mac + popup + not strong passes", FilterCore.decide(base,
        Probe(null, null, "Redmi Buds 4", true, true, false), now) == Decision.PASS)
    check("no mac + strong discovery blocked", FilterCore.decide(base,
        Probe(null, false, "Redmi Buds 4", true, true, true), now) == Decision.BLOCK)
    check("no mac + bonded passes as allow", FilterCore.decide(base,
        Probe(null, true, "Redmi Buds 4", true, true, true), now) == Decision.ALLOW)
    check("disabled passes all", FilterCore.decide(base.copy(enabled = false), probe(), now) == Decision.PASS)

    // --- bypass (temporary allow for adding new device) ---
    val bypassCfg = base.copy(bypassUntilMs = now + 5 * 60_000)
    check("bypass active allows other xiaomi", FilterCore.decide(bypassCfg, probe(), now) == Decision.ALLOW)
    check("bypass still active at +4:59", FilterCore.decide(bypassCfg, probe(), now + 299_000) == Decision.ALLOW)
    check("bypass expired at +5:00 blocks again", FilterCore.decide(bypassCfg, probe(), now + 300_000) == Decision.BLOCK)
    check("bypass minutes clamp low", FilterCore.clampBypassMinutes(0) == 1)
    check("bypass minutes clamp high", FilterCore.clampBypassMinutes(30) == 5)
    check("bypass minutes 3 ok", FilterCore.clampBypassMinutes(3) == 3)

    // --- earbud name detection ---
    check("name Redmi Buds", FilterCore.isXiaomiEarbudName("Redmi Buds 5 Pro"))
    check("name Xiaomi Buds", FilterCore.isXiaomiEarbudName("Xiaomi Buds 4"))
    check("name FlipBuds", FilterCore.isXiaomiEarbudName("FlipBuds Pro"))
    check("name Mi True Wireless", FilterCore.isXiaomiEarbudName("Mi True Wireless Earbuds Basic"))
    check("name POCO Buds", FilterCore.isXiaomiEarbudName("POCO Buds X1"))
    check("name xiaomi phone no", !FilterCore.isXiaomiEarbudName("Xiaomi 15"))
    check("name galaxy buds no", !FilterCore.isXiaomiEarbudName("Galaxy Buds2 Pro"))
    check("name airpods no", !FilterCore.isXiaomiEarbudName("AirPods Pro"))
    check("name null no", !FilterCore.isXiaomiEarbudName(null))

    // --- targets (OS3 adaptation + recommended scope) ---
    check("target connectionshare removed (OS4 absent)", !Targets.PACKAGES.contains("com.miui.connectionshare"))
    check("target milink (OS3 interconnect)", Targets.PACKAGES.contains("com.milink.service"))
    check("target bluetoothext removed (OS4 absent)", !Targets.PACKAGES.contains("com.miui.bluetoothext"))
    check("target xiaomi.bluetooth", Targets.PACKAGES.contains("com.xiaomi.bluetooth"))
    check("target android.bluetooth", Targets.PACKAGES.contains("com.android.bluetooth"))
    check("target mi_connect_service", Targets.PACKAGES.contains("com.xiaomi.mi_connect_service"))
    check("targets exactly 4", Targets.PACKAGES.size == 4)
    check("labels for all targets", Targets.LABELS.keys == Targets.PACKAGES)
    check("recommended is all supported", Targets.RECOMMENDED == Targets.PACKAGES && Targets.RECOMMENDED.size == 4)
    check("recommended subset of supported", Targets.PACKAGES.containsAll(Targets.RECOMMENDED))
    check("target does not include system framework", !Targets.PACKAGES.contains("android"))

    // --- broadcast config factory ---
    val bc = FilterConfig.of(false, "aa:bb:cc:11:22:33, $otherMac", -5L, true)
    check("bus config enabled false", !bc.enabled)
    check("bus config whitelist", bc.whitelist == setOf(myMac, otherMac))
    check("bus config bypass clamped", bc.bypassUntilMs == 0L)
    check("bus config debug", bc.debug)
    val bc2 = FilterConfig.of(true, "", now + 1000, false)
    check("bus bypass decides allow", FilterCore.decide(bc2,
        Probe(otherMac, false, "Redmi Buds 5", true, true), now) == Decision.ALLOW)

    // --- reasons (v1.6 diagnostics) ---
    check("reason disabled", FilterCore.decideWithReason(base.copy(enabled = false), probe(), now).second == "disabled")
    check("reason bypass", FilterCore.decideWithReason(bypassCfg, probe(), now).second == "bypass-active")
    check("reason bonded", FilterCore.decideWithReason(base, probe(bonded = true, popup = false), now).second == "bonded")
    check("reason whitelisted", FilterCore.decideWithReason(base, probe(mac = myMac, bonded = null), now).second == "whitelisted")
    check("reason unbonded block", FilterCore.decideWithReason(base, probe(), now).second == "unbonded-xiaomi-popup")
    check("reason not popup", FilterCore.decideWithReason(base, probe(popup = false), now).second == "not-popup")
    check("reason unknown pass", FilterCore.decideWithReason(base,
        Probe(null, null, "Redmi Buds 4", true, true, false), now).second == "unknown-pass")

    // --- strict hardcoded (v1.14) ---
    check("strict bonded non-popup allowed", FilterCore.decide(base, probe(bonded = true, popup = false), now) == Decision.ALLOW)
    check("strict bonded whitelisted allowed", FilterCore.decide(
        base.copy(whitelist = setOf(otherMac)), probe(mac = otherMac, bonded = true), now) == Decision.ALLOW)
    check("strict reason", FilterCore.decideWithReason(base, probe(bonded = true), now).second == "strict-bonded-not-whitelisted")

    // --- paired list grouping (v1.17: same-device multi-address merge, like system settings) ---
    val g1 = PairedGrouping.group(listOf(
        PairedEntry("布洛芬缓释胶囊2粒/盒", "00:BB:43:1C:B8:9C"),
        PairedEntry("布洛芬缓释胶囊2粒/盒", "00:BB:43:1C:F9:EC"),
        PairedEntry("REDMI Buds 8 青春版", "A0:90:B5:DB:48:0D"),
    ))
    check("group same-name merges", g1.size == 2 && g1[0].size == 2)
    check("group keeps macs", g1[0].map { it.mac } == listOf("00:BB:43:1C:B8:9C", "00:BB:43:1C:F9:EC"))
    check("group other separate", g1[1].single().mac == "A0:90:B5:DB:48:0D")
    val g2 = PairedGrouping.group(listOf(
        PairedEntry("A", "11:11:11:11:11:11"),
        PairedEntry("B", "22:22:22:22:22:22"),
        PairedEntry("A", "33:33:33:33:33:33"),
    ))
    check("group non-adjacent merges, order kept", g2.size == 2 && g2[0].map { it.mac } ==
        listOf("11:11:11:11:11:11", "33:33:33:33:33:33") && g2[1].single().name == "B")
    val g3 = PairedGrouping.group(listOf(
        PairedEntry(null, "44:44:44:44:44:44"),
        PairedEntry("  ", "55:55:55:55:55:55"),
        PairedEntry(null, "66:66:66:66:66:66"),
    ))
    check("group blank names never merge", g3.size == 3)
    check("group empty", PairedGrouping.group(emptyList()).isEmpty())
    check("wl status all", PairedGrouping.status(listOf("A", "B"), setOf("A", "B", "C")) == PairedGrouping.WlStatus.ALL)
    check("wl status partial", PairedGrouping.status(listOf("A", "B"), setOf("A")) == PairedGrouping.WlStatus.PARTIAL)
    check("wl status none", PairedGrouping.status(listOf("A", "B"), setOf("C")) == PairedGrouping.WlStatus.NONE)
    check("wl status empty macs", PairedGrouping.status(emptyList(), setOf("A")) == PairedGrouping.WlStatus.NONE)


    // 电量回传限速闸门（2026-12-12 广播风暴修复）
    val gate = BatteryBcGate(5_000L)
    check("gate first sends", gate.offerTriple("AA", "60,65,90", 1_000L) == "60,65,90")
    check("gate window queues", gate.offerTriple("AA", "59,65,90", 2_000L) == null)
    check("gate queue keeps latest", gate.offerTriple("AA", "58,65,90", 3_000L) == null)
    check("gate other mac unaffected", gate.offerTriple("BB", "80,80,80", 3_000L) == "80,80,80")
    check("gate drain early empty", gate.drain(5_999L).isEmpty())
    val drained = gate.drain(6_000L)
    check("gate drain latest only", drained.size == 1 && drained[0].mac == "AA" &&
        drained[0].csv == "58,65,90" && !drained[0].disc && drained[0].conn == null)
    check("gate disc queues in window", !gate.offerDisc("AA", 6_500L))
    check("gate triple merges with disc", gate.offerTriple("AA", "57,65,90", 7_000L) == null)
    val drained2 = gate.drain(11_000L)
    check("gate drain triple+disc", drained2.size == 1 && drained2[0].csv == "57,65,90" && drained2[0].disc)
    check("gate no pending after drain", !gate.hasPending())
    check("gate disc sends after window", gate.offerDisc("AA", 16_000L))
    // 风暴模拟：1 秒内 offer 10000 次，最多立即发 1 次、排队只留 1 份
    val storm = BatteryBcGate(5_000L)
    var immediate = 0
    for (i in 0 until 10_000) {
        if (storm.offerTriple("AA", "$i,1,1", 1_000L + i % 1_000) != null) immediate++
    }
    check("gate storm capped", immediate == 1 && storm.drain(6_000L).size == 1)

    // 融合中心逐槽补值（2026-12-12 v2.1）：六元表 [盒,左,右,盒充,左充,右充]
    val kept3 = Triple(90, 95, 80) // 左,右,盒
    fun ff(six: List<Int?>, k: Triple<Int, Int, Int>? = kept3, wl: Boolean = true,
           sync: Boolean = true, conn: Boolean? = null) =
        FusionBatteryFill.fill(six, k, wl, sync, conn)
    // 全连接三值齐：不补
    check("fusion all real no fill", ff(listOf(80, 90, 95, 0, 0, 0), conn = true) == null)
    // 单耳连接（右真实 100，盒/左缺位）：补另两槽，真实槽充电位不碰
    val partial = ff(listOf(-1, -1, 100, 0, 0, 1))
    check("fusion partial fills missing", partial?.values == listOf(80, 90, 100, 0, 0, 1))
    check("fusion partial mask box+left", partial?.filledMask ==
        (FusionBatteryFill.SLOT_BOX or FusionBatteryFill.SLOT_LEFT))
    // 全断联三槽全无效 + 确认断开：补三槽
    val fullFill = ff(listOf(-1, -1, -1, 0, 0, 0), conn = false)
    check("fusion full disconnected fills all",
        fullFill?.values == listOf(80, 90, 95, 0, 0, 0) && fullFill.filledMask == 0b111)
    // 状态未知 + 全 -1：不补；已连接但全 -1（power 未到）：不补
    check("fusion unknown state no fill", ff(listOf(-1, -1, -1, 0, 0, 0), conn = null) == null)
    check("fusion connected all invalid no fill", ff(listOf(-1, -1, -1, 0, 0, 0), conn = true) == null)
    // 非白名单 / 开关关 / 无保住值：不补
    check("fusion not whitelisted", ff(listOf(-1, -1, 100, 0, 0, 0), wl = false) == null)
    check("fusion sync off", ff(listOf(-1, -1, 100, 0, 0, 0), sync = false) == null)
    check("fusion no kept", ff(listOf(-1, -1, 100, 0, 0, 0), k = null) == null)
    // 保住值带充电 bit：掩掉后填，补的槽充电标志保持 0
    val chgBit = ff(listOf(-1, -1, 100, 0, 0, 0), k = Triple(90 or 0x80, 95, 80 or 0x80))
    check("fusion charging bit masked", chgBit?.values == listOf(80, 90, 100, 0, 0, 0))
    // 保住的某槽无效：该槽不补、其余照补
    val someBad = ff(listOf(-1, -1, -1, 0, 0, 0), k = Triple(-1, 95, 80), conn = false)
    check("fusion kept invalid slot skipped",
        someBad?.values == listOf(80, -1, 95, 0, 0, 0) &&
            someBad.filledMask == (FusionBatteryFill.SLOT_BOX or FusionBatteryFill.SLOT_RIGHT))

    // --- v2.2 新增 ---
    // 融合全断联 + battery_keep 关：不补；部分连接不受 keep 影响照补
    check("fusion keep off full no fill",
        FusionBatteryFill.fill(listOf(-1, -1, -1, 0, 0, 0), kept3, true, true, false, batteryKeep = false) == null)
    check("fusion keep off partial fills",
        FusionBatteryFill.fill(listOf(-1, -1, 100, 0, 0, 0), kept3, true, true, null, batteryKeep = false)
            ?.values == listOf(80, 90, 100, 0, 0, 0))
    // v2.4 effectiveMask：入口自己补的 mask 优先；已在数据出口补过
    // （入口 mask=0）时复用 5 秒内同轮渲染的 mask；过期/不同轮不复用
    check("effmask own fill wins",
        FusionBatteryFill.effectiveMask(0b011, 0b111, 100L, true) == 0b011)
    check("effmask reuse recent same triple",
        FusionBatteryFill.effectiveMask(0, 0b011, 100L, true) == 0b011)
    check("effmask stale no reuse",
        FusionBatteryFill.effectiveMask(0, 0b011, 5_001L, true) == 0)
    check("effmask diff triple no reuse",
        FusionBatteryFill.effectiveMask(0, 0b011, 100L, false) == 0)
    check("effmask none", FusionBatteryFill.effectiveMask(0, 0, 0L, true) == 0)
    // v2.27 开盖刷新：权威态全真实时不复用旧 mask（真实三值与补值
    // 三值数值相同，复用会把真实槽继续标「断」）
    check("effmask auth all real no reuse",
        FusionBatteryFill.effectiveMask(0, 0b011, 100L, true, authAllReal = true) == 0)
    check("effmask auth all real own fill suppressed",
        FusionBatteryFill.effectiveMask(0b011, 0b011, 100L, true, authAllReal = true) == 0)
    // 闸门跨类型不插队：disc 排队时 triple 即使过窗口也排队同批 drain
    val gate2 = BatteryBcGate(5_000L)
    check("gate2 first triple", gate2.offerTriple("AA", "60,65,90", 0L) == "60,65,90")
    check("gate2 disc queues", !gate2.offerDisc("AA", 1_000L))
    check("gate2 triple behind disc queues", gate2.offerTriple("AA", "59,65,90", 9_000L) == null)
    val d2 = gate2.drain(9_000L)
    check("gate2 drain merged", d2.size == 1 && d2[0].csv == "59,65,90" && d2[0].disc)
    // battery3 解析：坏 token 不错位、充电 bit 接受并掩掉
    val b3 = FilterConfig.parse("battery3=AABBCC112233:90,x,80\n")
    check("battery3 bad token drops entry no shift", b3.battery3[myKey] == null)
    val b3c = FilterConfig.parse("battery3=AABBCC112233:${90 or 0x80},95,${80 or 0x80}\n")
    check("battery3 charging bit masked", b3c.battery3[myKey] == "90,95,80")
    // bypass_until 钳制：写坏的远期值钳到当前+5 分钟内
    val farFuture = System.currentTimeMillis() + 365L * 24 * 3600 * 1000
    val clamped = FilterConfig.parse("bypass_until=$farFuture\n").bypassUntilMs
    check("bypass clamped", clamped in 1..(System.currentTimeMillis() + 5 * 60_000L + 1_000L))
    check("bypass negative zero", FilterConfig.parse("bypass_until=-5\n").bypassUntilMs == 0L)
    // MAC 正则词边界：长十六进制串里不截假 MAC
    check("mac no fake in long hex",
        MacUtil.extractMacs("id=AA:BB:CC:11:22:33:44").isEmpty())
    check("mac boundary ok",
        MacUtil.extractMacs("dev=AA:BB:CC:11:22:33;") == listOf(myMac))
    // 配置序号往返
    val seqCfg = FilterConfig.parse(
        FilterConfig.render(true, setOf(myMac), 0L, false, seq = 123456789L),
    )
    check("config seq roundtrip", seqCfg.seq == 123456789L)

    // --- v2.5 源头层判定：广播/扫描/fastconnect 只拦能确认的陌生耳机 ---
    fun srcProbe(mac: String? = otherMac, bonded: Boolean? = false, name: String? = "Redmi Buds 5",
                 xiaomi: Boolean = true, popup: Boolean = true, strong: Boolean = true,
                 candidates: List<String> = emptyList()) =
        Probe(mac, bonded, name, xiaomi, popup, strong, candidates)
    // 无 MAC + 强信号：源头不拦（旧版广播层就这么吞掉自家弹窗触发广播）
    check("source no-mac strong passes",
        FilterCore.decideSourceWithReason(base, srcProbe(mac = null), now) ==
            (Decision.PASS to "source-no-mac"))
    // 已配对不在白名单：源头放行，严格拦截留给弹窗层
    check("source bonded non-whitelist passes",
        FilterCore.decideSourceWithReason(base, srcProbe(bonded = true), now).first == Decision.ALLOW)
    // 配对状态不明：源头放行
    check("source bonded unknown passes",
        FilterCore.decideSourceWithReason(base, srcProbe(bonded = null), now) ==
            (Decision.PASS to "source-bonded-unknown"))
    // 能确认的陌生小米耳机：源头照拦
    check("source unbonded xiaomi blocked",
        FilterCore.decideSourceWithReason(base, srcProbe(), now).first == Decision.BLOCK)
    // 白名单源头放行
    check("source whitelist allowed",
        FilterCore.decideSourceWithReason(base, srcProbe(mac = myMac), now).first == Decision.ALLOW)
    // 粘连 MAC：严格提取不到，候选与白名单对上即放行（源头层与弹窗层都认）
    check("glued mac strict extract misses",
        MacUtil.extractMacs("dev" + myMac + "FF").isEmpty())
    check("glued mac candidate found",
        MacUtil.extractMacCandidates("dev" + myMac + "FF") == listOf(myMac))
    check("source glued whitelist allowed",
        FilterCore.decideSourceWithReason(base,
            srcProbe(mac = null, candidates = listOf(myMac)), now) ==
            (Decision.ALLOW to "whitelisted-candidate"))
    check("popup glued whitelist allowed",
        FilterCore.decideWithReason(base,
            srcProbe(mac = null, candidates = listOf(myMac)), now).first == Decision.ALLOW)
    // 时间戳/长 ID 截出的假候选：不在白名单不采信，源头不拦、弹窗层强信号才拦
    val fakeCandidates = MacUtil.extractMacCandidates("id=11:22:33:44:55:66:77")
    check("fake candidate not trusted at source",
        FilterCore.decideSourceWithReason(base,
            srcProbe(mac = null, candidates = fakeCandidates), now).first == Decision.PASS)
    check("extractMacs still no fake", MacUtil.extractMacs("id=11:22:33:44:55:66:77").isEmpty())

    // --- v2.7 地址表认自家耳机：弹窗 DEVICE 是 BLE 广播地址（未配对），
    // headset_addresses 里带经典白名单地址 -> 放行；陌生地址表不含白名单照拦 ---
    val bleMac = "C8:C5:9B:EC:A1:C6"
    check("popup ble addr + whitelist classic in list allowed",
        FilterCore.decideWithReason(base,
            Probe(bleMac, false, null, true, true, false, emptyList(), listOf(bleMac, myMac)), now) ==
            (Decision.ALLOW to "whitelisted-address-list"))
    check("popup ble addr list without whitelist blocked",
        FilterCore.decideWithReason(base,
            Probe(bleMac, false, null, true, true, false, emptyList(), listOf(bleMac, otherMac)), now).first ==
            Decision.BLOCK)
    check("source ble addr + whitelist classic allowed",
        FilterCore.decideSourceWithReason(base,
            Probe(bleMac, false, null, true, true, true, emptyList(), listOf(myMac)), now).first ==
            Decision.ALLOW)
    check("bonded strict still blocks non-whitelist list",
        FilterCore.decideWithReason(base,
            Probe(otherMac, true, "Redmi Buds 5", true, true, false, emptyList(), listOf(otherMac)), now).first ==
            Decision.BLOCK)
    check("bonded with whitelist addr in list allowed",
        FilterCore.decideWithReason(base,
            Probe(otherMac, true, "Redmi Buds 5", true, true, false, emptyList(), listOf(otherMac, myMac)), now).first ==
            Decision.ALLOW)

    // ---- 小米耳机 app 电量（v2.8）：六元表序与地址认领 ----
    check("earphone six order box-left-right",
        EarphoneBattery.six(80, 90, 70, true, false, true) == listOf(70, 80, 90, 1, 1, 0))
    check("earphone six invalid slots -1 no charge",
        EarphoneBattery.six(null, 90, 101, true, false, true) == listOf(-1, -1, 90, 0, 0, 0))
    check("earphone six all invalid",
        EarphoneBattery.six(-1, null, 200, false, false, false) == listOf(-1, -1, -1, 0, 0, 0))
    check("earphone matchedMac ble+classic list",
        EarphoneBattery.matchedMac(listOf(bleMac, myMac), setOf(myMac)) == myMac)
    check("earphone matchedMac none",
        EarphoneBattery.matchedMac(listOf(bleMac, otherMac, null, ""), setOf(myMac)) == null)
    check("earphone partial fill right real",
        FusionBatteryFill.fill(
            EarphoneBattery.six(null, 90, null, false, false, false),
            Triple(80, 85, 70), whitelisted = true, batterySync = true,
            connected = null, batteryKeep = false,
        )?.let { it.values == listOf(70, 80, 90, 0, 0, 0) && it.filledMask == 0b011 } == true)
    check("earphone full disconnect fill needs keep",
        FusionBatteryFill.fill(
            EarphoneBattery.six(null, null, null, false, false, false),
            Triple(80, 85, 70), whitelisted = true, batterySync = true,
            connected = false, batteryKeep = false,
        ) == null &&
        FusionBatteryFill.fill(
            EarphoneBattery.six(null, null, null, false, false, false),
            Triple(80, 85, 70), whitelisted = true, batterySync = true,
            connected = false, batteryKeep = true,
        )?.filledMask == 0b111)
    check("earphone connected all valid no fill",
        FusionBatteryFill.fill(
            EarphoneBattery.six(80, 90, 70, false, false, false),
            Triple(1, 2, 3), whitelisted = true, batterySync = true,
            connected = true, batteryKeep = true,
        ) == null)

    // ---- 设置蓝牙详情页断联电量（v2.15，列表摘要不显示）----
    val kept = Triple(100, 90, 80)
    check("settings detail full disconnect texts",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = true).first == listOf("100%断", "90%断", "80%断"))
    check("settings detail full disconnect keep off no texts",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = false).first == null)
    check("settings detail partial fill marks filled slots only",
        SettingsBattery.detailTexts(listOf(-1, 70, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false).first == listOf(null, "90%断", "80%断"))
    check("settings detail connected all valid untouched",
        SettingsBattery.detailTexts(listOf(80, 70, 90, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = true).first == null)
    check("settings detail not whitelisted untouched",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = false, batterySync = true, connected = false,
            batteryKeep = true).first == null)
    check("settings detail sync off untouched",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = false, connected = false,
            batteryKeep = true).first == null)
    check("settings detail no kept untouched",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), null,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = true).first == null)
    check("settings detail unknown conn all invalid untouched",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = null,
            batteryKeep = true).first == null)
    // 详情页字段+文本 → 六元表：文本「-」为准，字段旧值/初始 0 不算真实
    check("settings detail six dash text invalid despite stale field",
        SettingsBattery.sixFromDetail(95, 100, 100, "-", "100%", "-") ==
            listOf(-1, -1, 100, 0, 0, 0))
    check("settings detail six init zero fields dash texts invalid",
        SettingsBattery.sixFromDetail(0, 0, 0, "-", "-", "-") ==
            listOf(-1, -1, -1, 0, 0, 0))
    check("settings detail six charge bit and 255 invalid",
        SettingsBattery.sixFromDetail(255, 100 or 128, 80, "-", "100%", "80%") ==
            listOf(80, -1, 100, 0, 0, 1))
    check("settings detail six already filled text invalid idempotent",
        SettingsBattery.sixFromDetail(100, 100, 100, "100%断", "100%", "100%断") ==
            listOf(-1, -1, 100, 0, 0, 0))
    // v2.17 视图树扫描路径：无字段、只靠文本
    check("settings detail rawFromText percent",
        SettingsBattery.rawFromText("100%") == 100 &&
            SettingsBattery.rawFromText(" 0% ") == 0)
    check("settings detail rawFromText dash and filled null",
        SettingsBattery.rawFromText("-") == null &&
            SettingsBattery.rawFromText("100%断") == null &&
            SettingsBattery.rawFromText(null) == null &&
            SettingsBattery.rawFromText("101%") == null)
    check("settings detail six text-only partial",
        SettingsBattery.sixFromDetail(
            SettingsBattery.rawFromText("-"),
            SettingsBattery.rawFromText("100%"),
            SettingsBattery.rawFromText("-"),
            "-", "100%", "-") == listOf(-1, -1, 100, 0, 0, 0))

    // v2.19 文本定位：布局实证每列数值+标签同父容器，id 对不上时按标签配对
    check("settings locate by labels sibling structure",
        SettingsBattery.locateByLabels(
            listOf("布洛芬", "-", "左", "100%", "右", "-", "充电盒", "通透"),
            listOf(0, 1, 1, 2, 2, 3, 3, 4)) == listOf(1, 3, 5))
    check("settings locate by labels value after label",
        SettingsBattery.locateByLabels(
            listOf("左", "90%", "右", "-", "充电盒", "80%断"),
            listOf(1, 1, 2, 2, 3, 3)) == listOf(1, 3, 5))
    check("settings locate by labels missing labels null",
        SettingsBattery.locateByLabels(
            listOf("蓝牙", "已连接"), listOf(0, 0)) ==
            listOf(null, null, null))
    check("settings locate by labels ignores distant percent",
        SettingsBattery.locateByLabels(
            listOf("左", "a", "b", "c", "d", "50%"),
            listOf(1, 2, 3, 4, 5, 6)) == listOf(null, null, null))

    // ---- 可选作用域状态分类（v2.9）：db 勾选为准，心跳辅助 ----
    check("scope unchecked label",
        ScopeClassify.label(false, running = true, heartbeatFresh = false) == "未勾选")
    check("scope checked not running label",
        ScopeClassify.label(true, running = false, heartbeatFresh = false) == "已勾选未运行")
    check("scope running not injected label",
        ScopeClassify.label(true, running = true, heartbeatFresh = false) == "运行中未注入")
    check("scope injected label",
        ScopeClassify.label(true, running = true, heartbeatFresh = true) == "已注入")
    check("scope enabled by db despite no heartbeat",
        ScopeClassify.enabled(true, heartbeatFresh = false))
    check("scope disabled by db despite heartbeat",
        !ScopeClassify.enabled(false, heartbeatFresh = true))
    check("scope fallback heartbeat when db unknown",
        ScopeClassify.enabled(null, heartbeatFresh = true) &&
            !ScopeClassify.enabled(null, heartbeatFresh = false))
    check("restart list only checked",
        ScopeClassify.restartList(
            setOf("com.xiaomi.bluetooth", "com.mi.earphone", "com.other.app"),
            HookApps.PACKAGES,
        ) == listOf("com.mi.earphone", "com.xiaomi.bluetooth"))
    check("restart list none checked empty",
        ScopeClassify.restartList(emptySet(), HookApps.PACKAGES).isEmpty())
    check("restart list db unreadable falls back mandatory four",
        ScopeClassify.restartList(null, HookApps.PACKAGES) ==
            Targets.PACKAGES.sorted() && HookApps.PACKAGES.size == 6)

    // ---- 作用域库 root 输出解析（v2.11）：sqlite 直查/base64 回传/库不存在 ----
    val scopeSqlite = ScopeDbParse.parse(
        "MCF_PATH=/data/adb/lspd/config/modules_config.db\nMCF_MODE=sqlite\n" +
            "MCF_PKG=com.xiaomi.bluetooth\nMCF_PKG=com.mi.earphone\nMCF_PKG=com.android.settings\n",
    )
    check("scope db sqlite parse",
        scopeSqlite.checked == setOf("com.xiaomi.bluetooth", "com.mi.earphone", "com.android.settings") &&
            scopeSqlite.reason.startsWith("ok-sqlite"))
    check("scope db sqlite empty is valid conclusion",
        ScopeDbParse.parse("MCF_PATH=/x.db\nMCF_MODE=sqlite\n").checked == emptySet<String>())
    val scopeB64 = ScopeDbParse.parse(
        "MCF_PATH=/x.db\nMCF_ERR=sqlite:Error: no such table: scope\nMCF_MODE=base64\nMCF_DB64=QUJD\nMCF_WAL64=REVG\n",
    )
    check("scope db base64 parse keeps wal and sqlite err",
        scopeB64.checked == null && scopeB64.db64 == "QUJD" && scopeB64.wal64 == "REVG" &&
            scopeB64.reason.contains("no such table"))
    check("scope db not found reason",
        ScopeDbParse.parse("MCF_MODE=nopath\nMCF_ERR=ls: /data/adb/lspd/config: No such file\n")
            .reason.startsWith("db-not-found"))
    check("scope db no marker reason",
        ScopeDbParse.parse("su: permission denied").reason.startsWith("no-marker"))

    // ---- 作用域库查询自适应 schema（v2.14）：用户 LSPosed 2.x 无 enabled 列 ----
    val pkg = "io.github.wang2035.miconnectfilter"
    val builtNoEnabled = ScopeDbQuery.build(pkg,
        listOf("mid", "module_pkg_name", "apk_path"),
        listOf("mid", "app_pkg_name", "user_id"))
    check("scope query without enabled col omits condition",
        builtNoEnabled != null && builtNoEnabled.enabledCol == null &&
            builtNoEnabled.sql == "SELECT scope.\"app_pkg_name\" FROM scope INNER JOIN modules " +
            "ON scope.\"mid\" = modules.\"mid\" WHERE modules.\"module_pkg_name\" = '$pkg'")
    val builtEnabled = ScopeDbQuery.build(pkg,
        listOf("mid", "module_pkg_name", "enabled"),
        listOf("mid", "app_pkg_name", "user_id"))
    check("scope query with enabled col adds condition",
        builtEnabled != null && builtEnabled.enabledCol == "enabled" &&
            builtEnabled.sql.endsWith("AND modules.\"enabled\" = 1"))
    val builtAlt = ScopeDbQuery.build(pkg,
        listOf("id", "package_name", "is_enabled"),
        listOf("module_id", "package_name"))
    check("scope query alt column names",
        builtAlt != null && builtAlt.enabledCol == "is_enabled" &&
            builtAlt.sql.contains("scope.\"module_id\" = modules.\"id\"") &&
            builtAlt.sql.contains("modules.\"package_name\" = '$pkg'"))
    // v2.16 真机 schema：scope 自带 module_pkg_name、无 mid，不 JOIN 直查
    val builtReal = ScopeDbQuery.build(pkg,
        listOf("module_pkg_name", "apk_path"),
        listOf("module_pkg_name", "app_pkg_name", "user_id"))
    check("scope query real schema direct no join",
        builtReal != null && builtReal.enabledCol == null &&
            builtReal.sql == "SELECT \"app_pkg_name\" FROM scope " +
            "WHERE \"module_pkg_name\" = '$pkg'")
    val builtRealEnabled = ScopeDbQuery.build(pkg,
        listOf("module_pkg_name", "apk_path", "enabled"),
        listOf("module_pkg_name", "app_pkg_name", "user_id"))
    check("scope query real schema with enabled joins on pkg",
        builtRealEnabled != null && builtRealEnabled.enabledCol == "enabled" &&
            builtRealEnabled.sql.contains(
                "ON scope.\"module_pkg_name\" = modules.\"module_pkg_name\"") &&
            builtRealEnabled.sql.endsWith("AND modules.\"enabled\" = 1"))
    check("scope query unknown schema returns null",
        ScopeDbQuery.build(pkg, listOf("foo"), listOf("bar")) == null &&
            ScopeDbQuery.build(pkg, emptyList(), emptyList()) == null)
    val probeParsed = ScopeDbQuery.parseProbe(
        "MCF_PATH=/data/adb/lspd/config/modules_config.db\nMCF_HAS_SQLITE=1\n" +
            "MCF_MCOL=mid\nMCF_MCOL=module_pkg_name\nMCF_SCOL=mid\nMCF_SCOL=app_pkg_name\n")
    check("scope probe parse cols",
        probeParsed.path == "/data/adb/lspd/config/modules_config.db" &&
            probeParsed.hasSqlite && !probeParsed.noPath &&
            probeParsed.modulesCols == listOf("mid", "module_pkg_name") &&
            probeParsed.scopeCols == listOf("mid", "app_pkg_name"))
    check("scope probe nopath",
        ScopeDbQuery.parseProbe("MCF_MODE=nopath\nMCF_ERR=ls fail\n").noPath)

    // ---- 权威连接态（v2.14）：右耳连着左盒断，各进程误判全断联 ----
    val nowT = 1_800_000_000_000L
    val authPartial = ConnState(left = -1, right = 100, box = -1, tsMs = nowT - 10_000)
    val (mergedPartial, srcPartial) = ConnAuthority.mergeSix(
        listOf(-1, -1, -1, 0, 0, 0), authPartial, nowT)
    check("auth partial merges real right slot",
        mergedPartial == listOf(-1, -1, 100, 0, 0, 0) && srcPartial == "auth-partial")
    check("auth partial overrides stale metadata",
        ConnAuthority.mergeSix(listOf(100, 95, 100, 0, 0, 0), authPartial, nowT).first ==
            listOf(-1, -1, 100, 0, 0, 0))
    // v2.27 开盖刷新：本地真实槽优先（详情文本/融合 power 先变真实、
    // 权威态滞后仍部分连接时不压回 -1）；本地无效槽仍用权威值
    val (mergedLocalReal, srcLocalReal) = ConnAuthority.mergeSix(
        listOf(95, 100, 100, 0, 1, 0), authPartial, nowT, localRealWins = true)
    check("auth partial local real wins lid open",
        mergedLocalReal == listOf(95, 100, 100, 0, 1, 0) &&
            srcLocalReal == "auth-partial+local-real")
    check("auth partial local invalid uses auth",
        ConnAuthority.mergeSix(listOf(-1, -1, -1, 0, 0, 0), authPartial, nowT,
            localRealWins = true).first == listOf(-1, -1, 100, 0, 0, 0))
    // 开盖后本地全真实 + 权威滞后部分：详情判定不补不标（真实让位）
    check("settings detail lid open local real untouched",
        SettingsBattery.detailTexts(
            mergedLocalReal, Triple(100, 100, 100), whitelisted = true,
            batterySync = true, connected = true, batteryKeep = false,
            localSix = listOf(95, 100, 100, 0, 1, 0)).first == null)
    // 右耳连左盒断 + keep 关：详情页补左/盒、右真实不标断
    val (textsPartial, _) = SettingsBattery.detailTexts(
        mergedPartial, Triple(100, 100, 100), whitelisted = true, batterySync = true,
        connected = ConnAuthority.connected(authPartial, nowT, false).first,
        batteryKeep = false)
    check("settings detail partial auth keep off fills missing slots",
        textsPartial == listOf("100%断", null, "100%断"))
    // 真全断联 + keep 关：不补；keep 开：补
    val authNone = ConnState(-1, -1, -1, nowT - 10_000)
    val (mergedNone, srcNone) = ConnAuthority.mergeSix(
        listOf(100, 95, 100, 0, 0, 0), authNone, nowT)
    check("auth none forces all invalid",
        mergedNone == listOf(-1, -1, -1, 0, 0, 0) && srcNone == "auth-none" &&
            ConnAuthority.connected(authNone, nowT, true).first == false)
    check("settings detail full disconnect auth keep off no fill",
        SettingsBattery.detailTexts(mergedNone, Triple(100, 100, 100),
            whitelisted = true, batterySync = true,
            connected = false, batteryKeep = false).first == null)
    check("settings detail full disconnect auth keep on fills",
        SettingsBattery.detailTexts(mergedNone, Triple(100, 100, 100),
            whitelisted = true, batterySync = true,
            connected = false, batteryKeep = true).first ==
            listOf("100%断", "100%断", "100%断"))
    // v2.34 关盖跃迁：本地全真实→部分连接是关盖证据，权威滞后
    // 全真实不许定格；开盖方向（部分→全真实）与全断联不触发
    check("local close transition lid close",
        ConnAuthority.localRealMask(listOf(-1, 100, -1, 0, 0, 0)) == 0b010 &&
            ConnAuthority.localCloseTransition(0b111, 0b010) &&
            ConnAuthority.localCloseTransition(0b111, 0b110))
    check("local close transition not lid open or full disconnect",
        !ConnAuthority.localCloseTransition(0b010, 0b111) &&
            !ConnAuthority.localCloseTransition(0b111, 0) &&
            !ConnAuthority.localCloseTransition(null, 0b010) &&
            !ConnAuthority.localCloseTransition(0b111, 0b111))
    // 过期回退本地判定
    val authStale = ConnState(-1, 100, -1, nowT - ConnAuthority.MAX_AGE_MS - 1)
    val (mergedStale, srcStale) = ConnAuthority.mergeSix(
        listOf(-1, -1, -1, 0, 0, 0), authStale, nowT)
    check("auth stale falls back local",
        mergedStale == listOf(-1, -1, -1, 0, 0, 0) && srcStale == "stale" &&
            ConnAuthority.connected(authStale, nowT, false) == (false to "stale") &&
            ConnAuthority.connected(null, nowT, true) == (true to "local"))
    // conn3 文本往返 + 按时间戳合并
    val connMap = FilterConfig.parseConn3Map(
        "00BB431CF9EC:-1,100,-1,$nowT;A090B5DB480D:100,80,100,${nowT - 1000};bad:1,2,3")
    check("conn3 parse render roundtrip",
        connMap.size == 2 &&
            FilterConfig.parseConn3Map(FilterConfig.renderConn3Map(connMap)) == connMap)
    check("conn3 merge newer wins",
        FilterConfig.mergeConn3(
            mapOf("00BB431CF9EC" to "-1,100,-1,${System.currentTimeMillis()}"),
            mapOf("00BB431CF9EC" to "-1,-1,-1,${System.currentTimeMillis() - 5000}"),
        )["00BB431CF9EC"]?.startsWith("-1,100,-1,") == true)

    // ---- keep 开关四处一致（v2.11 审计）：全断联 keep 关各处不补/不拦，
    //      keep 开各处保留；部分连接缺位不受 keep 影响 ----
    check("keep gate notify veto needs sync and keep",
        BatteryKeepGate.vetoCacheClear(true, true) && BatteryKeepGate.vetoNotifyCancel(true, true) &&
            !BatteryKeepGate.vetoCacheClear(true, false) && !BatteryKeepGate.vetoNotifyCancel(true, false) &&
            !BatteryKeepGate.vetoCacheClear(false, true) && BatteryKeepGate.fillPartialCard(true) &&
            !BatteryKeepGate.fillPartialCard(false))
    check("settings detail full disconnect keep on texts (A090 case)",
        SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = true).first == listOf("100%断", "90%断", "80%断"))
    // v2.12 最终语义：keep 关全断联四处都不显示，keep 开四处都显示
    check("four displays full disconnect keep off none fill",
        FusionBatteryFill.fill(listOf(-1, -1, -1, 0, 0, 0), kept3, true, true, false,
            batteryKeep = false) == null &&
            SettingsBattery.detailTexts(listOf(-1, -1, -1, 0, 0, 0), kept,
                whitelisted = true, batterySync = true, connected = false,
                batteryKeep = false).first == null &&
            !BatteryKeepGate.vetoCacheClear(true, false) &&
            !BatteryKeepGate.vetoNotifyCancel(true, false))

    // ---- 设置连接态裁决（v2.11 真机纠正）：Cached isConnected 报假 true ----
    check("settings conn framework false beats cached true",
        SettingsBattery.resolveConnected(false, true) == false)
    check("settings conn framework true beats cached false",
        SettingsBattery.resolveConnected(true, false) == true)
    check("settings conn cached true alone unknown",
        SettingsBattery.resolveConnected(null, true) == null)
    check("settings conn cached false fallback",
        SettingsBattery.resolveConnected(null, false) == false)
    // 断联 + 字段旧值但文本「-」：六元表全 -1 走保住值补
    check("settings detail disconnected stale fields fills kept",
        SettingsBattery.detailTexts(
            SettingsBattery.sixFromDetail(100, 100, 95, "-", "-", "-"), kept,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = true).first == listOf("100%断", "90%断", "80%断"))
    check("settings detail disconnected stale fields keep off no fill",
        SettingsBattery.detailTexts(
            SettingsBattery.sixFromDetail(100, 100, 95, "-", "-", "-"), kept,
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = false).first == null)
    // 连接 + 真实值齐全：不补不碰
    check("settings detail connected real values untouched",
        SettingsBattery.detailTexts(
            SettingsBattery.sixFromDetail(100, 90, 80, "100%", "90%", "80%"), kept,
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = true).first == null)
    // 部分连接缺位（左真实、右/盒断开）：逐槽补并标断
    check("settings detail partial connected fills missing slots",
        SettingsBattery.detailTexts(
            SettingsBattery.sixFromDetail(70, 255, 255, "70%", "-", "-"), kept,
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false).first == listOf(null, "90%断", "80%断"))
    // 状态未知 + 全无效：不补（防误标）
    check("settings detail unknown conn no fill",
        SettingsBattery.detailTexts(
            SettingsBattery.sixFromDetail(100, 100, 95, "-", "-", "-"), kept,
            whitelisted = true, batterySync = true, connected = null,
            batteryKeep = true).first == null)

    // v2.21 视图树遍历：深层嵌套逐层下钻（真机 census 只数根的回归）
    run {
        // decor -> Linear -> content -> Constraint -> 列 -> 数值/标签
        val tree = mapOf(
            "decor" to listOf("linear"),
            "linear" to listOf("content"),
            "content" to listOf("constraint"),
            "constraint" to listOf("colL", "colR", "colB"),
            "colL" to listOf("valL", "labL"),
            "colR" to listOf("valR", "labR"),
            "colB" to listOf("valB", "labB"),
        )
        val nodes = ViewTreeWalk.preorder("decor") { tree[it].orEmpty() }
        check("viewtree deep nesting preorder all nodes",
            nodes.map { it.first } == listOf(
                "decor", "linear", "content", "constraint",
                "colL", "valL", "labL", "colR", "valR", "labR",
                "colB", "valB", "labB"))
        check("viewtree deep nesting parents",
            nodes.first { it.first == "valL" }.second == "colL" &&
                nodes.first { it.first == "decor" }.second == null)
        // 单节点 children 抛异常只跳过其子树，不中断整棵树
        val broken = ViewTreeWalk.preorder("root") { n ->
            when (n) {
                "root" -> listOf("bad", "good")
                "bad" -> throw RuntimeException("boom")
                "good" -> listOf("leaf")
                else -> emptyList()
            }
        }
        check("viewtree child exception does not abort",
            broken.map { it.first } == listOf("root", "bad", "good", "leaf"))
        // 节点上限防环
        val capped = ViewTreeWalk.preorder("x", maxNodes = 5) { listOf(it + "x") }
        check("viewtree max nodes cap", capped.size == 5)
    }

    // ---- v2.22 seen 会话门控：本轮没见过真实值的部位不补旧值 ----
    run {
        val kept = Triple(90, 95, 80) // 左,右,盒
        // 单耳（右）连、盒与左未见：不补盒/左，整体无补值
        val single = FusionBatteryFill.fill(
            listOf(-1, -1, 95, 0, 0, 0), kept, true, true,
            connected = true, batteryKeep = true,
            seenMask = FusionBatteryFill.SLOT_RIGHT,
        )
        check("seen single ear unseen box/left not filled", single == null)
        // 双耳连、盒未见（关盖太快）：左断开后补左，盒不补
        val earsOnly = FusionBatteryFill.fill(
            listOf(-1, -1, 95, 0, 0, 0), kept, true, true,
            connected = true, batteryKeep = true,
            seenMask = FusionBatteryFill.SLOT_LEFT or FusionBatteryFill.SLOT_RIGHT,
        )
        check("seen ears only fills dropped left not box",
            earsOnly != null && earsOnly.filledMask == FusionBatteryFill.SLOT_LEFT &&
                earsOnly.values[1] == 90 && earsOnly.values[0] == -1)
        // 盒见过后断开：补盒
        val boxSeen = FusionBatteryFill.fill(
            listOf(-1, 90, 95, 0, 0, 0), kept, true, true,
            connected = true, batteryKeep = true, seenMask = 0b111,
        )
        check("seen box seen then dropped fills box",
            boxSeen != null && boxSeen.filledMask == FusionBatteryFill.SLOT_BOX &&
                boxSeen.values[0] == 80)
        // 全断联 keep 开、各部位都见过：照显
        val fullKeep = FusionBatteryFill.fill(
            listOf(-1, -1, -1, 0, 0, 0), kept, true, true,
            connected = false, batteryKeep = true, seenMask = 0b111,
        )
        check("seen full disconnect keep on fills all",
            fullKeep != null && fullKeep.filledMask == 0b111)
        // 全断联但本轮只见过右耳：只显右耳
        val fullSingle = FusionBatteryFill.fill(
            listOf(-1, -1, -1, 0, 0, 0), kept, true, true,
            connected = false, batteryKeep = true,
            seenMask = FusionBatteryFill.SLOT_RIGHT,
        )
        check("seen full disconnect single seen fills right only",
            fullSingle != null &&
                fullSingle.filledMask == FusionBatteryFill.SLOT_RIGHT)
        // 设置详情同门控
        val (texts, _) = SettingsBattery.detailTexts(
            listOf(-1, -1, 95, 0, 0, 0), kept, true, true,
            connected = true, batteryKeep = true,
            seenMask = FusionBatteryFill.SLOT_RIGHT,
        )
        check("seen settings detail unseen not filled", texts == null)
        // v2.26 开盖刷新：权威态全真实、本地文本停在「-」→ 写真实值不标断
        check("settings detail auth real refresh after lid reopen",
            SettingsBattery.detailTexts(
                listOf(80, 100, 95, 0, 0, 0), kept, true, true,
                connected = true, batteryKeep = false,
                localSix = listOf(-1, -1, 95, 0, 0, 0),
            ).first == listOf("100%", null, "80%"))
        // 本地已是真实值：不碰
        check("settings detail auth real local already real untouched",
            SettingsBattery.detailTexts(
                listOf(80, 100, 95, 0, 0, 0), kept, true, true,
                connected = true, batteryKeep = false,
                localSix = listOf(80, 100, 95, 0, 0, 0),
            ).first == null)
        // 部分真实+部分补：真实槽刷新、断开槽标断
        check("settings detail auth real plus fill mixed",
            SettingsBattery.detailTexts(
                listOf(-1, 100, 95, 0, 0, 0), kept, true, true,
                connected = true, batteryKeep = false,
                localSix = listOf(-1, -1, 95, 0, 0, 0),
            ).first == listOf("100%", null, "80%断"))
        // 会话累积：全断联→单耳连重置；连接中累积；全断联保留
        val prevNone = ConnState(-1, -1, -1, 1000, seenMask = 0b111)
        check("seen session reset on connect after full disconnect",
            ConnAuthority.nextSeen(prevNone, FusionBatteryFill.SLOT_RIGHT) ==
                FusionBatteryFill.SLOT_RIGHT)
        val prevRight = ConnState(-1, 95, -1, 2000,
            seenMask = FusionBatteryFill.SLOT_RIGHT)
        check("seen session accumulates box when it appears",
            ConnAuthority.nextSeen(prevRight, 0b111) == 0b111)
        check("seen session kept on full disconnect",
            ConnAuthority.nextSeen(prevRight, 0) ==
                FusionBatteryFill.SLOT_RIGHT)
        check("seen session first connect no prev",
            ConnAuthority.nextSeen(null, FusionBatteryFill.SLOT_LEFT) ==
                FusionBatteryFill.SLOT_LEFT)
        // v2.33：进程重启后缓存 prev（seen=7、ts 早于进程启动）不继承，
        // 单耳连接 seen 只认当前真实槽；同进程内 prev 照常累积
        val prevCached = ConnState(100, 100, 100, 1000, seenMask = 0b111)
        check("seen cached prev before process start resets",
            ConnAuthority.nextSeen(prevCached, FusionBatteryFill.SLOT_RIGHT,
                sessionStartMs = 2000) == FusionBatteryFill.SLOT_RIGHT)
        check("seen prev after process start accumulates",
            ConnAuthority.nextSeen(prevCached, FusionBatteryFill.SLOT_RIGHT,
                sessionStartMs = 500) == 0b111)
        check("seen full disconnect after restart keeps prev seen for keep",
            ConnAuthority.nextSeen(prevCached, 0, sessionStartMs = 2000) == 0b111)
        // conn3 格式：5 段往返、4 段旧格式默认全见过
        val st = FilterConfig.parseConnState("-1,95,-1,12345,4")
        check("seen conn3 parse 5 fields",
            st != null && st.seenMask == 4 && st.right == 95)
        check("seen conn3 render roundtrip",
            st != null && FilterConfig.parseConnState(
                FilterConfig.renderConnState(st))?.copy(chargeKnown = false) == st)
        val old = FilterConfig.parseConnState("-1,95,-1,12345")
        check("seen conn3 old format defaults all seen",
            old != null && old.seenMask == 0b111)
        // v2.25 seen 与新鲜度解耦：过期权威态仍门控，无记录才不门控
        val nowS = System.currentTimeMillis()
        check("seen stale auth still gates",
            ConnAuthority.seenMask(
                ConnState(-1, 95, -1, nowS - ConnAuthority.MAX_AGE_MS - 1, 4),
                nowS) == 4)
        check("seen no state does not gate",
            ConnAuthority.seenMask(null, nowS) == 0b111)
        check("seen fresh auth gates",
            ConnAuthority.seenMask(ConnState(-1, 95, -1, nowS, 4), nowS) == 4)
    }

    // --- v2.25 全面检查修复 ---
    // conn3 入闸门：窗口内排队只留最新、与 triple 同批 drain、不插队
    val gate3 = BatteryBcGate(5_000L)
    check("gate3 conn first sends", gate3.offerConn("AA", "-1,95,-1,1000,4", 1_000L) != null)
    check("gate3 conn queues in window", gate3.offerConn("AA", "-1,94,-1,2000,4", 2_000L) == null)
    check("gate3 conn queue keeps latest", gate3.offerConn("AA", "-1,93,-1,3000,4", 3_000L) == null)
    check("gate3 triple behind conn queues", gate3.offerTriple("AA", "90,93,80", 9_000L) == null)
    val d3 = gate3.drain(9_000L)
    check("gate3 drain conn+triple merged",
        d3.size == 1 && d3[0].conn == "-1,93,-1,3000,4" && d3[0].csv == "90,93,80")
    // conn3 风暴模拟：1 秒 10000 次只立即发 1 次
    val storm3 = BatteryBcGate(5_000L)
    var imm3 = 0
    for (i in 0 until 10_000) {
        if (storm3.offerConn("AA", "-1,$i,-1,${1000 + i},4", 1_000L + i % 1_000) != null) imm3++
    }
    check("gate3 conn storm capped", imm3 == 1 && storm3.drain(6_000L).size == 1)
    // 同步签名剔除时间戳：只差时间戳签名相同，槽位/seen 变签名不同
    val sigA = FilterConfig.conn3Sig(mapOf("A090B5DB480D" to "-1,95,-1,1000,4"))
    val sigB = FilterConfig.conn3Sig(mapOf("A090B5DB480D" to "-1,95,-1,999999,4"))
    val sigC = FilterConfig.conn3Sig(mapOf("A090B5DB480D" to "-1,94,-1,1000,4"))
    val sigD = FilterConfig.conn3Sig(mapOf("A090B5DB480D" to "-1,95,-1,1000,7"))
    check("conn3 sig ignores ts", sigA == sigB)
    check("conn3 sig slot change differs", sigA != sigC)
    check("conn3 sig seen change differs", sigA != sigD)
    // v2.30 充电掩码：6 段往返、旧格式默认 0、签名认充电变化
    val stC = FilterConfig.parseConnState("100,100,95,12345,7,4")
    check("charge conn3 parse 6 fields",
        stC != null && stC.chargeMask == 4 && stC.seenMask == 7)
    check("charge conn3 render roundtrip",
        stC != null && FilterConfig.parseConnState(
            FilterConfig.renderConnState(stC)) == stC)
    check("charge conn3 old format defaults zero",
        FilterConfig.parseConnState("-1,95,-1,12345,4")?.chargeMask == 0)
    check("conn3 sig charge change differs",
        FilterConfig.conn3Sig(mapOf("A090B5DB480D" to "-1,95,-1,1000,4,4")) != sigA)
    // 开盖权威全真实+右耳充电、本地全无效充电位 0：合并带回充电位
    val authCharge = ConnState(100, 100, 95, nowT - 1_000, 0b111, chargeMask = 0b100)
    check("charge merge auth real carries charging",
        ConnAuthority.mergeSix(listOf(-1, -1, -1, 0, 0, 0), authCharge, nowT).first ==
            listOf(95, 100, 100, 0, 0, 1))
    // 权威断开槽不伪造充电、本地残留充电位清掉
    val authPartCharge = ConnState(-1, 100, -1, nowT - 1_000, 0b111, chargeMask = 0b100)
    check("charge merge disconnected slot zero",
        ConnAuthority.mergeSix(listOf(95, 100, 100, 1, 1, 0), authPartCharge, nowT).first ==
            listOf(-1, -1, 100, 0, 0, 1))
    // localRealWins 本地真实槽保留本地充电位
    check("charge merge local real keeps local charging",
        ConnAuthority.mergeSix(listOf(95, 100, 100, 0, 1, 0), authPartCharge, nowT,
            localRealWins = true).first == listOf(95, 100, 100, 0, 1, 1))
    // v2.35 卡帖源充电未知保留上一掩码（diag_12：缓存写入 228 左充
    // mask=2，卡帖 100,100,100 抹 bit7 上报 0 覆盖，下发恒 0）
    val prevCharge = ConnState(100, 100, 100, nowT - 1_000, 0b111, chargeMask = 0b010)
    check("charge unknown source keeps prev mask",
        ConnAuthority.nextChargeMask(prevCharge, 0b111, 0, chargeKnown = false) == 0b010)
    check("charge unknown source clears disconnected slot",
        ConnAuthority.nextChargeMask(prevCharge, 0b100, 0, chargeKnown = false) == 0)
    check("charge known source overrides prev mask",
        ConnAuthority.nextChargeMask(prevCharge, 0b111, 0, chargeKnown = true) == 0 &&
            ConnAuthority.nextChargeMask(prevCharge, 0b111, 0b101, chargeKnown = true) == 0b101)
    check("charge unknown no prev zero",
        ConnAuthority.nextChargeMask(null, 0b111, 0, chargeKnown = false) == 0)
    // 合并真实槽充电取或：权威掩码被擦 0、本地真实槽充电不抹；
    // 本地无效槽残留充电位不复活（上一条 old format 用例覆盖）
    val authChargeErased = ConnState(100, 100, 95, nowT - 1_000, 0b111, chargeMask = 0)
    check("charge merge local real charging survives erased auth mask",
        ConnAuthority.mergeSix(listOf(95, 100, 100, 0, 1, 0), authChargeErased, nowT).first ==
            listOf(95, 100, 100, 0, 1, 0))
    // 诊断节流：全局最小间隔挡原因乒乓，同原因 60 秒，force 绕同原因不绕全局
    val dg = DiagGate(minIntervalMs = 2_000L, sameReasonMs = 60_000L)
    check("diag first sends", dg.offer("a", 0L))
    check("diag pingpong blocked by global min", !dg.offer("b", 500L))
    check("diag after global min sends", dg.offer("b", 2_000L))
    check("diag same reason 60s blocked", !dg.offer("b", 10_000L))
    check("diag force bypass same reason", dg.offer("b", 12_000L, force = true))
    check("diag force still global min", !dg.offer("c", 12_500L, force = true))
    // 同步合并：运行中请求合并、force 取或、结束补跑一轮后停机
    val sc = SyncCoalescer()
    check("coalescer first starts", sc.offer(false))
    check("coalescer concurrent merged", !sc.offer(true) && !sc.offer(false))
    check("coalescer force not yet taken", !sc.takeForce())
    check("coalescer finish reruns once", sc.finish())
    check("coalescer merged force kept", sc.takeForce())
    check("coalescer finish stops", !sc.finish())
    check("coalescer restart after stop", sc.offer(true) && sc.takeForce() && !sc.finish())
    // 帧包预算：采样差一档修正、淘汰到预算内、聚合淘汰保 keep
    check("sample 4095 to 2048", BgBudget.sampleSize(4095, 2048) == 2)
    check("sample 2048 stays", BgBudget.sampleSize(2048, 2048) == 1)
    check("sample 5759 to 2880", BgBudget.sampleSize(5759, 2880) == 2)
    check("sample huge", BgBudget.sampleSize(20000, 2048) == 16)
    check("evict three big frames to budget",
        BgBudget.evictCount(listOf(12_000_000L, 12_000_000L, 12_000_000L), 30_000_000L) == 1)
    check("evict keeps newest one",
        BgBudget.evictCount(listOf(40_000_000L, 40_000_000L), 30_000_000L) == 1)
    check("evict under budget none",
        BgBudget.evictCount(listOf(1_000_000L, 2_000_000L), 30_000_000L) == 0)
    check("evictKeys aggregate keeps new",
        BgBudget.evictKeys(linkedMapOf("a" to 100L, "b" to 100L, "c" to 100L), 150L, "c") == listOf("a", "b"))
    check("evictKeys under cap none",
        BgBudget.evictKeys(linkedMapOf("a" to 10L), 150L, "a").isEmpty())
    // v2.32 播放优先预算：2 张背景一播一闲，播放的不再被均分砍半
    check("budget playing gets bulk with idle prewarmed",
        BgBudget.instanceBudgetPx(2, 1, selfPlaying = true) == 27_000_000L)
    check("budget idle shrinks while other plays",
        BgBudget.instanceBudgetPx(2, 1, selfPlaying = false) == 3_000_000L)
    check("budget none playing splits evenly",
        BgBudget.instanceBudgetPx(2, 0, selfPlaying = false) == 15_000_000L)
    check("budget single playing full",
        BgBudget.instanceBudgetPx(1, 1, selfPlaying = true) == 30_000_000L)
    check("budget playing floor with many idle",
        BgBudget.instanceBudgetPx(6, 1, selfPlaying = true) == 21_000_000L)
    check("budget total cap many idle",
        BgBudget.instanceBudgetPx(10, 1, true) + 9 * BgBudget.instanceBudgetPx(10, 1, false) <= 30_000_000L)
    check("budget two playing split pool",
        BgBudget.instanceBudgetPx(2, 2, true) == 15_000_000L)
    check("budget two playing two idle total cap",
        2 * BgBudget.instanceBudgetPx(4, 2, true) + 2 * BgBudget.instanceBudgetPx(4, 2, false) <= 30_000_000L)

    // v2.28 标记区分：自己写过的纯百分比被读回当真实（合并全真实）
    // 但权威态该槽断开时，必须重新标「断」，真实槽不标
    check("detail suspect own-text remark",
        SettingsBattery.detailTexts(listOf(95, 100, 100, 0, 0, 0), Triple(100, 100, 95),
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false, seenMask = 0b111,
            localSix = listOf(95, 100, 100, 0, 0, 0),
            authRealMask = 0b011).first == listOf(null, "100%断", null))
    check("detail auth full plain refresh only auth slots",
        SettingsBattery.detailTexts(listOf(95, 100, 100, 0, 0, 0), Triple(100, 100, 95),
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false, seenMask = 0b111,
            localSix = listOf(-1, -1, -1, 0, 0, 0),
            authRealMask = 0b111).first == listOf("100%", "100%", "95%"))
    check("detail suspect unseen dash",
        SettingsBattery.detailTexts(listOf(95, 100, 100, 0, 0, 0), Triple(100, 100, 95),
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false, seenMask = 0b011,
            localSix = listOf(95, 100, 100, 0, 0, 0),
            authRealMask = 0b011).first == listOf(null, "-", null))
    check("sanitize filled local drops own fill",
        FusionBatteryFill.sanitizeFilledLocal(
            listOf(95, 100, 100, 0, 1, 0), listOf(95, 100, 100, 0, 0, 0), 0b100) ==
            listOf(95, 100, -1, 0, 1, 0))
    check("sanitize filled local keeps different value",
        FusionBatteryFill.sanitizeFilledLocal(
            listOf(95, 100, 90, 0, 0, 0), listOf(95, 100, 100, 0, 0, 0), 0b100) ==
            listOf(95, 100, 90, 0, 0, 0))

    // ---- v2.31 全面检查 ----
    check("fill all-disconnected keep off partial residual no fill",
        FusionBatteryFill.fill(listOf(-1, 100, -1, 0, 0, 0), Triple(100, 100, 95),
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = false) == null)
    check("fill all-disconnected keep on partial residual fills",
        FusionBatteryFill.fill(listOf(-1, 100, -1, 0, 0, 0), Triple(100, 100, 95),
            whitelisted = true, batterySync = true, connected = false,
            batteryKeep = true)?.filledMask == 0b101)
    check("sanitize stale sub kept",
        FusionBatteryFill.sanitizeFilledLocal(
            listOf(95, 100, 100, 0, 0, 0), listOf(95, 100, 100, 0, 0, 0), 0b100,
            subAgeMs = 60_000L) == listOf(95, 100, 100, 0, 0, 0))
    val nowT31 = System.currentTimeMillis()
    check("conn future ts not fresh",
        !ConnAuthority.fresh(ConnState(100, 100, 95, nowT31 + 3_600_000L), nowT31) &&
            ConnAuthority.fresh(ConnState(100, 100, 95, nowT31), nowT31))
    check("conn old format charge unknown keeps local charge",
        ConnAuthority.mergeSix(listOf(-1, -1, -1, 1, 0, 0),
            FilterConfig.parseConnState("100,100,95,$nowT31"), nowT31).first[3] == 1 &&
            ConnAuthority.mergeSix(listOf(-1, -1, -1, 1, 0, 0),
                FilterConfig.parseConnState("100,100,95,$nowT31,7,0"), nowT31).first[3] == 0)
    check("conn 7 segments accepted seen includes real",
        FilterConfig.parseConnState("100,-1,-1,$nowT31,0,0,99")?.seenMask == 0b010)
    check("battery3 wrap rejected",
        FilterConfig.parseBattery3Map("AABBCC112233:356,100,95").isEmpty() &&
            FilterConfig.parseBattery3Map("AABBCC112233:228,100,95")
                ["AABBCC112233"] == "100,100,95")
    check("detail no kept still real refresh",
        SettingsBattery.detailTexts(listOf(95, 100, 100, 0, 0, 0), null,
            whitelisted = true, batterySync = true, connected = true,
            batteryKeep = false, seenMask = 0b111,
            localSix = listOf(-1, -1, -1, 0, 0, 0),
            authRealMask = 0b111).first == listOf("100%", "100%", "95%"))
    check("locate labels short parents no crash value range",
        SettingsBattery.locateByLabels(
            listOf("左", "999%", "x", "x", "右", "90%", "充电盒", "95%"),
            listOf(1, 1, 2)) == listOf(null, 5, 7))

    println(if (failures == 0) "ALL TESTS PASSED" else "$failures FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
