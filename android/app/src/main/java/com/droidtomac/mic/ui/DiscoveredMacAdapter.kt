package com.droidtomac.mic.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.droidtomac.mic.R
import com.droidtomac.mic.databinding.ItemDiscoveredMacBinding
import com.droidtomac.mic.model.DiscoveredMac

class DiscoveredMacAdapter(
    private val isTrustedMac: (DiscoveredMac) -> Boolean = { false },
    private val onForgetTrustedMac: (DiscoveredMac) -> Unit = {},
    private val onSelectMac: (DiscoveredMac) -> Unit,
) : ListAdapter<DiscoveredMac, DiscoveredMacAdapter.ViewHolder>(DiffCallback) {

    private var selectedEndpoint: String? = null
    private var actionsLocked: Boolean = false

    fun setSelectedEndpoint(host: String, port: String) {
        val next = if (host.isNotBlank() && port.isNotBlank()) "${host.trim()}:${port.trim()}" else null
        if (next == selectedEndpoint) return

        val previous = selectedEndpoint
        selectedEndpoint = next

        // Update only affected rows via payload to avoid full list redraw/flicker.
        val items = currentList
        for (i in items.indices) {
            val endpoint = items[i].endpoint
            if (endpoint == previous || endpoint == next) {
                notifyItemChanged(i, PAYLOAD_STATE)
            }
        }
    }

    fun setActionsLocked(locked: Boolean) {
        if (actionsLocked == locked) return
        actionsLocked = locked
        if (currentList.isNotEmpty()) {
            notifyItemRangeChanged(0, currentList.size, PAYLOAD_STATE)
        }
    }

    fun refreshTrustBadges() {
        if (currentList.isNotEmpty()) {
            notifyItemRangeChanged(0, currentList.size, PAYLOAD_STATE)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDiscoveredMacBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_STATE)) {
            holder.bindState(getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class ViewHolder(
        private val binding: ItemDiscoveredMacBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(mac: DiscoveredMac) {
            binding.textMacName.text = mac.displayName
            binding.textMacEndpoint.text = mac.endpoint
            bindState(mac)
            binding.root.setOnClickListener { onSelectMac(mac) }
            binding.buttonForgetMac.setOnClickListener { onForgetTrustedMac(mac) }
        }

        fun bindState(mac: DiscoveredMac) {
            val context = binding.root.context
            val isSelected = mac.endpoint == selectedEndpoint
            val isTrusted = isTrustedMac(mac)

            binding.textMacName.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (isSelected) R.color.ink_primary else R.color.ink_secondary,
                ),
            )
            binding.iconMacTrusted.visibility = if (isTrusted) View.VISIBLE else View.GONE
            binding.buttonForgetMac.visibility = if (isTrusted && !actionsLocked) View.VISIBLE else View.GONE
            binding.iconMacSelected.visibility = if (isSelected) View.VISIBLE else View.GONE
            binding.root.isSelected = isSelected
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DiscoveredMac>() {
        override fun areItemsTheSame(oldItem: DiscoveredMac, newItem: DiscoveredMac): Boolean =
            oldItem.serviceName == newItem.serviceName

        override fun areContentsTheSame(oldItem: DiscoveredMac, newItem: DiscoveredMac): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val PAYLOAD_STATE = "state"
    }
}
