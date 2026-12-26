package com.droidtomac.mic.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Real-time Wi-Fi transport monitor backed by [ConnectivityManager].
 *
 * Uses a [NetworkRequest] scoped to [NetworkCapabilities.TRANSPORT_WIFI] (without requiring
 * public internet capability, so local-only Wi-Fi routers are recognized as connected) and
 * cleanly registers/unregisters in [start]/[stop].
 */
class WifiStatusMonitor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val lock = Any()
    private val wifiNetworks = HashSet<Network>()
    private var activeCallback: ConnectivityManager.NetworkCallback? = null

    private val _isWifiConnected = MutableStateFlow(queryActiveNetworkWifi())
    val isWifiConnected: StateFlow<Boolean> = _isWifiConnected.asStateFlow()

    fun start() {
        synchronized(lock) {
            if (activeCallback != null) return
            wifiNetworks.clear()
            _isWifiConnected.value = queryActiveNetworkWifi()

            val cm = connectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        if (activeCallback !== this) return
                        wifiNetworks.add(network)
                        publishLocked(true)
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    synchronized(lock) {
                        if (activeCallback !== this) return
                        if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            wifiNetworks.add(network)
                        } else {
                            wifiNetworks.remove(network)
                        }
                        publishLocked(wifiNetworks.isNotEmpty() || queryActiveNetworkWifi())
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        if (activeCallback !== this) return
                        wifiNetworks.remove(network)
                        publishLocked(wifiNetworks.isNotEmpty() || queryActiveNetworkWifi(excluding = network))
                    }
                }

                override fun onUnavailable() {
                    synchronized(lock) {
                        if (activeCallback !== this) return
                        if (wifiNetworks.isEmpty()) {
                            publishLocked(false)
                        }
                    }
                }
            }

            activeCallback = callback
            runCatching {
                cm.registerNetworkCallback(request, callback)
            }.onFailure {
                activeCallback = null
                publishLocked(queryActiveNetworkWifi())
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            val callback = activeCallback ?: return
            activeCallback = null
            wifiNetworks.clear()
            runCatching {
                connectivityManager?.unregisterNetworkCallback(callback)
            }
        }
    }

    fun refresh() {
        synchronized(lock) {
            publishLocked(wifiNetworks.isNotEmpty() || queryActiveNetworkWifi())
        }
    }

    private fun queryActiveNetworkWifi(excluding: Network? = null): Boolean {
        val cm = connectivityManager ?: return false
        return runCatching {
            val active = cm.activeNetwork ?: return false
            if (excluding != null && active == excluding) return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrDefault(false)
    }

    private fun publishLocked(connected: Boolean) {
        if (_isWifiConnected.value != connected) {
            _isWifiConnected.value = connected
        }
    }
}
