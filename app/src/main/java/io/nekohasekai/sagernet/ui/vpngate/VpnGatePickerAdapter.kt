package io.nekohasekai.sagernet.ui.vpngate

import android.content.Context
import android.graphics.Color
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.RadioButton
import android.widget.TextView
import io.nekohasekai.sagernet.R

/**
 * The VPN Gate picker as a country tree. A closed list shows one row per country with how many nodes it holds and a
 * triangle; opening it lists the nodes inside, one row each with the latency and the address.
 */
class VpnGatePickerAdapter(
    private val context: Context,
    private var groups: List<Group>,
    selectedId: Long,
    private val autoSelected: Boolean = false,
    private val autoPing: Int = 0,
) : BaseAdapter() {

    class Node(
        @JvmField val id: Long,
        @JvmField val address: String,
        @JvmField val ping: Int,
    )

    class Group(
        @JvmField val country: String,
        @JvmField val nodes: List<Node>,
    )

    private class Row(
        @JvmField val group: Group?,
        @JvmField val node: Node?,
        @JvmField val auto: Boolean = false,
    ) {
        val isGroup: Boolean get() = group != null
    }

    private val expanded = LinkedHashSet<String>()
    private val rows = ArrayList<Row>()

    /** The node the exit is set to, marked with the radio dot inside its country. */
    private var selected: Long = selectedId

    init {
        // Open the country holding the current node, so the choice keeps being visible after a reopen.
        groups.firstOrNull { group -> group.nodes.any { it.id == selectedId } }
            ?.let { expanded.add(it.country) }
        rebuild()
    }

    /** Nodes with a latency, for the title. */
    val availableCount: Int get() = groups.sumOf { group -> group.nodes.count { it.ping > 0 } }

    /** Every listed node, measured or not: a silent node stays in the list as untested. */
    val totalCount: Int get() = groups.sumOf { group -> group.nodes.size }

    private fun rebuild() {
        rows.clear()
        // The auto row stays on top: the exit follows the fastest node of the list instead of one fixed pick.
        rows.add(Row(null, null, auto = true))
        for (group in groups) {
            rows.add(Row(group, null))
            if (expanded.contains(group.country)) {
                for (node in group.nodes) rows.add(Row(null, node))
            }
        }
    }

    /** The node on that row, null for a country row. */
    fun nodeAt(position: Int): Node? = rows.getOrNull(position)?.node

    /**
     * Rebuilds the list from a fresh node set (after a latency sweep), keeping the countries the user had opened.
     * The dialog stays open; only the rows inside it are refreshed.
     */
    fun refresh(groups: List<Group>, selectedId: Long = selected) {
        val kept = expanded.intersect(groups.map { it.country }.toSet())
        this.groups = groups
        this.selected = selectedId
        expanded.clear()
        expanded.addAll(kept)
        rebuild()
        notifyDataSetChanged()
    }

    /** True for the "follow the fastest node" row on top of the list. */
    fun isAuto(position: Int): Boolean = rows.getOrNull(position)?.auto == true

    /** Opens or closes the country on that row; false when the row is a node. */
    fun toggle(position: Int): Boolean {
        val group = rows.getOrNull(position)?.group ?: return false
        if (!expanded.remove(group.country)) expanded.add(group.country)
        rebuild()
        notifyDataSetChanged()
        return true
    }

    override fun getCount(): Int = rows.size

    override fun getItem(position: Int): Any = rows[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getViewTypeCount(): Int = 3

    override fun getItemViewType(position: Int): Int = when {
        rows[position].auto -> 2
        rows[position].isGroup -> 0
        else -> 1
    }

    override fun isEnabled(position: Int): Boolean = true

    override fun areAllItemsEnabled(): Boolean = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = rows[position]
        return when {
            row.auto -> bindAuto(convertView, parent)
            row.isGroup -> bindGroup(row.group!!, convertView, parent)
            else -> bindNode(row.node!!, convertView, parent)
        }
    }

    private fun bindAuto(convertView: View?, parent: ViewGroup?): View {
        val view = convertView?.takeIf { it.findViewById<RadioButton>(R.id.autoChecked) != null }
            ?: LayoutInflater.from(context).inflate(R.layout.vpngate_auto_item, parent, false)
        view.findViewById<RadioButton>(R.id.autoChecked).isChecked = autoSelected
        view.findViewById<TextView>(R.id.autoTitle).text = context.getString(R.string.vpngate_auto_title)
        view.findViewById<TextView>(R.id.autoSummary).text = if (autoPing > 0) {
            context.getString(R.string.vpngate_auto_summary_ms, autoPing)
        } else {
            context.getString(R.string.vpngate_auto_summary)
        }
        return view
    }

    private fun bindGroup(group: Group, convertView: View?, parent: ViewGroup?): View {
        val view = convertView?.takeIf { it.findViewById<TextView>(R.id.groupArrow) != null }
            ?: LayoutInflater.from(context).inflate(R.layout.vpngate_country_item, parent, false)
        view.findViewById<TextView>(R.id.groupArrow).text =
            if (expanded.contains(group.country)) "▾" else "▸"
        view.findViewById<TextView>(R.id.groupTitle).text = group.country
        view.findViewById<TextView>(R.id.groupCount).text =
            context.getString(R.string.vpngate_group_count, group.nodes.size)
        return view
    }

    private fun bindNode(node: Node, convertView: View?, parent: ViewGroup?): View {
        val view = convertView?.takeIf { it.findViewById<RadioButton>(R.id.nodeChecked) != null }
            ?: LayoutInflater.from(context).inflate(R.layout.vpngate_node_item, parent, false)
        val radio = view.findViewById<RadioButton>(R.id.nodeChecked)
        radio.isChecked = node.id == selected
        view.findViewById<TextView>(R.id.nodeTitle).text = node.address
        view.findViewById<TextView>(R.id.nodeLatency).text = latencyText(node.ping)
        return view
    }

    /** The latency as it is styled in the list: green under 200ms, yellow above it, grey when it was never measured. */
    private fun latencyText(ping: Int): CharSequence {
        val text = if (ping > 0) "${ping}ms" else context.getString(R.string.vpngate_latency_unknown)
        val color = when {
            ping <= 0 -> "#9E9E9E"
            ping < 200 -> "#4CAF50"
            else -> "#FFC107"
        }
        return SpannableString(text).apply {
            setSpan(
                ForegroundColorSpan(Color.parseColor(color)),
                0,
                text.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }
}