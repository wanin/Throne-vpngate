import sys, pathlib

base = pathlib.Path('/home/user/tfa/app/src/main')

def patch(rel, pairs):
    p = base / rel
    s = p.read_text(encoding='utf-8')
    for old, new in pairs:
        if s.count(old) != 1:
            print('BAD(%d) %s :: %s' % (s.count(old), rel, old[:60]))
            sys.exit(1)
        s = s.replace(old, new)
    p.write_text(s, encoding='utf-8')
    print('OK', rel)

kt = 'java/io/nekohasekai/sagernet/ui/settings/WarpSettingsScreen.kt'

patch(kt, [
    # imports
    ("import android.content.Context\n",
     "import android.content.Context\nimport android.content.Intent\n"),
    ("import androidx.lifecycle.lifecycleScope\n",
     "import androidx.activity.result.contract.ActivityResultContracts\nimport androidx.lifecycle.lifecycleScope\n"),
    ("import io.nekohasekai.sagernet.database.SettingValidators\n",
     "import io.nekohasekai.sagernet.database.ProxyEntity\nimport io.nekohasekai.sagernet.database.SettingValidators\n"),
    ("import io.nekohasekai.sagernet.ui.profile.ProfileSettingsActivity\n",
     "import io.nekohasekai.sagernet.ui.ProfileSelectActivity\nimport io.nekohasekai.sagernet.ui.profile.ProfileSettingsActivity\nimport io.nekohasekai.sagernet.ui.vpngate.VpnGateFetcher\n"),
    # fields + helpers
    ("""    private var amneziaPending = false
    private var amneziaError = ""
""",
     """    private var amneziaPending = false
    private var amneziaError = ""

    /** The node picker of the VPN Gate exit: any stored profile can be the exit, usually a VPN Gate OpenVPN one. */
    private val pickVpnGateNode =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
            val id = result.data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
            if (id <= 0) return@registerForActivityResult
            DataStore.vpnGateExitId = id
            syncVpnGateRows()
            if (DataStore.exitThrough == ExitThrough.VPNGATE) reloadIfEnabled()
        }

    /** The VPN Gate rows follow exit_through: they only act while VPN Gate is the exit. */
    private fun syncVpnGateRows() {
        val toggle = findPreference<SwitchPreference>(KEY_VPNGATE_ENABLED) ?: return
        val pick = findPreference<Preference>(KEY_VPNGATE_PICK) ?: return
        val refresh = findPreference<Preference>(KEY_VPNGATE_REFRESH) ?: return
        val enabled = DataStore.exitThrough == ExitThrough.VPNGATE
        toggle.isChecked = enabled
        pick.isEnabled = enabled
        refresh.isEnabled = enabled
        val id = DataStore.vpnGateExitId
        val name = if (id > 0) ProxyEntity.getById(id)?.displayName() else null
        if (id > 0 && name == null) DataStore.vpnGateExitId = -1L
        pick.summary = name ?: getString(R.string.vpngate_none_selected)
    }
"""),
    # bind() additions, right before the WARP field groups
    ("        val wireGuard = pref<PreferenceCategory>(KEY_WIREGUARD)\n",
     """        // The VPN Gate exit: the same slot as WARP, dialed through the selected subscription node.
        pref<SwitchPreference>(KEY_VPNGATE_ENABLED).setOnPreferenceChangeListener { _, newValue ->
            val enable = newValue as Boolean
            DataStore.exitThrough = if (enable) ExitThrough.VPNGATE else ExitThrough.SERVER
            if (DataStore.serviceState.started) SagerNet.reloadService()
            if (enable && DataStore.vpnGateExitId <= 0) toast(R.string.vpngate_none_selected)
            syncVpnGateRows()
            true
        }
        pref<Preference>(KEY_VPNGATE_PICK).setOnPreferenceClickListener {
            pickVpnGateNode.launch(Intent(requireContext(), ProfileSelectActivity::class.java))
            true
        }
        val refreshVpnGate = pref<Preference>(KEY_VPNGATE_REFRESH)
        refreshVpnGate.setOnPreferenceClickListener {
            refreshVpnGate.isEnabled = false
            refreshVpnGate.summary = getString(R.string.vpngate_refreshing)
            lifecycleScope.launch {
                try {
                    val result = VpnGateFetcher.refresh()
                    refreshVpnGate.summary = getString(R.string.vpngate_refreshed, result.added, result.total)
                } catch (t: Throwable) {
                    refreshVpnGate.summary = t.readableMessage
                } finally {
                    refreshVpnGate.isEnabled = DataStore.exitThrough == ExitThrough.VPNGATE
                }
            }
            true
        }
        syncVpnGateRows()

        val wireGuard = pref<PreferenceCategory>(KEY_WIREGUARD)
"""),
    # exitLabel
    ("""            ExitThrough.SERVER -> context.getString(R.string.exit_server)
            ExitThrough.WARP -> exit.displayName""",
     """            ExitThrough.SERVER -> context.getString(R.string.exit_server)
            ExitThrough.WARP -> exit.displayName
            ExitThrough.VPNGATE -> exit.displayName"""),
    # keys
    ('        private const val KEY_GENERATE = "warpGenerate"',
     '        private const val KEY_GENERATE = "warpGenerate"\n'
     '        private const val KEY_VPNGATE_ENABLED = "vpngateEnabled"\n'
     '        private const val KEY_VPNGATE_PICK = "vpngatePick"\n'
     '        private const val KEY_VPNGATE_REFRESH = "vpngateRefresh"'),
])

# settings page rows
patch('res/xml/settings_warp.xml', [
    ("""    <moe.matsuri.nb4a.ui.SimpleMenuPreference
        app:entries="@array/warp_mode_entries\"""",
     """    <PreferenceCategory
        app:key="vpngateExit"
        app:title="@string/vpngate_exit">
        <SwitchPreference
            app:icon="@drawable/baseline_public_24"
            app:key="vpngateEnabled"
            app:persistent="false"
            app:title="@string/vpngate_enable"
            app:summary="@string/vpngate_enable_sum" />
        <Preference
            app:icon="@drawable/baseline_public_24"
            app:key="vpngatePick"
            app:persistent="false"
            app:title="@string/vpngate_pick" />
        <Preference
            app:icon="@drawable/ic_baseline_refresh_24"
            app:key="vpngateRefresh"
            app:persistent="false"
            app:title="@string/vpngate_refresh"
            app:summary="@string/vpngate_refresh_sum" />
    </PreferenceCategory>

    <moe.matsuri.nb4a.ui.SimpleMenuPreference
        app:entries="@array/warp_mode_entries\""""),
])

# strings
patch('res/values/strings.xml', [
    ("""    <string name="exit_through">Exit through</string>""",
     """    <string name="exit_through">Exit through</string>
    <string name="vpngate_exit">VPN Gate exit</string>
    <string name="vpngate_enable">Use VPN Gate as the exit</string>
    <string name="vpngate_enable_sum">Off by default. Turn it on and pick a node: while a subscription node is connected, traffic leaves through that node and then the VPN Gate home line.</string>
    <string name="vpngate_pick">VPN Gate node</string>
    <string name="vpngate_none_selected">No node selected yet</string>
    <string name="vpngate_refresh">Refresh the node list</string>
    <string name="vpngate_refresh_sum">Pulls the public VPN Gate list through the running proxy and adds the nodes this app does not have yet. Connect a subscription node first.</string>
    <string name="vpngate_refreshing">Fetching the VPN Gate list…</string>
    <string name="vpngate_refreshed">%1$d new nodes added, %2$d in the list</string>"""),
])

print('done')