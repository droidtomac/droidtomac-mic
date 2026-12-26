package com.droidmic.android.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.droidmic.android.model.DiscoveredMac
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Discovers DroidMic macOS receivers advertising `_droidmic._udp.` via Android [NsdManager].
 */
class MdnsMacDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val _discoveredMacs = MutableStateFlow<List<DiscoveredMac>>(emptyList())
    val discoveredMacs: StateFlow<List<DiscoveredMac>> = _discoveredMacs.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private val lock = Any()
    private val macsByServiceName = LinkedHashMap<String, DiscoveredMac>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolveInFlight = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // API 34+ active ServiceInfoCallback registrations keyed by serviceName
    private val serviceInfoCallbacks = LinkedHashMap<String, Any>()
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DroidMic-NsdCallback").apply { isDaemon = true }
    }

    fun start() {
        synchronized(lock) {
            if (discoveryListener != null) return
            acquireMulticastLock()
            val listener = createDiscoveryListener()
            discoveryListener = listener
            try {
                nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (_: Throwable) {
                discoveryListener = null
                _isDiscovering.value = false
                releaseMulticastLock()
            }
        }
    }

    fun restart() {
        stop()
        start()
    }

    fun stop() {
        synchronized(lock) {
            val listener = discoveryListener
            discoveryListener = null
            if (listener != null) {
                runCatching { nsdManager.stopServiceDiscovery(listener) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                unregisterAllServiceInfoCallbacksLocked()
            }
            resolveQueue.clear()
            resolveInFlight = false
            macsByServiceName.clear()
            _discoveredMacs.value = emptyList()
            _isDiscovering.value = false
            releaseMulticastLock()
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("DroidMic:mDNS")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    private fun createDiscoveryListener(): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _isDiscovering.value = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!matchesServiceType(serviceInfo.serviceType)) return
                synchronized(lock) {
                    if (discoveryListener == null) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        registerServiceInfoCallbackApi34Locked(serviceInfo)
                    } else {
                        enqueueLegacyResolveLocked(serviceInfo)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    val key = serviceInfo.serviceName
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        unregisterServiceInfoCallbackApi34Locked(key)
                    }
                    if (macsByServiceName.remove(key) != null) {
                        publishSnapshotLocked()
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _isDiscovering.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stop()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isDiscovering.value = false
            }
        }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerServiceInfoCallbackApi34Locked(serviceInfo: NsdServiceInfo) {
        val name = serviceInfo.serviceName
        if (serviceInfoCallbacks.containsKey(name)) return

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                synchronized(lock) {
                    serviceInfoCallbacks.remove(name)
                }
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val host = DiscoveredMac.selectPreferredHost(updatedInfo.hostAddresses) ?: return
                val port = updatedInfo.port
                if (port !in 1..65535) return
                val mac = DiscoveredMac.fromResolvedService(
                    serviceName = updatedInfo.serviceName,
                    host = host,
                    port = port,
                    txtAttributes = updatedInfo.attributes,
                )
                synchronized(lock) {
                    macsByServiceName[updatedInfo.serviceName] = mac
                    publishSnapshotLocked()
                }
            }

            override fun onServiceLost() {
                synchronized(lock) {
                    if (macsByServiceName.remove(name) != null) {
                        publishSnapshotLocked()
                    }
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                synchronized(lock) {
                    serviceInfoCallbacks.remove(name)
                }
            }
        }

        serviceInfoCallbacks[name] = callback
        runCatching {
            nsdManager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        }.onFailure {
            serviceInfoCallbacks.remove(name)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterServiceInfoCallbackApi34Locked(serviceName: String) {
        val cb = serviceInfoCallbacks.remove(serviceName) as? NsdManager.ServiceInfoCallback ?: return
        runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterAllServiceInfoCallbacksLocked() {
        val callbacks = serviceInfoCallbacks.values.toList()
        serviceInfoCallbacks.clear()
        for (cb in callbacks) {
            if (cb is NsdManager.ServiceInfoCallback) {
                runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
            }
        }
    }

    private fun enqueueLegacyResolveLocked(serviceInfo: NsdServiceInfo) {
        if (resolveQueue.none { it.serviceName == serviceInfo.serviceName }) {
            resolveQueue.addLast(serviceInfo)
        }
        drainLegacyResolveQueueLocked()
    }

    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueueLocked() {
        if (resolveInFlight || discoveryListener == null) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolveInFlight = true
        runCatching {
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(lock) {
                            resolveInFlight = false
                            drainLegacyResolveQueueLocked()
                        }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val addresses = buildList<InetAddress> {
                            resolved.host?.let { add(it) }
                        }
                        val host = DiscoveredMac.selectPreferredHost(addresses)
                        val port = resolved.port
                        synchronized(lock) {
                            if (host != null && port in 1..65535) {
                                macsByServiceName[resolved.serviceName] =
                                    DiscoveredMac.fromResolvedService(
                                        serviceName = resolved.serviceName,
                                        host = host,
                                        port = port,
                                        txtAttributes = resolved.attributes,
                                    )
                                publishSnapshotLocked()
                            }
                            resolveInFlight = false
                            drainLegacyResolveQueueLocked()
                        }
                    }
                },
            )
        }.onFailure {
            resolveInFlight = false
            drainLegacyResolveQueueLocked()
        }
    }

    private fun publishSnapshotLocked() {
        _discoveredMacs.value = macsByServiceName.values
            .sortedBy { it.displayName.lowercase() }
    }

    companion object {
        const val SERVICE_TYPE = "_droidmic._udp."

        internal fun matchesServiceType(rawType: String?): Boolean {
            if (rawType.isNullOrBlank()) return false
            // Android NsdManager may return "_droidmic._udp.", "_droidmic._udp", or "._droidmic._udp".
            return rawType.trim().trim('.').equals("_droidmic._udp", ignoreCase = true)
        }
    }
}
