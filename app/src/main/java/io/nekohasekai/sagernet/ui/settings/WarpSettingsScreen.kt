package io.nekohasekai.sagernet.ui.settings

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.app.Dialog
import android.util.AttributeSet
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceDataStore
import androidx.preference.SwitchPreference
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingValidators
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.ktx.needReload
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import io.nekohasekai.sagernet.outbound.config.ExitThrough
import io.nekohasekai.sagernet.ui.profile.ProfileSettingsActivity
import io.nekohasekai.sagernet.ui.vpngate.VpnGateFetcher
import io.nekohasekai.sagernet.ui.vpngate.VpnGateStore
import io.nekohasekai.sagernet.ui.vpngate.VpnGatePickerAdapter
import io.nekohasekai.sagernet.ui.warp.WarpClient
import io.nekohasekai.sagernet.ui.warp.WarpGenerate
import io.nekohasekai.sagernet.validation.Validation
import kotlinx.coroutines.launch
import moe.matsuri.nb4a.ui.SimpleMenuPreference

/**
 * Routing Settings › Exit: the desktop Exit tab (dialog_manage_routes.cpp), saved as it is edited: exit_through and the
 * WARP settings, which only shape the generated config while WARP is the exit.
 */
class WarpSettingsFragment : SettingsScreenFragment(R.xml.settings_warp) {

    private var amneziaPending = false
    private var amneziaError = ""

    /** The VPN Gate rows follow exit_through: they only act while VPN Gate is the exit. */
    private fun syncVpnGateRows() {
        val toggle = findPreference<SwitchPreference>(KEY_VPNGATE_ENABLED) ?: return
        val pick = findPreference<Preference>(KEY_VPNGATE_PICK) ?: return
        val refresh = findPreference<Preference>(KEY_VPNGATE_REFRESH) ?: return
        val enabled = DataStore.exitThrough == ExitThrough.VPNGATE
        toggle.isChecked = enabled
        pick.isEnabled = true
        refresh.isEnabled = true
        val id = DataStore.vpnGateExitId
        val node = if (VpnGateStore.valid(id)) VpnGateStore.find(id) else null
        if (VpnGateStore.valid(id) && node == null) DataStore.vpnGateExitId = 0L
        pick.summary = when {
            node == null -> getString(R.string.vpngate_none_selected)
            node.ping > 0 -> "${node.name} · ${node.ping}ms"
            else -> node.name
        }
    }

    override fun beforeInflate() {
        VpnGateFetcher.ensureOwnPings()
        // The exit row reads exit_through as it is inflated.
        DataStore.migrateLegacyExit()
    }

