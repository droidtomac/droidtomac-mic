package com.droidmic.android.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.droidmic.android.R
import com.droidmic.android.databinding.ItemDiscoveredMacBinding
import com.droidmic.android.model.DiscoveredMac

class DiscoveredMacAdapter(
    private val onSelectMac: (DiscoveredMac) -> Unit,
) : ListAdapter<DiscoveredMac, DiscoveredMacAdapter.ViewHolder>(DiffCallback) {

    private var selectedEndpoint: String? = null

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
                notifyItemChanged(i, PAYLOAD_SELECTION)
            }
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
        if (payloads.contains(PAYLOAD_SELECTION)) {
            holder.bindSelection(getItem(position))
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
            bindSelection(mac)
            binding.root.setOnClickListener { onSelectMac(mac) }
        }

        fun bindSelection(mac: DiscoveredMac) {
            val context = binding.root.context
            val isSelected = mac.endpoint == selectedEndpoint
            binding.textMacName.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (isSelected) R.color.ink_primary else R.color.ink_secondary,
                ),
            )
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
        private const val PAYLOAD_SELECTION = "selection"
    }
}
