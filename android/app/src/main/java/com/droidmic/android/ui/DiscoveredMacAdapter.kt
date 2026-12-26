package com.droidmic.android.ui

import android.content.res.ColorStateList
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
import kotlin.math.roundToInt

class DiscoveredMacAdapter(
    private val onSelectMac: (DiscoveredMac) -> Unit,
) : ListAdapter<DiscoveredMac, DiscoveredMacAdapter.ViewHolder>(DiffCallback) {

    private var selectedEndpoint: String? = null

    fun setSelectedEndpoint(host: String, port: String) {
        val next = if (host.isNotBlank() && port.isNotBlank()) "${host.trim()}:${port.trim()}" else null
        if (next != selectedEndpoint) {
            selectedEndpoint = next
            notifyDataSetChanged()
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

    inner class ViewHolder(
        private val binding: ItemDiscoveredMacBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val defaultCardBg: ColorStateList = binding.cardMacItem.cardBackgroundColor

        fun bind(mac: DiscoveredMac) {
            val context = binding.root.context
            val density = context.resources.displayMetrics.density
            val isSelected = mac.endpoint == selectedEndpoint
            binding.textMacName.text = mac.displayName
            binding.textMacEndpoint.text = context.getString(
                R.string.mac_endpoint_fmt,
                mac.endpoint,
                mac.sampleRate / 1000,
            )
            binding.textMacSelectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            binding.root.isSelected = isSelected

            val strokeColor = if (isSelected) {
                ContextCompat.getColor(context, R.color.brand_primary)
            } else {
                ContextCompat.getColor(context, R.color.meter_track)
            }
            binding.cardMacItem.strokeColor = strokeColor
            binding.cardMacItem.strokeWidth = ((if (isSelected) 2f else 1f) * density).roundToInt().coerceAtLeast(1)
            if (isSelected) {
                binding.cardMacItem.setCardBackgroundColor(
                    ContextCompat.getColor(context, R.color.mac_card_selected_bg),
                )
            } else {
                binding.cardMacItem.setCardBackgroundColor(defaultCardBg)
            }
            binding.root.setOnClickListener { onSelectMac(mac) }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<DiscoveredMac>() {
        override fun areItemsTheSame(oldItem: DiscoveredMac, newItem: DiscoveredMac): Boolean =
            oldItem.serviceName == newItem.serviceName

        override fun areContentsTheSame(oldItem: DiscoveredMac, newItem: DiscoveredMac): Boolean =
            oldItem == newItem
    }
}