    override fun bind() {
        if (DataStore.exitThrough == ExitThrough.VPNGATE && !VpnGateStore.valid(DataStore.vpnGateExitId)) {
            // The exit needs a node of the stored list, or no config can be built. A rebuilt or refreshed list hands
            // the exit the automatic pick instead of quietly turning the switch off; only an empty list falls back.
            val pick = VpnGateFetcher.autoPick(VpnGateFetcher.storedNodes())
            if (pick != null) {
                DataStore.vpnGateExitId = pick.id
            } else {
                DataStore.exitThrough = ExitThrough.SERVER
            }
        }
        val exit = pref<SimpleMenuPreference>(SettingsRegistry.EXIT_THROUGH.key)
        exit.entries = ExitThrough.entries.map { exitLabel(requireContext(), it) }.toTypedArray()
        exit.entryValues = ExitThrough.entries.map { it.value }.toTypedArray()
        exit.summaryProvider = Preference.SummaryProvider<SimpleMenuPreference> {
            exitLabel(requireContext(), ExitThrough.of(it.value))
        }
        exit.setOnPreferenceChangeListener { _, newValue ->
            val chosen = ExitThrough.of(newValue as String)
            if (newValue != exit.value) {
                // Stored before the reload reads it; returning true stores it again.
                DataStore.exitThrough = chosen
                if (DataStore.serviceState.started) SagerNet.reloadService()
            }
            if (chosen == ExitThrough.WARP && !WarpClient.isGenerated()) toast(R.string.warp_not_generated)
            true
        }

        // The VPN Gate exit: the same slot as WARP, dialed through the selected subscription node.
        fun applyVpnGateExit() {
            DataStore.exitThrough = ExitThrough.VPNGATE
            if (DataStore.serviceState.started) SagerNet.reloadService()
            syncVpnGateRows()
        }
        // The picker lists every stored node by country, lowest latency first inside a country. Each row is two
        // lines: the country, then the latency (green) and the address; the fastest node of the list is pinned on top.
        fun latencyOf(node: VpnGateFetcher.ProxySnapshot) =
            if (node.ping > 0) node.ping else Int.MAX_VALUE

        fun detailOf(node: VpnGateFetcher.ProxySnapshot): CharSequence {
            val address = node.name.substringAfter(" · ", "")
            val delay = if (node.ping > 0) "${node.ping}ms" else "未测"
            val text = if (address.isEmpty()) delay else "$delay · $address"
            // Under 200ms reads green, anything slower turns yellow, an untested node stays grey.
            val color = when {
                node.ping <= 0 -> "#9E9E9E"
                node.ping < 200 -> "#4CAF50"
                else -> "#FFC107"
            }
            return SpannableString(text).apply {
                setSpan(
                    ForegroundColorSpan(Color.parseColor(color)),
                    0,
                    delay.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        fun countryOf(node: VpnGateFetcher.ProxySnapshot): String =
            node.name.substringBefore(" · ")

        fun showVpnGatePicker(nodes: List<VpnGateFetcher.ProxySnapshot>, after: () -> Unit) {
            if (nodes.isEmpty()) return
            // The list is a tree: one row per country with its node count, the triangle opens the nodes inside.
            // Countries are ordered by how many nodes they hold, most first; ties fall back to the country name.
            fun buildGroups(list: List<VpnGateFetcher.ProxySnapshot>): List<VpnGatePickerAdapter.Group> =
                list.groupBy { countryOf(it) }.map { (country, members) ->
                    VpnGatePickerAdapter.Group(
                        country,
                        members.map { node ->
                            VpnGatePickerAdapter.Node(
                                node.id,
                                node.name.substringAfter(" · ", ""),
                                node.ping
                            )
                        }
                    )
                }.sortedWith(
                    compareByDescending<VpnGatePickerAdapter.Group> { it.nodes.size }
                        .thenBy { it.country }
                )
            var groups = buildGroups(nodes)
            // The auto row shows the latency of what automatic mode would actually pick (日本/韩国 first).
            val fastest = VpnGateFetcher.autoPick(nodes)
            val adapter = VpnGatePickerAdapter(
                requireContext(),
                groups,
                DataStore.vpnGateExitId,
                VpnGateFetcher.autoLowest(),
                fastest?.ping ?: 0
            )
            // A dialog of its own, built on a fixed-size card: folding a country then only changes the list inside
            // and can neither shrink the window to a single row nor leave the rest of the rows clipped.
            val dialog = Dialog(requireContext())
            dialog.setContentView(R.layout.dialog_vpngate_picker)
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val title = dialog.findViewById<TextView>(R.id.pickerTitle)
            title?.text = getString(R.string.vpngate_pick_title, adapter.totalCount, adapter.availableCount)
            val list = dialog.findViewById<ListView>(R.id.pickerList)
            list.adapter = adapter
            list.setOnItemClickListener { _, _, position, _ ->
                if (adapter.isAuto(position)) {
                    dialog.dismiss()
                    lifecycleScope.launch {
                        VpnGateFetcher.setAutoLowest(true)
                        // The picks carry synthetic negative ids, so "did it pick" is a range test, not > 0.
                        if (VpnGateStore.valid(VpnGateFetcher.applyAutoLowest())) {
                            after()
                        } else {
                            toast(R.string.vpngate_auto_empty)
                        }
                    }
                    return@setOnItemClickListener
                }
                val node = adapter.nodeAt(position)
                if (node == null) {
                    adapter.toggle(position)
                } else {
                    VpnGateFetcher.setAutoLowest(false)
                    DataStore.vpnGateExitId = node.id
                    dialog.dismiss()
                    after()
                }
            }
            dialog.findViewById<Button>(R.id.pickerCancel)?.setOnClickListener { dialog.dismiss() }
            val testBtn = dialog.findViewById<Button>(R.id.pickerTest)
            testBtn?.setOnClickListener {
                // Keep the picker open: the sweep only refreshes the rows inside it, instead of closing the dialog
                // and relying on a fragile reopen.
                testBtn.isEnabled = false
                testBtn.text = getString(R.string.vpngate_latency_testing)
                lifecycleScope.launch {
                    val measured = try {
                        VpnGateFetcher.measurePings()
                    } catch (t: Throwable) {
                        intArrayOf(0, 0)
                    }
                    toast(R.string.vpngate_latency_done, measured[0], measured[1])
                    if (VpnGateFetcher.autoLowest()) VpnGateFetcher.applyAutoLowest()
                    syncVpnGateRows()
                    groups = buildGroups(VpnGateFetcher.storedNodes())
                    adapter.refresh(groups, DataStore.vpnGateExitId)
                    title?.text = getString(R.string.vpngate_pick_title, adapter.totalCount, adapter.availableCount)
                    testBtn.isEnabled = true
                    testBtn.text = getString(R.string.vpngate_latency_test)
                }
            }
            dialog.setOnDismissListener { syncVpnGateRows() }
            dialog.show()
            dialog.window?.let { window ->
                val metrics = resources.displayMetrics
                window.setLayout(
                    (metrics.widthPixels * 0.92f).toInt(),
                    (metrics.heightPixels * 0.72f).toInt()
                )
            }
        }

        pref<SwitchPreference>(KEY_VPNGATE_ENABLED).setOnPreferenceChangeListener { _, newValue ->
            val enable = newValue as Boolean
            if (!enable) {
                DataStore.exitThrough = ExitThrough.SERVER
                if (DataStore.serviceState.started) SagerNet.reloadService()
                syncVpnGateRows()
                return@setOnPreferenceChangeListener true
            }
            if (VpnGateFetcher.autoLowest()) {
                lifecycleScope.launch {
                    if (VpnGateStore.valid(VpnGateFetcher.applyAutoLowest())) {
                        applyVpnGateExit()
                        syncVpnGateRows()
                    } else {
                        toast(R.string.vpngate_auto_empty)
                    }
                }
                return@setOnPreferenceChangeListener true
            }
            if (VpnGateStore.valid(DataStore.vpnGateExitId)) {
                applyVpnGateExit()
                return@setOnPreferenceChangeListener true
            }
            val nodes = VpnGateFetcher.storedNodes()
            if (nodes.isEmpty()) {
                // Nothing stored yet: keep the switch off and let the user refresh first.
                toast(R.string.vpngate_refresh_first)
                syncVpnGateRows()
                return@setOnPreferenceChangeListener false
            }
            showVpnGatePicker(nodes) { applyVpnGateExit() }
            false
        }
        pref<Preference>(KEY_VPNGATE_PICK).setOnPreferenceClickListener {
            val nodes = VpnGateFetcher.storedNodes()
            if (nodes.isEmpty()) {
                toast(R.string.vpngate_refresh_first)
                return@setOnPreferenceClickListener true
            }
            showVpnGatePicker(nodes) {
                syncVpnGateRows()
                if (DataStore.serviceState.started && DataStore.exitThrough == ExitThrough.VPNGATE) {
                    SagerNet.reloadService()
                }
            }
            true
        }
        val refreshVpnGate = pref<Preference>(KEY_VPNGATE_REFRESH)
        refreshVpnGate.setOnPreferenceClickListener {
            refreshVpnGate.isEnabled = false
            refreshVpnGate.summary = getString(R.string.vpngate_refreshing)
            lifecycleScope.launch {
                try {
                    if (!DataStore.serviceState.started) throw IOException(getString(R.string.vpngate_need_connect))
                    val result = VpnGateFetcher.refresh()
                    if (VpnGateFetcher.autoLowest()) {
                        // Automatic mode survives a refresh: the exit moves to the fastest node of the new list.
                        VpnGateFetcher.applyAutoLowest()
                    } else if (!VpnGateStore.valid(DataStore.vpnGateExitId)) {
                        // Preselect the automatic pick of the fresh list, so the switch works without a trip to the picker.
                        VpnGateFetcher.autoPick(VpnGateFetcher.storedNodes())
                            ?.let { DataStore.vpnGateExitId = it.id }
                    }
                    syncVpnGateRows()
                    refreshVpnGate.summary = when {
                        result.added <= 0 -> getString(R.string.vpngate_refreshed_none)
                        result.fromBuiltin ->
                            getString(R.string.vpngate_refreshed_builtin, result.added, result.total)
                        else -> getString(R.string.vpngate_refreshed, result.added, result.total)
                    }
                } catch (t: Throwable) {
                    refreshVpnGate.summary = t.readableMessage
                } finally {
                    refreshVpnGate.isEnabled = true
                }
            }
            true
        }
        val clearVpnGate = pref<Preference>(KEY_VPNGATE_CLEAR)
        clearVpnGate.setOnPreferenceClickListener {
            val count = VpnGateFetcher.storedNodes().size
            if (count <= 0) {
                toast(R.string.vpngate_clear_empty)
                return@setOnPreferenceClickListener true
            }
            MaterialAlertDialogBuilder(requireContext())
                .setMessage(getString(R.string.vpngate_clear_confirm, count))
                .setPositiveButton(R.string.vpngate_clear_action) { _, _ ->
                    lifecycleScope.launch {
                        val removed = try {
                            VpnGateFetcher.clearAll()
                        } catch (t: Throwable) {
                            0
                        }
                        // Nothing is left to exit through: the switch has to let go of the exit node as well.
                        DataStore.vpnGateExitId = 0
                        if (DataStore.exitThrough == ExitThrough.VPNGATE) {
                            DataStore.exitThrough = ExitThrough.SERVER
                            if (DataStore.serviceState.started) SagerNet.reloadService()
                        }
                        toast(R.string.vpngate_cleared, removed)
                        syncVpnGateRows()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
        syncVpnGateRows()

        val wireGuard = pref<PreferenceCategory>(KEY_WIREGUARD)
        val masque = pref<PreferenceCategory>(KEY_MASQUE)
        val mode = pref<SimpleMenuPreference>(SettingsRegistry.WARP_MODE.key)
        fun showMode(value: String?) {
            masque.isVisible = value == WarpClient.TUNNEL_MASQUE
            wireGuard.isVisible = !masque.isVisible
            if (value == WarpClient.MODE_AMNEZIA && DataStore.warpAmneziaPackets.isEmpty()) generateAmneziaPackets()
        }
        showMode(mode.value)
        mode.setOnPreferenceChangeListener { _, newValue ->
            showMode(newValue as String)
            reloadIfEnabled()
            true
        }
        validation.addRule(listOf(exit.key, mode.key), label = mode.title?.toString()) {
            when {
                ExitThrough.of(exit.value) != ExitThrough.WARP || mode.value != WarpClient.MODE_AMNEZIA -> ""
                DataStore.warpAmneziaPackets.isNotEmpty() -> ""
                amneziaPending -> getString(R.string.warp_amnezia_generating)
                else -> amneziaError.ifEmpty { getString(R.string.warp_amnezia_missing) }
            }
        }

        for (setting in listOf(
            SettingsRegistry.WARP_EP, SettingsRegistry.WARP_PRIVATE_KEY, SettingsRegistry.WARP_PUBLIC_KEY,
            SettingsRegistry.WARP_MASQUE_EP, SettingsRegistry.WARP_MASQUE_PRIVATE_KEY,
            SettingsRegistry.WARP_MASQUE_PEER_PUBLIC_KEY, SettingsRegistry.WARP_MASQUE_SNI,
        )) trimmedText(setting.key)
        for (setting in listOf(SettingsRegistry.WARP_PRIVATE_KEY, SettingsRegistry.WARP_MASQUE_PRIVATE_KEY)) {
            pref<EditTextPreference>(setting.key).summaryProvider = ProfileSettingsActivity.PasswordSummaryProvider
        }
        for (setting in listOf(
            SettingsRegistry.WARP_IFC_ADDRS, SettingsRegistry.WARP_RESERVED, SettingsRegistry.WARP_MASQUE_IFC_ADDRS,
        )) itemList(setting.key)

        val httpMode = pref<SimpleMenuPreference>(SettingsRegistry.WARP_MASQUE_HTTP_MODE.key)
        httpMode.setOnPreferenceChangeListener { _, _ ->
            reloadIfEnabled()
            true
        }

        pref<Preference>(KEY_GENERATE).setOnPreferenceClickListener { button ->
            val masqueMode = mode.value == WarpClient.TUNNEL_MASQUE
            val tunnelType = if (masqueMode) WarpClient.TUNNEL_MASQUE else WarpClient.TUNNEL_WIREGUARD
            val onPackets = if (mode.value == WarpClient.MODE_AMNEZIA) ::packetsGenerated else null
            WarpGenerate.generate(
                this, requireContext(), button, tunnelType, R.string.warp_generate_failed, onPackets,
            ) { fill(it, masqueMode) }
            true
        }

        // editWarpApiHosts (dialog_manage_routes.cpp): shows the default hosts while empty, saves normalised.
        val defaults = WarpClient.DEFAULT_API_HOSTS
        val hosts = pref<StringListPreference>(SettingsRegistry.WARP_API_HOSTS.key)
        hosts.dialogMessage = getString(R.string.warp_api_hosts_message, defaults.joinToString(", "))
        hosts.summaryProvider = Preference.SummaryProvider<StringListPreference> {
            if (it.text.isNullOrBlank()) {
                getString(R.string.setting_default_value, defaults.joinToString(", "))
            } else {
                LinesSummaryProvider(maxLines = 3).provideSummary(it)
            }
        }
        hosts.setOnBindEditTextListener { editText ->
            if (editText.text.isNullOrBlank()) editText.setText(defaults.joinToString("\n"))
            editText.setHorizontallyScrolling(true)
            editText.setSelection(editText.text.length)
        }
        hosts.setOnPreferenceChangeListener { _, newValue ->
            val entered = WarpClient.normalizeApiHosts(newValue as String?)
            // Saving the defaults verbatim would freeze them and miss later changes to the built-in list.
            hosts.text = (if (entered == defaults) emptyList() else entered).joinToString("\n")
            false
        }

        // editWarpAdvanced (dialog_manage_routes.cpp): the fallback delay only matters while the ClientHello is split.
        val fragment = pref<SwitchPreference>(SettingsRegistry.WARP_API_TLS_FRAGMENT.key)
        val fallbackDelay = pref<EditTextPreference>(SettingsRegistry.WARP_API_TLS_FRAGMENT_FALLBACK_DELAY.key)
        fallbackDelay.isEnabled = fragment.isChecked
        fragment.setOnPreferenceChangeListener { _, newValue ->
            fallbackDelay.isEnabled = newValue as Boolean
            validation.refresh()
            true
        }
        gateText(
            fallbackDelay.key, Validation.Rules.duration(), reload = false,
            invalid = R.string.invalid_duration, valid = SettingValidators::isDurationOrEmpty,
        )
        fallbackDelay.summaryProvider = DefaultSummaryProvider("500ms")
    }

    /** The fields of the generated mode (dialog_manage_routes.cpp:480-495), saved at once. */
    private fun fill(identity: WarpClient.Identity, masque: Boolean) {
        val addresses = identity.addresses.joinToString("\n")
        if (masque) {
            setText(SettingsRegistry.WARP_MASQUE_PRIVATE_KEY, identity.privateKey)
            setText(SettingsRegistry.WARP_MASQUE_PEER_PUBLIC_KEY, identity.peerPublicKey)
            setText(SettingsRegistry.WARP_MASQUE_EP, identity.endpoint)
            setText(SettingsRegistry.WARP_MASQUE_IFC_ADDRS, addresses)
        } else {
            setText(SettingsRegistry.WARP_PRIVATE_KEY, identity.privateKey)
            setText(SettingsRegistry.WARP_PUBLIC_KEY, identity.peerPublicKey)
            setText(SettingsRegistry.WARP_EP, identity.endpoint)
            setText(SettingsRegistry.WARP_IFC_ADDRS, addresses)
            setText(SettingsRegistry.WARP_RESERVED, identity.reserved.joinToString("\n"))
        }
        reloadIfEnabled()
    }

    /** generate_amnezia_packets (dialog_manage_routes.cpp): picking the amnezia mode without packets makes them. */
    private fun generateAmneziaPackets() {
        if (amneziaPending) return
        amneziaPending = true
        validation.refresh()
        lifecycleScope.launch {
            val result = WarpClient.generateCamouflage()
            amneziaPending = false
            packetsGenerated(result)
            if (result.isSuccess && DataStore.warpMode == WarpClient.MODE_AMNEZIA) reloadIfEnabled()
        }
    }

    /** New packets are saved at once; a failure keeps the old ones and is shown on the mode row. */
    private fun packetsGenerated(result: Result<List<String>>) {
        result.onSuccess { DataStore.warpAmneziaPackets = it }
        amneziaError = result.exceptionOrNull()?.readableMessage.orEmpty()
        validation.refresh()
    }

    private fun setText(setting: SettingsRegistry.Setting<*>, value: String) {
        pref<EditTextPreference>(setting.key).text = value
    }

    private fun reloadIfEnabled() {
        if (DataStore.isWarpExit) needReload()
    }

    private fun trimmedText(key: String) {
        val preference = pref<EditTextPreference>(key)
        preference.setOnPreferenceChangeListener { _, newValue ->
            val raw = newValue?.toString().orEmpty()
            val value = raw.trim()
            if (value != preference.text) reloadIfEnabled()
            if (value != raw) {
                preference.text = value
                return@setOnPreferenceChangeListener false
            }
            true
        }
    }

    /** One item per line; commas separate items too, as in the desktop's single-line fields. */
    private fun itemList(key: String) {
        val preference = pref<StringListPreference>(key)
        preference.setOnPreferenceChangeListener { _, newValue ->
            val text = newValue?.toString().orEmpty().split('\n', ',').map { it.trim() }.filter { it.isNotEmpty() }
                .joinToString("\n")
            if (text != preference.text) {
                preference.text = text
                reloadIfEnabled()
            }
            false
        }
    }

    companion object {
        private const val KEY_WIREGUARD = "warpWireGuard"
        private const val KEY_MASQUE = "warpMasque"
        private const val KEY_GENERATE = "warpGenerate"
        private const val KEY_VPNGATE_ENABLED = "vpngateEnabled"
        private const val KEY_VPNGATE_PICK = "vpngatePick"
        private const val KEY_VPNGATE_REFRESH = "vpngateRefresh"
        private const val KEY_VPNGATE_CLEAR = "vpngateClear"

        fun exitLabel(context: Context, exit: ExitThrough): String = when (exit) {
            ExitThrough.SERVER -> context.getString(R.string.exit_server)
            ExitThrough.WARP -> exit.displayName
            ExitThrough.VPNGATE -> exit.displayName
        }
    }
}

/**
 * The Settings › Routing row of the Exit screen, summarised as the exit, with the WARP mode while WARP is the exit;
 * the summary follows changes made elsewhere (the route quick switch toggles WARP).
 */
class WarpEntryPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs), OnPreferenceDataStoreChangeListener {

    override fun getSummary(): CharSequence {
        val exit = DataStore.exitThrough
        val label = WarpSettingsFragment.exitLabel(context, exit)
        return if (exit == ExitThrough.WARP) "$label · ${WarpClient.modeName(DataStore.warpMode)}" else label
    }

    override fun onAttached() {
        super.onAttached()
        DataStore.configurationStore.registerChangeListener(this)
    }

    override fun onDetached() {
        DataStore.configurationStore.unregisterChangeListener(this)
        super.onDetached()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key == SettingsRegistry.EXIT_THROUGH.key || key == SettingsRegistry.WARP_MODE.key) {
            runOnMainDispatcher { notifyChanged() }
        }
    }
}
