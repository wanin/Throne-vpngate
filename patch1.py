import io, sys, pathlib

root = pathlib.Path('/home/user/tfa/app/src/main/java/io/nekohasekai/sagernet')

def patch(path, pairs):
    p = root / path
    s = p.read_text(encoding='utf-8')
    for old, new in pairs:
        if old not in s:
            print('MISS %s :: %s' % (path, old[:70]))
            sys.exit(1)
        if s.count(old) != 1:
            print('DUP %s :: %s (%d)' % (path, old[:70], s.count(old)))
            sys.exit(1)
        s = s.replace(old, new)
    p.write_text(s, encoding='utf-8')
    print('OK', path)

# 1. GeneratorSettings: enum + field
patch('outbound/config/GeneratorSettings.kt', [
    ("""    /** exit_through: what proxied traffic finally leaves through. */
    val exitThrough: ExitThrough = ExitThrough.SERVER,
""",
     """    /** exit_through: what proxied traffic finally leaves through. */
    val exitThrough: ExitThrough = ExitThrough.SERVER,

    /** vpngate_exit_id: the OpenVPN profile used as the VPN Gate exit, -1 while none is selected. */
    val vpnGateExitId: Long = -1L,
"""),
    ("""    SERVER("server", 0L, ""),
    WARP("warp", WarpHop.PROFILE_ID, "Cloudflare WARP");""",
     """    SERVER("server", 0L, ""),
    WARP("warp", WarpHop.PROFILE_ID, "Cloudflare WARP"),
    VPNGATE("vpngate", VpnGateHop.PROFILE_ID, "VPN Gate");"""),
])

# 2. ConfigGenerator
patch('outbound/config/ConfigGenerator.kt', [
    ("ChainBuilder(reads, buildContext, state, ExitHop.outbound(settings))",
     "ChainBuilder(reads, buildContext, state, ExitHop.outbound(settings, reads), ExitHop.hopId(settings))"),
    ("val exitRefusal = ExitHop.error(settings)",
     "val exitRefusal = ExitHop.error(settings, reads)"),
    ("if (warpWrap) hopIds.add(0, WarpHop.PROFILE_ID)",
     "if (warpWrap) hopIds.add(0, ExitHop.hopId(settings))"),
    ("if (warpWrap) exitIds.add(WarpHop.PROFILE_ID)",
     "if (warpWrap) exitIds.add(ExitHop.hopId(settings))"),
    ("            if (id == WarpHop.PROFILE_ID) continue",
     "            if (id == ExitHop.hopId(settings)) continue"),
    ("val onlyWarp = exitIds == listOf(WarpHop.PROFILE_ID)",
     "val onlyWarp = exitIds == listOf(ExitHop.hopId(settings))"),
    ("""                listOf(WarpHop.PROFILE_ID), Tags.MAIN_CHAIN_PREFIX, includeProxy = true,""",
     """                listOf(ExitHop.hopId(settings)), Tags.MAIN_CHAIN_PREFIX, includeProxy = true,"""),
])

# 3. ChainBuilder: exit hop id parameter
patch('outbound/config/ChainBuilder.kt', [
    ("""    private val warp: Outbound? = null,
) {""",
     """    private val warp: Outbound? = null,
    /** The synthetic hop id [warp] stands for: WarpHop.PROFILE_ID, or VpnGateHop.PROFILE_ID for a VPN Gate exit. */
    private val exitHopId: Long = WarpHop.PROFILE_ID,
) {"""),
    ("            if (id == WarpHop.PROFILE_ID) {",
     "            if (id == exitHopId) {"),
])

# 4. SettingsRegistry: new key
patch('database/SettingsRegistry.kt', [
    ("""    /** The WARP switch exit_through replaced. */""",
     """    /** vpngate_exit_id: the OpenVPN profile standing in for the exit while exit_through is "vpngate". */
    @JvmField val VPNGATE_EXIT_ID = long("vpngate_exit_id", -1L)

    /** The WARP switch exit_through replaced. */"""),
])

# 5. DataStore
patch('database/DataStore.kt', [
    ("""    /** WARP is the exit (the desktop's former enable_warp). */
    val isWarpExit: Boolean get() = exitThrough == ExitThrough.WARP""",
     """    /** vpngate_exit_id: the profile the VPN Gate exit dials through, -1 while none is chosen. */
    var vpnGateExitId: Long
        get() = SettingsRegistry.VPNGATE_EXIT_ID.read(configurationStore)
        set(value) = SettingsRegistry.VPNGATE_EXIT_ID.write(configurationStore, value)

    /** WARP is the exit (the desktop's former enable_warp). */
    val isWarpExit: Boolean get() = exitThrough == ExitThrough.WARP"""),
])

# 6. SettingsMapper
patch('database/SettingsMapper.kt', [
    ("            exitThrough = DataStore.exitThrough,",
     "            exitThrough = DataStore.exitThrough,\n            vpnGateExitId = DataStore.vpnGateExitId,"),
])

print('all patched')