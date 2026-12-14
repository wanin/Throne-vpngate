package io.nekohasekai.sagernet.ui.vpngate

import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.outbound.config.ExitThrough
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The watchdog of the VPN Gate exit hop. The chain runs on its own; nothing is sent while it is up. Three signals
 * can mark the exit as dead:
 *
 * 1. **State** — the core drops out of Connected: a 60 s outage, or four drops inside ten minutes, means the hop is gone.
 * 2. **Core log** — the running OpenVPN outbound errors/reconnects in two minutes; front-protocol errors (VLESS and
 *    friends) do not count.
 * 3. **Idle fallback** — every [FALLBACK_INTERVAL_MS], and only when the link has carried no traffic for
 *    [FALLBACK_IDLE_MS], a single quiet URL probe catches the half-dead hop that still answers the handshake.
 *
 * Once an exit is taken as dead the watchdog first confirms the front still answers on the mixed inbound; if it does
 * not, the exit is left alone (a dead front cannot be fixed by switching hops). Otherwise up to [MAX_CANDIDATE_PROBES]
 * candidates are probed concurrently and the chain moves to the first that answers. A just-closed node is held in
 * cooldown for [COOLDOWN_MS], so a flapping node cannot be revisited. [MAX_SWITCHES] limits one service run; the VPN
 * Gate switch itself is never turned off.
 */
object VpnGateFailover {

    /** How often the service state is read; in-memory only, no traffic and no notification. */
    private const val TICK_MS = 5_000L

    /** A chain that stays out of Connected this long has lost its exit. */
    private const val OUTAGE_LIMIT_MS = 60_000L

    /** Drops inside [OUTAGE_WINDOW_MS] that add up to a dead exit even when each restart succeeds briefly. */
    private const val MAX_OUTAGES = 4
    private const val OUTAGE_WINDOW_MS = 10 * 60_000L

    /** OpenVPN failures in this window that mark the hop dead from the log signal. */
    private const val MAX_LOG_FAILURES = 3
    private const val LOG_WINDOW_MS = 2 * 60_000L

    /** Quiet fallback interval; the hop is probed only while the link has been idle. */
    private const val FALLBACK_INTERVAL_MS = 8 * 60_000L
    private const val FALLBACK_IDLE_MS = 90_000L

    /** Exits one service run may give up on before the watchdog stops trying. */
    private const val MAX_SWITCHES = 3

    /** Candidates probed before a switch; probed concurrently, the first answering wins. */
    private const val MAX_CANDIDATE_PROBES = 3

    /** A node just switched away from is not considered again for this long. */
    private const val COOLDOWN_MS = 10 * 60_000L

    /** After a refused login no switch is attempted for this long: a new node would refuse the same front address. */
    private const val AUTH_REJECT_HOLD_MS = 10 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var job: Job? = null

    // ---- watch state (written on the watchdog coroutine; log taps the failure list from the sink thread) ----

    @Volatile private var downSince = 0L
    @Volatile private var outageStart = 0L
    @Volatile private var outages = 0
    private val logFailures = ArrayList<Long>()
    @Volatile private var lastFallbackMs = 0L

    /** Last time the exit refused the login (AUTH_FAILED): switching nodes cannot fix that, so it never counts. */
    @Volatile private var lastAuthRejectedMs = 0L
    private val cooldown = HashMap<Long, Long>()
    private val tried = HashSet<Long>()
    private var switches = 0

