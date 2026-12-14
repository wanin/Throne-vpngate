package io.nekohasekai.sagernet.ui.vpngate

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.test.TestEngine
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.config.ExitThrough
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The VPN Gate node list of Routing Settings › Exit: fetched through the running proxy (the mixed inbound), parsed
 * into OpenVPN outbounds and kept in [VpnGateStore]'s own file, so the list is a union of every refresh without
 * occupying a group or any profile row.
 */
object VpnGateFetcher {

    const val GROUP_NAME = "VPN Gate"

    /**
     * Live CSV sources in the same format. The site's own endpoint is preferred: when it answers, the list is the
     * official view ∪ the GeorgeXie mirror. When the official endpoint is unreachable, the wanin mirror stands in for
     * it, so the list falls back to the wanin mirror ∪ the GeorgeXie mirror. The GeorgeXie mirror is always merged;
     * one blocked source never empties the list.
     */
    private const val OFFICIAL_URL = "https://www.vpngate.net/api/iphone/"
    private const val GX_MIRROR_URL =
        "https://raw.githubusercontent.com/GeorgeXie2333/vpngate-list-mirror/main/data/vpngate.csv"
    private const val WANIN_MIRROR_URL = "https://wanin.github.io/aimili-vpngate/vpngate.csv"

    /**
     * Shipped copy of the same CSV, used when no live source can be reached. The site answers an unlisted egress IP
     * (some datacenter ranges) with an empty form page instead of the list, so a refresh would otherwise leave the
     * user without any node at all.
     */
    private const val SEED_ASSET = "vpngate_seed.csv"

    /** Where the front node this list came through is kept, to notice a switch. */
    private const val PREFS = "vpngate"
    private const val KEY_FRONT = "front_profile"
    private const val KEY_SOURCES = "list_sources"
    const val KEY_AUTO = "auto_lowest"
    private const val KEY_LEGACY_CLEANED = "legacy_cleaned"
    private const val KEY_PING_SCHEME = "ping_scheme"

    /** Bumped whenever the latency numbers mean something else, so the old ones are dropped. */
    private const val PING_SCHEME = 4

    /**
     * Keeps the group readable: the rows of each country, up to this many countries in total. Wide enough that a
     * normal merged list fits whole — a node that does not answer is kept as untested instead of being cut.
     */
    private const val MAX_PER_COUNTRY = 60
    private const val MAX_TOTAL = 400

    /** Parallel probes of the latency test, and how long a single handshake may take. */
    private const val SCRATCH_NAME = "VPN Gate 探活"
    private const val PING_THREADS = 12
    private const val PING_TIMEOUT_MS = 4000

    /** Round trips per node when measuring the exit hop; the best one is the reported delay. */
    private const val RTT_SAMPLES = 2

    /** An answer faster than this cannot have travelled to another host, so it is not a measurement. */
    private const val MIN_HOP_RTT_MS = 2

    /**
     * A direct physical-link answer below this is almost certainly the local core/link answering, not a remote
     * volunteer host; it is kept as untested instead of a fake few-ms number. The core-hop probe already validates
     * the remote reset packet, so it keeps [MIN_HOP_RTT_MS].
     */
    private const val MIN_DIRECT_RTT_MS = 15

    /** One row of the CSV: the parsed profile and the ping the list measured for it. */
    class Node(@JvmField val outbound: Outbound, @JvmField val ping: Int)

    /** What a refresh brought in, for the status line. */
    class Result(
        @JvmField val added: Int,
        @JvmField val total: Int,
        /** True when no live source answered and the shipped copy was used instead. */
        @JvmField val fromBuiltin: Boolean = false,
        /** How many live sources answered. */
        @JvmField val sourceCount: Int = 0,
    )

