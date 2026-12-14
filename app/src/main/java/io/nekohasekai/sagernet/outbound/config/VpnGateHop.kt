package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.types.OpenVpn
import io.nekohasekai.sagernet.ui.vpngate.VpnGateStore

/**
 * The VPN Gate exit of Routing Settings › Exit: one node of the stored node list, standing in for the built-in WARP
 * hop while [ExitThrough.VPNGATE] is the exit. The main chain then becomes
 * [VPN Gate as `proxy`, wrapped hop as `warp-bypass`, ...], so the wrapped hop (the subscription node) dials the VPN
 * Gate server and the tunnel ends there: local -> subscription node -> VPN Gate home line -> destination.
 *
 * The nodes live in [VpnGateStore], not in the profiles table: none of the exit catalogue shows up as a profile or
 * takes a group tab.
 */
object VpnGateHop {

    /** The synthetic profile id the VPN Gate exit is counted under (below every stored profile id). */
    const val PROFILE_ID = -2409L

    const val MISSING_ERROR =
        "VPN Gate exit is on but no VPN Gate node is selected. Open Routing Settings › Exit, refresh the node list and pick one."

    /** Whether no usable node is selected, so the exit cannot run. */
    @JvmStatic
    fun missing(settings: GeneratorSettings, reads: ProfileProvider): Boolean =
        !VpnGateStore.valid(settings.vpnGateExitId) || VpnGateStore.find(settings.vpnGateExitId) == null

    /** The selected node as an outbound, null while [missing]. */
    @JvmStatic
    fun outbound(settings: GeneratorSettings, reads: ProfileProvider): Outbound? {
        if (!VpnGateStore.valid(settings.vpnGateExitId)) return null
        val outbound = VpnGateStore.find(settings.vpnGateExitId)?.outbound() ?: return null
        // A node stored without the account would be answered with AUTH_FAILED; VPN Gate's own client sends this pair.
        if (outbound is OpenVpn) {
            if (outbound.username.isEmpty()) outbound.username = VPN_GATE_USER
            if (outbound.password.isEmpty()) outbound.password = VPN_GATE_PASS
        }
        return outbound
    }

    private const val VPN_GATE_USER = "vpn"
    private const val VPN_GATE_PASS = "vpn"
}