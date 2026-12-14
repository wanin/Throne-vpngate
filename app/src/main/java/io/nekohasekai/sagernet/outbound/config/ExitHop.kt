package io.nekohasekai.sagernet.outbound.config

import io.nekohasekai.sagernet.outbound.Outbound

/**
 * The exit wrappers of generate_profiles.cpp (exitProfile, exitError) for the WARP and VPN Gate exits. The exit stands
 * in for [WarpHop.PROFILE_ID] / [VpnGateHop.PROFILE_ID] in a hop list and takes the `proxy` tag, dialing through the
 * wrapped hop, which becomes `warp-bypass`.
 */
internal object ExitHop {

    /** exitWrapperOn: the main chain gets the exit in front of it. */
    @JvmStatic
    fun wraps(settings: GeneratorSettings): Boolean =
        settings.exitThrough == ExitThrough.WARP || settings.exitThrough == ExitThrough.VPNGATE

    /** The synthetic hop id standing for the active exit inside a hop list. */
    @JvmStatic
    fun hopId(settings: GeneratorSettings): Long = when (settings.exitThrough) {
        ExitThrough.VPNGATE -> VpnGateHop.PROFILE_ID
        else -> WarpHop.PROFILE_ID
    }

    /** exitProfile: the outbound of the active exit, null while none wraps. */
    @JvmStatic
    fun outbound(settings: GeneratorSettings, reads: ProfileProvider): Outbound? = when (settings.exitThrough) {
        ExitThrough.WARP -> WarpHop.outbound(settings)
        ExitThrough.VPNGATE -> VpnGateHop.outbound(settings, reads)
        else -> null
    }

    /** ExitName (ExitThrough.h): what route decisions name the exit's `proxy` tag. */
    @JvmStatic
    fun name(settings: GeneratorSettings): String = when (settings.exitThrough) {
        ExitThrough.WARP -> "WARP"
        ExitThrough.VPNGATE -> "VPN Gate"
        else -> ""
    }

    /** exitError (generate_profiles.cpp): why the active exit cannot run, "" when it can. */
    @JvmStatic
    fun error(settings: GeneratorSettings, reads: ProfileProvider): String = when (settings.exitThrough) {
        ExitThrough.WARP -> if (WarpHop.missing(settings)) WarpHop.MISSING_ERROR else ""
        ExitThrough.VPNGATE -> if (VpnGateHop.missing(settings, reads)) VpnGateHop.MISSING_ERROR else ""
        else -> ""
    }
}