    /**
     * Fetches the list, keeps the nodes not already in the group and appends them. [onStatus] gets progress text on
     * the calling coroutine's context (main); the network and database work runs on IO.
     */
    suspend fun refresh(onStatus: (String) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        onStatus("正在拉取 VPN Gate 列表…")
        val merged = LinkedHashMap<String, Node>()
        val answered = ArrayList<String>()
        var sourceCount = 0
        var failure: Throwable? = null

        // Primary view: the official endpoint; if it is unreachable, the wanin mirror stands in for it.
        var primaryUrl = OFFICIAL_URL
        var primary = emptyList<Node>()
        try {
            primary = parse(download(OFFICIAL_URL))
        } catch (t: Throwable) {
            failure = t
        }
        if (primary.isEmpty()) {
            primaryUrl = WANIN_MIRROR_URL
            try {
                primary = parse(download(WANIN_MIRROR_URL))
            } catch (t: Throwable) {
                failure = t
            }
        }
        if (primary.isNotEmpty()) {
            sourceCount++
            answered.add(primaryUrl)
            for (node in primary) merged.putIfAbsent(keyOf(node.outbound), node)
        }
        // The GeorgeXie mirror is always merged; the first copy of a server wins.
        try {
            val gx = parse(download(GX_MIRROR_URL))
            if (gx.isNotEmpty()) {
                sourceCount++
                answered.add(GX_MIRROR_URL)
                for (node in gx) merged.putIfAbsent(keyOf(node.outbound), node)
            }
        } catch (t: Throwable) {
            failure = t
        }
        var fromBuiltin = false
        if (merged.isEmpty()) {
            onStatus("线上列表不可用，正在载入内置列表…")
            fromBuiltin = true
            try {
                for (node in parse(readSeed())) merged.putIfAbsent(keyOf(node.outbound), node)
            } catch (t: Throwable) {
                throw IOException(
                    "VPN Gate 列表为空" +
                            (failure?.message?.let { ": $it" } ?: ""), t
                )
            }
        }
        if (merged.isEmpty()) throw IOException("VPN Gate 列表为空")
        // Every merged row is taken, deduplicated by address. The list's own ping is only used to order the import
        // (fastest first, rows with no reading last); it never decides whether a node is kept, because those numbers
        // come from a Japanese probe host and a live node there can be dead here.
        onStatus("正在整理节点列表…")
        val limited = LinkedHashMap<String, Node>()
        val perCountry = HashMap<String, Int>()
        for (node in merged.values.sortedBy { if (it.ping > 0) it.ping else Int.MAX_VALUE }) {
            val country = node.outbound.name.substringBefore(" · ")
            val counted = perCountry[country] ?: 0
            if (counted >= MAX_PER_COUNTRY) continue
            if (limited.size >= MAX_TOTAL) break
            perCountry[country] = counted + 1
            limited[keyOf(node.outbound)] = node
        }
        if (limited.isEmpty()) throw IOException("VPN Gate 列表没有可用节点")
        dropLegacyProfiles()
        // The stored list is a plain address book: a refresh only ever appends. Nodes already there are skipped by
        // address, so a second refresh brings in nothing but what is actually new.
        val signature = answered.sorted().joinToString("|")
        val prefs = SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SOURCES, signature).apply()
        val existing = VpnGateStore.all().mapTo(HashSet()) { it.key }
        val fresh = LinkedHashMap<String, Node>()
        for (node in limited.values) {
            val key = keyOf(node.outbound)
            if (key !in existing) fresh[key] = node
        }
        if (fresh.isEmpty()) {
            rememberFront()
            return@withContext Result(0, 0, fromBuiltin, sourceCount)
        }
        // Second pass on the new rows only: a real handshake. Rows that do not answer never reach the list, so it only
        // holds nodes that are reachable from the node the user is connected through.
        onStatus("正在检测新节点可用性…")
        val reachable = probe(fresh)
        // Every row is imported. A node silent at this moment is kept and reads as untested, so the list holds the
        // whole pool instead of only what this one sweep reached; the latency test fills the numbers in afterwards.
        // Their latency is only ever what this device measured: the ping the list itself carries was taken from a
        // Japanese probe host and would show up as a fake 1-3 ms.
        val imported = fresh
        val added = imported.values.map { node ->
            val openVpn = node.outbound as OpenVpn
            VpnGateStore.Entry(
                0L, keyOf(openVpn), openVpn.name, reachable[keyOf(openVpn)] ?: 0,
                openVpn.exportToJson().toCompact(),
            )
        }
        val count = VpnGateStore.add(added, replace = false)
        rememberFront()
        Result(count, fresh.size, fromBuiltin, sourceCount)
    }

    /**
     * The stored nodes are a plain address book, not a property of the front node, so switching the subscription node
     * keeps them. What follows the switch is the exit itself: with VPN Gate on, the new front is paired with the same
     * stored node right away instead of dropping the exit.
     */
    suspend fun onFrontChanged() = withContext(Dispatchers.IO) {
        val prefs = SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val front = DataStore.selectedProxy
        val last = prefs.getLong(KEY_FRONT, 0L)
        if (front == last) return@withContext
        prefs.edit().putLong(KEY_FRONT, front).apply()
        if (last == 0L) return@withContext
        if (DataStore.exitThrough != ExitThrough.VPNGATE) return@withContext
        if (VpnGateStore.isEmpty()) return@withContext
        // Automatic mode re-picks the fastest row, then the running chain is rebuilt on the new front.
        if (autoLowest()) applyAutoLowest()
        if (!VpnGateStore.valid(DataStore.vpnGateExitId)) return@withContext
        if (DataStore.serviceState.started) SagerNet.reloadService()
    }

    private fun rememberFront() {
        SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putLong(KEY_FRONT, DataStore.selectedProxy).apply()
    }

    /**
     * Drops the latencies an older build stored: the ones the list itself carried (measured from a Japanese probe
     * host, hence the 1-3 ms every node showed). Runs once per install, when the settings page reads the list.
     */
    fun ensureOwnPings() {
        val prefs = SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_PING_SCHEME, 0) >= PING_SCHEME) return
        VpnGateStore.clearPings()
        prefs.edit().putInt(KEY_PING_SCHEME, PING_SCHEME).apply()
    }

    /** When set, the exit follows the fastest measured node of the list instead of a fixed pick. */
    fun autoLowest(): Boolean = SagerNet.application
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean(KEY_AUTO, false)

    fun setAutoLowest(value: Boolean) {
        SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO, value).apply()
    }

    /** Countries 自动选择 looks at first: the closest exits to the user's own region. */
    private val AUTO_PREFERRED_COUNTRIES = listOf("日本", "韩国")

    /**
     * Automatic mode's pick: the fastest measured node of the preferred countries, and only when none of them
     * answers does it fall back to the fastest node of the whole list.
     */
    fun autoPick(nodes: List<ProxySnapshot>): ProxySnapshot? {
        val alive = nodes.filter { it.ping > 0 }
        val preferred = alive.filter { node ->
            val country = node.name.substringBefore(" · ")
            AUTO_PREFERRED_COUNTRIES.any { it == country }
        }
        if (alive.isEmpty()) return null
        return preferred.minByOrNull { it.ping } ?: alive.minByOrNull { it.ping }
    }

    /** Points the exit at the automatic pick; 0 when the list is empty. */
    suspend fun applyAutoLowest(): Long = withContext(Dispatchers.IO) {
        val best = autoPick(storedNodes()) ?: return@withContext 0L
        DataStore.vpnGateExitId = best.id
        best.id
    }

    /**
     * The exit to move to when the running node stops answering: the fastest node of the preferred countries that is
     * neither the running one nor one this process already gave up on, else the fastest of the whole list.
     */
    fun nextPick(currentId: Long, tried: Set<Long>): ProxySnapshot? {
        val alive = storedNodes().filter { it.ping > 0 && it.id != currentId && it.id !in tried }
        if (alive.isEmpty()) return null
        val preferred = alive.filter { node ->
            AUTO_PREFERRED_COUNTRIES.any { it == node.name.substringBefore(" · ") }
        }
        return (preferred.ifEmpty { alive }).minByOrNull { it.ping }
    }

    /** Removes every stored node. The list is a file, so nothing else has to be kept around. */
    suspend fun clearAll(): Int = withContext(Dispatchers.IO) { VpnGateStore.clear() }

    /**
     * The stored nodes, for the picker: by country, then lowest ping first. A node whose ping is still unknown sinks
     * to the end of its country.
     */
    fun storedNodes(): List<ProxySnapshot> = VpnGateStore.all()
        .map { ProxySnapshot(it.id, it.name.ifEmpty { "VPN Gate" }, it.ping) }
        .sortedWith(
            compareBy(
                { it.name.substringBefore(" · ") },
                { it.ping <= 0 },
                { it.ping },
                { it.name },
            )
        )

    class ProxySnapshot(
        @JvmField val id: Long,
        @JvmField val name: String,
        @JvmField val ping: Int = 0,
    ) {
        /** The picker line: the node and, when measured, its ping. */
        val label: String get() = if (ping > 0) "$name · ${ping}ms" else name
    }

    /** The list's two-letter country codes in Chinese, so the picker reads the same as the rest of the page. */
    private val COUNTRY_CN = mapOf(
        "JP" to "日本", "KR" to "韩国", "KP" to "朝鲜", "CN" to "中国", "TW" to "台湾", "HK" to "香港",
        "MO" to "澳门", "MN" to "蒙古", "US" to "美国", "CA" to "加拿大", "MX" to "墨西哥", "GT" to "危地马拉",
        "CR" to "哥斯达黎加", "PA" to "巴拿马", "CU" to "古巴", "DO" to "多米尼加", "BR" to "巴西",
        "AR" to "阿根廷", "CL" to "智利", "PE" to "秘鲁", "CO" to "哥伦比亚", "VE" to "委内瑞拉",
        "EC" to "厄瓜多尔", "UY" to "乌拉圭", "PY" to "巴拉圭", "BO" to "玻利维亚", "GB" to "英国",
        "UK" to "英国", "IE" to "爱尔兰", "FR" to "法国", "DE" to "德国", "NL" to "荷兰", "BE" to "比利时",
        "LU" to "卢森堡", "CH" to "瑞士", "AT" to "奥地利", "IT" to "意大利", "ES" to "西班牙",
        "PT" to "葡萄牙", "GR" to "希腊", "MT" to "马耳他", "CY" to "塞浦路斯", "SE" to "瑞典",
        "NO" to "挪威", "DK" to "丹麦", "FI" to "芬兰", "IS" to "冰岛", "PL" to "波兰", "CZ" to "捷克",
        "SK" to "斯洛伐克", "HU" to "匈牙利", "RO" to "罗马尼亚", "BG" to "保加利亚", "HR" to "克罗地亚",
        "SI" to "斯洛文尼亚", "RS" to "塞尔维亚", "BA" to "波黑", "MK" to "北马其顿", "AL" to "阿尔巴尼亚",
        "LT" to "立陶宛", "LV" to "拉脱维亚", "EE" to "爱沙尼亚", "UA" to "乌克兰", "BY" to "白俄罗斯",
        "MD" to "摩尔多瓦", "RU" to "俄罗斯", "GE" to "格鲁吉亚", "AM" to "亚美尼亚", "AZ" to "阿塞拜疆",
        "KZ" to "哈萨克斯坦", "UZ" to "乌兹别克斯坦", "KG" to "吉尔吉斯斯坦", "TJ" to "塔吉克斯坦",
        "TM" to "土库曼斯坦", "TR" to "土耳其", "IL" to "以色列", "SA" to "沙特阿拉伯", "AE" to "阿联酋",
        "QA" to "卡塔尔", "KW" to "科威特", "BH" to "巴林", "OM" to "阿曼", "JO" to "约旦", "LB" to "黎巴嫩",
        "IR" to "伊朗", "IQ" to "伊拉克", "SY" to "叙利亚", "AF" to "阿富汗", "PK" to "巴基斯坦",
        "IN" to "印度", "BD" to "孟加拉国", "LK" to "斯里兰卡", "NP" to "尼泊尔", "BT" to "不丹",
        "MM" to "缅甸", "TH" to "泰国", "LA" to "老挝", "KH" to "柬埔寨", "VN" to "越南",
        "MY" to "马来西亚", "SG" to "新加坡", "ID" to "印度尼西亚", "PH" to "菲律宾", "BN" to "文莱",
        "AU" to "澳大利亚", "NZ" to "新西兰", "FJ" to "斐济", "EG" to "埃及", "MA" to "摩洛哥",
        "DZ" to "阿尔及利亚", "TN" to "突尼斯", "LY" to "利比亚", "NG" to "尼日利亚", "GH" to "加纳",
        "KE" to "肯尼亚", "TZ" to "坦桑尼亚", "UG" to "乌干达", "ET" to "埃塞俄比亚", "ZA" to "南非",
        "ZW" to "津巴布韦", "MZ" to "莫桑比克", "AO" to "安哥拉", "SN" to "塞内加尔", "CI" to "科特迪瓦",
        "CM" to "喀麦隆", "SD" to "苏丹", "SS" to "南苏丹", "SO" to "索马里", "RW" to "卢旺达",
        "ZM" to "赞比亚", "BW" to "博茨瓦纳", "NA" to "纳米比亚", "MU" to "毛里求斯", "MG" to "马达加斯加",
    )

    /**
     * Key → milliseconds of every candidate that answered a handshake. Opened over the running proxy, so the answer is
     * the path the exit hop will use; the phone's own link is the fallback when the proxy is not up.
     */
    private fun probe(nodes: Map<String, Node>): Map<String, Int> {
        if (nodes.isEmpty()) return emptyMap()
        val network = physicalNetwork()
        val found = ConcurrentHashMap<String, Int>()
        val pool = Executors.newFixedThreadPool(PING_THREADS)
        val tasks = nodes.mapNotNull { (key, node) ->
            val openVpn = node.outbound as? OpenVpn ?: return@mapNotNull null
            val endpoint = endpointOf(openVpn) ?: return@mapNotNull null
            val (host, port) = endpoint
            val protocol = networkOf(openVpn)
            Callable {
                val ms = directRtt(host, port, protocol, network)
                if (ms > 0) found[key] = ms
            }
        }
        try {
            pool.invokeAll(tasks)
        } finally {
            pool.shutdown()
        }
        return found
    }

    /**
     * Measures every stored node through the core's own URL-test engine — the same probe box subscription nodes
     * use. A candidate is put in a scratch group chained behind the running front, the core dials it in a probe
     * box and fetches the test URL through it, reporting the real round trip. The hand-written reset-packet probe
     * returned fake 1-3 ms numbers or nothing on the phone; the engine starts the OpenVPN tunnel for real, so
     * its verdict is the actual connect/latency.
     */
    suspend fun measurePings(): IntArray = withContext(Dispatchers.IO) {
        val entries = VpnGateStore.all()
        if (entries.isEmpty()) return@withContext intArrayOf(0, 0)

        val frontId = DataStore.selectedProxy.takeIf { it > 0 } ?: -1L
        val scratch = GroupRepo.add(
            ProxyGroup(
                name = "VPN Gate 临时测速",
                frontProxyId = frontId,
                autoClearUnavailable = false,
            )
        )
        val idToKey = HashMap<Long, String>()
        var ids: List<Long> = emptyList()
        try {
            for (entry in entries) {
                val outbound = entry.outbound() ?: continue
                val row = ProxyEntity(groupId = scratch.id).putOutbound(outbound)
                row.id = SagerDatabase.proxyDao.addProxy(row)
                idToKey[row.id] = entry.key
            }
            ids = idToKey.keys.toList()
            if (ids.isEmpty()) return@withContext intArrayOf(0, 0)

            // The core engine builds its own probe box per batch and writes the real latency onto the row.
            TestEngine.queueUrlTests(ids)

            val pings = HashMap<String, Int>()
            var usable = 0
            for (id in ids) {
                val row = SagerDatabase.proxyDao.getById(id) ?: continue
                val key = idToKey[id] ?: continue
                // A positive latency is the measured RTT. A connect-only tunnel (-2), a failed / inconclusive node
                // (-1 / -3) and an untested one (0) keep ping 0, so they read as untested in the list.
                val ms = if (row.latency > 0) row.latency else 0
                if (row.latency > 0) usable++
                pings[key] = ms
            }
            VpnGateStore.recordPings(pings)
            intArrayOf(usable, ids.size)
        } finally {
            if (ids.isNotEmpty()) SagerDatabase.proxyDao.deleteByIds(ids)
            GroupRepo.delete(scratch.id)
        }
    }

    /**
     * Whether one stored node still works, asked of the core's own URL-test engine — the same probe the latency test
     * uses, so a verdict here means what the list shows. The hand-written hop probe returns nothing on the phone
     * (its SOCKS path is silently refused) and would call a live node dead after a few rounds, so the watchdog asks
     * the engine instead. Blocking for a few seconds; 0 when the node failed or the engine could not measure it.
     */
    suspend fun probeNode(entry: VpnGateStore.Entry): Int = withContext(Dispatchers.IO) {
        val outbound = entry.outbound() ?: return@withContext 0
        val frontId = DataStore.selectedProxy.takeIf { it > 0 } ?: -1L
        val scratch = GroupRepo.add(
            ProxyGroup(
                name = SCRATCH_NAME,
                frontProxyId = frontId,
                autoClearUnavailable = false,
            )
        )
        var id = -1L
        try {
            val row = ProxyEntity(groupId = scratch.id).putOutbound(outbound)
            id = SagerDatabase.proxyDao.addProxy(row)
            // Quiet: a keep-alive probe must not post the test progress notification in the shade.
            TestEngine.queueUrlTests(listOf(id), quiet = true)
            SagerDatabase.proxyDao.getById(id)?.latency?.takeIf { it > 0 } ?: 0
        } finally {
            if (id > 0) SagerDatabase.proxyDao.deleteByIds(listOf(id))
            GroupRepo.delete(scratch.id)
        }
    }

    /**
     * Whether the front subscription node still carries traffic: one quiet URL test against the running proxy itself,
     * read back from its stored latency. A front that cannot be reached cannot be fixed by hopping exit nodes.
     */
    suspend fun probeFront(): Int = withContext(Dispatchers.IO) {
        val frontId = DataStore.selectedProxy.takeIf { it > 0 } ?: return@withContext 0
        TestEngine.queueUrlTests(listOf(frontId), quiet = true)
        SagerDatabase.proxyDao.getById(frontId)?.latency?.takeIf { it > 0 } ?: 0
    }

    /**
     * The node's own round trip from this phone, measured outside the tunnel on the physical link: a TCP handshake
     * for a `proto tcp` node, an OpenVPN hard-reset datagram for a `proto udp` one, each with the other as fallback.
     * The number a node list is read for — how far the machine is — and it stays measurable while the chain itself is
     * down, which a probe routed through the exit hop cannot do.
     */
    private fun directRtt(host: String, port: Int, network: String, link: Network?): Int {
        val udpFirst = network.startsWith("udp")
        var ms = if (udpFirst) udpPingDirect(host, port, link) else tcpPing(host, port, link)
        if (ms <= 0) ms = if (udpFirst) tcpPing(host, port, link) else udpPingDirect(host, port, link)
        return if (ms >= MIN_DIRECT_RTT_MS) ms else 0
    }

    /** Milliseconds to the node's own reset over a plain UDP socket on the physical link, 0 without an answer. */
    private fun udpPingDirect(host: String, port: Int, link: Network?): Int {
        return try {
            DatagramSocket().use { socket ->
                if (link != null) runCatching { link.bindSocket(socket) }
                socket.soTimeout = PING_TIMEOUT_MS
                val packet = hardResetPacket()
                val target = InetSocketAddress(InetAddress.getByName(host), port)
                val start = System.nanoTime()
                socket.send(DatagramPacket(packet, packet.size, target))
                val buffer = ByteArray(1500)
                socket.receive(DatagramPacket(buffer, buffer.size))
                ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
            }
        } catch (_: Throwable) {
            0
        }
    }

    /** Milliseconds of a TCP handshake, 0 when the node did not answer. */
    private fun tcpPing(host: String, port: Int, network: Network?): Int {
        if (network != null) {
            val pinned = connectOnce(host, port, network)
            if (pinned > 0) return pinned
        }
        return connectOnce(host, port, null)
    }

    private fun connectOnce(host: String, port: Int, network: Network?): Int {
        val start = System.nanoTime()
        return try {
            Socket().use { socket ->
                // Pinning the socket to Wi-Fi or mobile data keeps the probe outside the tunnel.
                if (network != null) runCatching { network.bindSocket(socket) }
                socket.connect(InetSocketAddress(host, port), PING_TIMEOUT_MS)
            }
            ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * The exit hop's real delay, measured through the running proxy: a SOCKS CONNECT to the node's own port for a
     * `proto tcp` node, or an OpenVPN hard-reset datagram through a SOCKS5 UDP associate for a `proto udp` one. The
     * clock starts when the request leaves and stops when the answer comes back, so the number is one round trip over
     * the path the exit hop will use. The best of [samples] answers wins; [MIN_HOP_RTT_MS] filters out answers that
     * cannot have crossed to another host.
     */
    fun hopRtt(host: String, port: Int, network: String, socksPort: Int, samples: Int = RTT_SAMPLES): Int {
        val udpFirst = network.startsWith("udp")
        var best = 0
        repeat(samples) {
            // Never time the SOCKS CONNECT itself: the local core answers it before its dial finishes, which is
            // exactly where the old 1 ms numbers came from. Only the node's own answer is timed.
            var ms = if (udpFirst) udpRttPing(host, port, socksPort) else tcpResetRtt(host, port, socksPort)
            // The protocol in the profile is a claim: a server that moved to the other transport still answers here.
            if (ms < MIN_HOP_RTT_MS) {
                ms = if (udpFirst) tcpResetRtt(host, port, socksPort) else udpRttPing(host, port, socksPort)
            }
            if (ms >= MIN_HOP_RTT_MS && (best == 0 || ms < best)) best = ms
        }
        return best
    }

    /**
     * Whether the core behind the mixed inbound still answers a SOCKS greeting. The hop probe is only meaningful then;
     * a core that is restarting would otherwise look like a dead node.
     */
    fun socksUp(socksPort: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), PING_TIMEOUT_MS)
            socket.soTimeout = PING_TIMEOUT_MS
            val out = socket.getOutputStream()
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val greeting = ByteArray(2)
            readFully(socket.getInputStream(), greeting)
            greeting[0].toInt() == 5
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * Milliseconds from writing an OpenVPN P_CONTROL_HARD_RESET_CLIENT_V2 to the node over TCP to the moment its own
     * reset comes back. The packet is framed with the 2-byte length prefix the TCP transport requires, so a real
     * server answers; the clock only covers the node's own answer, never the local CONNECT.
     */
    private fun tcpResetRtt(host: String, port: Int, socksPort: Int): Int {
        var rtt = 0
        socksConnect(host, port, socksPort) { socket, _ ->
            socket.tcpNoDelay = true
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            val body = hardResetPacket()
            val frame = ByteArray(body.size + 2)
            frame[0] = ((body.size shr 8) and 0xff).toByte()
            frame[1] = (body.size and 0xff).toByte()
            System.arraycopy(body, 0, frame, 2, body.size)
            val start = System.nanoTime()
            out.write(frame)
            out.flush()
            if (input.read() < 0) throw IOException("closed")
            rtt = ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        }
        return rtt
    }

    /**
     * Milliseconds from writing an OpenVPN P_CONTROL_HARD_RESET_CLIENT_V2 datagram to the node to the moment its own
     * reset comes back — a real round trip to a node that only listens on UDP.
     */
    private fun udpRttPing(host: String, port: Int, socksPort: Int): Int {
        return try {
            Socket().use { control ->
                control.connect(InetSocketAddress("127.0.0.1", socksPort), PING_TIMEOUT_MS)
                control.soTimeout = PING_TIMEOUT_MS
                val out = control.getOutputStream()
                val input = control.getInputStream()
                out.write(byteArrayOf(5, 1, 0))
                out.flush()
                val greeting = ByteArray(2)
                readFully(input, greeting)
                if (greeting[0].toInt() != 5) throw IOException("SOCKS5 refused")
                // UDP ASSOCIATE with no expected source: the core answers with the relay it forwards through.
                out.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                out.flush()
                val reply = ByteArray(4)
                readFully(input, reply)
                if (reply[1].toInt() != 0) throw IOException("SOCKS5 associate failed")
                val relay = readBoundAddress(input, reply[3].toInt())
                DatagramSocket().use { udp ->
                    udp.soTimeout = PING_TIMEOUT_MS
                    val packet = socksUdpHeader(host, port) + hardResetPacket()
                    val start = System.nanoTime()
                    udp.send(DatagramPacket(packet, packet.size, relay))
                    val buffer = ByteArray(1500)
                    udp.receive(DatagramPacket(buffer, buffer.size))
                    ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
                }
            }
        } catch (_: Throwable) {
            0
        }
    }

    /** The relay endpoint of a SOCKS5 reply, with an unspecified address read as this device. */
    private fun readBoundAddress(input: InputStream, atyp: Int): InetSocketAddress {
        val address = when (atyp) {
            1 -> ByteArray(4)
            4 -> ByteArray(16)
            3 -> {
                val size = ByteArray(1)
                readFully(input, size)
                ByteArray(size[0].toInt() and 0xff)
            }
            else -> throw IOException("SOCKS5 atyp $atyp")
        }
        readFully(input, address)
        val port = ByteArray(2)
        readFully(input, port)
        val portNumber = ((port[0].toInt() and 0xff) shl 8) or (port[1].toInt() and 0xff)
        val isDomain = atyp == 3
        val host = if (isDomain) String(address, Charsets.UTF_8) else InetAddress.getByAddress(address).hostAddress
        val usable = if (!isDomain && (host == "0.0.0.0" || host == "::")) "127.0.0.1" else host
        return InetSocketAddress(usable, portNumber)
    }

    /** The SOCKS5 UDP request header of one datagram to [host]:[port]. */
    private fun socksUdpHeader(host: String, port: Int): ByteArray {
        val address = InetAddress.getByName(host).address
        val header = ByteArray(4 + address.size + 2)
        header[3] = if (address.size == 4) 1 else 4
        System.arraycopy(address, 0, header, 4, address.size)
        header[header.size - 2] = ((port shr 8) and 0xff).toByte()
        header[header.size - 1] = (port and 0xff).toByte()
        return header
    }

    /**
     * Opens a SOCKS5 CONNECT to [host]:[port] through the mixed inbound and reports, in [onConnected], the socket and
     * the milliseconds the request took to be answered. The bound address of the reply is consumed, so the caller's
     * next read sees the tunnel's data and nothing else.
     */
    private fun socksConnect(
        host: String,
        port: Int,
        socksPort: Int,
        onConnected: (Socket, Int) -> Unit,
    ): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", socksPort), PING_TIMEOUT_MS)
                socket.soTimeout = PING_TIMEOUT_MS
                val out = socket.getOutputStream()
                val input = socket.getInputStream()
                out.write(byteArrayOf(5, 1, 0))
                out.flush()
                val greeting = ByteArray(2)
                readFully(input, greeting)
                if (greeting[0].toInt() != 5) return false
                val address = InetAddress.getByName(host).address
                val request = ByteArray(4 + address.size + 2)
                request[0] = 5
                request[1] = 1
                request[2] = 0
                request[3] = if (address.size == 4) 1 else 4
                System.arraycopy(address, 0, request, 4, address.size)
                request[request.size - 2] = ((port shr 8) and 0xff).toByte()
                request[request.size - 1] = (port and 0xff).toByte()
                val start = System.nanoTime()
                out.write(request)
                out.flush()
                val reply = ByteArray(4)
                readFully(input, reply)
                if (reply[1].toInt() != 0) return false
                readBoundAddress(input, reply[3].toInt())
                val elapsed = ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
                onConnected(socket, elapsed)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * P_CONTROL_HARD_RESET_CLIENT_V2: opcode 7 with key id 0, an 8-byte session id, and an empty ack array. It is the
     * first packet of every OpenVPN session, and a VPN Gate server answers it before it looks at anything else.
     */
    private fun hardResetPacket(): ByteArray {
        val packet = ByteArray(10)
        packet[0] = 0x38
        val session = ByteArray(8)
        java.security.SecureRandom().nextBytes(session)
        System.arraycopy(session, 0, packet, 1, 8)
        packet[9] = 0
        return packet
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var read = 0
        while (read < buffer.size) {
            val n = input.read(buffer, read, buffer.size - read)
            if (n < 0) throw IOException("Truncated response")
            read += n
        }
    }

    /** The phone's own network, skipping the VPN interface this app creates. */
    private fun physicalNetwork(): Network? {
        val manager = SagerNet.application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val candidates = manager.allNetworks.filter { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@filter false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        // Prefer the link that is not metered, then whatever else is up.
        return candidates.firstOrNull { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: candidates.firstOrNull()
    }

    /**
     * Builds before this one stored the nodes as profiles of a "VPN Gate" group, and the last one moved them into the
     * local group. Both are cleaned here, once per install: the tab is deleted, and the OpenVPN rows named
     * "<country> · <address>" (the shape those imports wrote) are removed from every group. A node the user added
     * himself does not match that name, so it stays.
     */
    private suspend fun dropLegacyProfiles() {
        val prefs = SagerNet.application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LEGACY_CLEANED, false)) return
        prefs.edit().putBoolean(KEY_LEGACY_CLEANED, true).apply()
        runCatching {
            val groups = GroupRepo.all()
            val legacy = groups.firstOrNull { it.name == GROUP_NAME }
            val importedName = Regex("^[^·]+·\\s*\\d{1,3}(\\.\\d{1,3}){3}$")
            for (group in groups) {
                if (group.id == legacy?.id) continue
                for (member in ProfileManager.members(group.id)) {
                    val json = member.outboundJson
                    if (!json.contains("\"openvpn")) continue
                    val name = member.name ?: continue
                    if (importedName.matches(name.trim())) {
                        runCatching { ProfileManager.deleteProfile(group.id, member.id) }
                    }
                }
            }
            if (legacy != null) runCatching { GroupRepo.delete(legacy.id) }
        }
    }

    private fun download(url: String): String {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
        // Through the running proxy: the list only answers from an egress outside the censorship.
        if (!DataStore.mixedInboundDisabled) {
            val port = DataStore.inboundSocksPort
            if (port > 0) builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
        }
        val client = builder.build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenVPN Connect/3.0")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("VPN Gate 返回 ${response.code}")
            val body = response.body?.string().orEmpty()
            // An egress IP the site does not serve gets this empty ASP.NET form instead of the list.
            if (body.contains("__VIEWSTATE", ignoreCase = true)) {
                throw IOException("VPN Gate 拒绝了这个出口 IP")
            }
            return body
        }
    }

    private fun readSeed(): String =
        SagerNet.application.assets.open(SEED_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /**
     * The CSV of /api/iphone/: `*` markers, a `#` header, then one line per server whose last field is the base64 of
     * its .ovpn file. A node whose profile does not parse is skipped.
     */
    private fun parse(text: String): List<Node> {
        val out = ArrayList<Node>()
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("*") || trimmed.startsWith("#")) continue
            val fields = trimmed.split(",")
            if (fields.size < 6) continue
            val hostName = fields[0]
            val ip = fields[1]
            val ping = fields.getOrNull(3)?.trim()?.toIntOrNull() ?: 0
            val countryLong = fields[5]
            val countryShort = fields.getOrNull(6)?.trim()?.uppercase().orEmpty()
            val encoded = fields.last()
            if (encoded.isEmpty()) continue
            val body = try {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Throwable) {
                continue
            }
            val ovpn = OpenVpn()
            if (!ovpn.parseOvpnConfig(body)) continue
            // VPN Gate 公开节点走用户名密码认证，官方配置文件本身不内嵌凭证，缺省填 vpn/vpn；
            // 留空会被服务端拒绝并回 AUTH_FAILED（openvpn-client: authentication failed）。
            if (ovpn.username.isEmpty()) ovpn.username = "vpn"
            if (ovpn.password.isEmpty()) ovpn.password = "vpn"
            val label = COUNTRY_CN[countryShort]
                ?: countryLong.ifEmpty { hostName.ifEmpty { ip } }
            ovpn.name = if (ip.isNotEmpty()) "$label · $ip" else label
            out.add(Node(ovpn, ping))
        }
        return out
    }

    /** The two-letter code behind a listed node's Chinese country label, "" when the label is not one. */
    fun countryCodeOf(label: String): String =
        COUNTRY_CN.entries.firstOrNull { it.value == label }?.key.orEmpty()

    /** One server, not one port: the exit address is what the user cares about, so an IP is listed once. */
    private fun keyOf(outbound: Outbound): String {
        val openVpn = outbound as? OpenVpn ?: return outbound.name
        return endpointOf(openVpn)?.first ?: outbound.name
    }

    /**
     * The address and port to probe: a VPN Gate profile carries a single remote, which the parser keeps in the
     * profile's own `server`/`server_port` fields, leaving [OpenVpn.servers] empty.
     */
    /** The transport the profile asks for: "tcp", "udp", or "" when it lets the core decide. */
    fun networkOf(openVpn: OpenVpn): String {
        openVpn.servers.firstOrNull()?.network?.takeIf { it.isNotEmpty() }?.let { return it }
        return openVpn.network
    }

    fun endpointOf(openVpn: OpenVpn): Pair<String, Int>? {
        openVpn.servers.firstOrNull()?.let { return it.server to it.server_port }
        if (openVpn.server.isNotEmpty() && openVpn.serverPort > 0) {
            return openVpn.server to openVpn.serverPort
        }
        return null
    }
}