    /** Starts the watch for the running chain; the service calls this once its box is launched. */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    /** Stops the watch; the service calls this when the chain goes down. */
    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Reliable AUTH_REFUSED event from [VpnAuthRuntime] (the core's parsed status, not a guessed log line): the front's
     * egress IP is what VPN Gate blocks, so switching nodes cannot fix it and the watchdog holds off for the hold window.
     */
    fun onAuthRejected() {
        lastAuthRejectedMs = SystemClock.elapsedRealtime()
    }

    /** Core log tap from the main sink: only the exit's own OpenVPN failures accumulate. */
    fun onCoreLog(level: Int, message: String) {
        if (DataStore.exitThrough != ExitThrough.VPNGATE) return
        if (!DataStore.serviceState.connected) return
        val lower = message.lowercase()
        if (!lower.contains("openvpn")) return
        val looksLikeFailure = lower.contains("error") || lower.contains("fail") ||
            lower.contains("timeout") || lower.contains("timed out") || lower.contains("refused") ||
            lower.contains("reset") || lower.contains("closed") ||
            lower.contains("unreachable") || lower.contains("handshake")
        if (!looksLikeFailure) return
        synchronized(logFailures) {
            val now = SystemClock.elapsedRealtime()
            logFailures.removeAll { now - it > LOG_WINDOW_MS }
            logFailures.add(now)
        }
    }

    private fun logFailures(): Int = synchronized(logFailures) { logFailures.size }

    private fun resetOutageCounters() {
        downSince = 0L
        outageStart = 0L
        outages = 0
        synchronized(logFailures) { logFailures.clear() }
    }

    private suspend fun run() {
        while (currentCoroutineContext().isActive) {
            delay(TICK_MS)
            if (DataStore.exitThrough != ExitThrough.VPNGATE) {
                resetOutageCounters()
                continue
            }
            val state = DataStore.serviceState
            if (!state.started) {
                // Stopped by the user, not by a dead exit.
                resetOutageCounters()
                continue
            }
            val now = SystemClock.elapsedRealtime()

            if (state.connected) {
                downSince = 0L
                if (outageStart != 0L && now - outageStart > OUTAGE_WINDOW_MS) {
                    outages = 0
                    outageStart = 0L
                }
                // Idle fallback: a quiet single probe that catches the half-dead hop still answering the handshake.
                maybeFallbackProbe(now)
            } else {
                if (downSince == 0L) {
                    downSince = now
                    if (outageStart == 0L) outageStart = now
                    outages++
                    Logs.i("VPN Gate failover: chain dropped out of Connected ($outages in this window)")
                }
            }

            val stateDead = downSince != 0L && now - downSince >= OUTAGE_LIMIT_MS || outages >= MAX_OUTAGES
            val logDead = state.connected && logFailures() >= MAX_LOG_FAILURES
            if (!stateDead && !logDead) continue
            // The login was refused a moment ago: the front's egress IP is what VPN Gate blocks, and every other node
            // would refuse the same address. Wait for the front to change instead of hopping through the list.
            if (now - lastAuthRejectedMs < AUTH_REJECT_HOLD_MS) {
                Logs.w("VPN Gate failover: login refused by the exit, switching nodes will not help until the front changes")
                resetOutageCounters()
                continue
            }

            val id = DataStore.vpnGateExitId
            if (!VpnGateStore.valid(id)) {
                resetOutageCounters()
                continue
            }
            val entry = VpnGateStore.find(id) ?: continue
            if (entry.outbound() !is OpenVpn) continue
            if (switches >= MAX_SWITCHES) {
                Logs.w("VPN Gate failover: $MAX_SWITCHES nodes in a row stopped answering, keeping ${entry.name}")
                return
            }

            // The front must answer at both layers: the local mixed inbound, and a real URL test through its tunnel.
            // A dead front cannot be fixed by hopping nodes, so leave the exit alone either way.
            val socksPort = if (!DataStore.mixedInboundDisabled) DataStore.inboundSocksPort else 0
            if (socksPort <= 0 || !VpnGateFetcher.socksUp(socksPort)) {
                Logs.w("VPN Gate failover: inbound not answering, keeping ${entry.name}")
                resetOutageCounters()
                continue
            }
            if (VpnGateFetcher.probeFront() <= 0) {
                Logs.w("VPN Gate failover: front proxy cannot carry traffic, keeping ${entry.name}")
                resetOutageCounters()
                continue
            }

            tried.add(id)
            val next = pickNext(currentId = id) ?: run {
                Logs.w("VPN Gate failover: ${entry.name} stopped answering and no candidate answered")
                return
            }
            Logs.w("VPN Gate failover: ${entry.name} stopped answering, moving to ${next.name}")
            DataStore.vpnGateExitId = next.id
            cooldown[id] = now + COOLDOWN_MS
            resetOutageCounters()
            switches++
            SagerNet.reloadService()
        }
    }

    /**
     * Candidates filtered out: already tried, and nodes still inside their cooldown. Probed concurrently; the first
     * answering one wins.
     */
    private suspend fun pickNext(currentId: Long): VpnGateFetcher.ProxySnapshot? {
        val now = SystemClock.elapsedRealtime()
        cooldown.keys.retainAll { now < it }
        val picked = mutableListOf<VpnGateFetcher.ProxySnapshot>()
        var cursor: VpnGateFetcher.ProxySnapshot? = VpnGateFetcher.nextPick(currentId, tried)
        while (cursor != null && picked.size < MAX_CANDIDATE_PROBES) {
            val candidate = cursor
            if (candidate.id !in cooldown) picked.add(candidate)
            cursor = VpnGateFetcher.nextPick(currentId, tried + picked.map { it.id }.toSet())
        }
        if (picked.isEmpty()) return null
        return coroutineScope {
            val probes = picked.map { candidate ->
                async {
                    val rtt = VpnGateStore.find(candidate.id)?.let { VpnGateFetcher.probeNode(it) } ?: 0
                    candidate to rtt
                }
            }
            var winner: VpnGateFetcher.ProxySnapshot? = null
            for (deferred in probes) {
                val (candidate, rtt) = deferred.await()
                if (rtt > 0) {
                    val key = VpnGateStore.find(candidate.id)?.key ?: candidate.id.toString()
                    VpnGateStore.recordPings(mapOf(key to rtt))
                    winner = candidate
                    break
                }
            }
            winner
        }
    }

    /** A quiet probe of the running hop, only on screen and only when the link has been idle long enough. */
    private suspend fun maybeFallbackProbe(now: Long) {
        if (now - lastFallbackMs < FALLBACK_INTERVAL_MS) return
        // Screen off: do not wake the core for a fallback check. lastFallbackMs is left alone, so the first tick after
        // the screen comes back does not batch a probe immediately.
        if (DataStore.baseService?.data?.notification?.screenOn?.value == false) return
        if (now - DataStore.lastTrafficActivityMs < FALLBACK_IDLE_MS) return
        lastFallbackMs = now
        val id = DataStore.vpnGateExitId
        if (!VpnGateStore.valid(id)) return
        val entry = VpnGateStore.find(id) ?: return
        val rtt = VpnGateFetcher.probeNode(entry)
        if (rtt > 0) VpnGateStore.recordPings(mapOf(entry.key to rtt))
    }

}