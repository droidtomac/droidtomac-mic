package com.droidtomac.mic.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.droidtomac.mic.model.DiscoveredMac
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Pure, JVM-testable reconciliation tracker for discovered Macs.
 *
 * Preserves currently visible Macs across manual refresh restarts and only prunes
 * entries that are not re-seen after the refresh grace window elapses, preventing
 * empty-state / list-collapse flicker when the user taps Refresh.
 */
internal class MacDiscoveryTracker {
    private val macsByServiceName = LinkedHashMap<String, DiscoveredMac>()
    private var activeRefreshGeneration: Long? = null
    private val seenInActiveRefresh = HashSet<String>()

    fun snapshot(): List<DiscoveredMac> =
        macsByServiceName.values.sortedWith(
            compareBy<DiscoveredMac> { it.displayName.lowercase() }
                .thenBy { it.serviceName },
        )

    fun beginRefresh(generation: Long): List<DiscoveredMac> {
        activeRefreshGeneration = generation
        seenInActiveRefresh.clear()
        return snapshot()
    }

    fun onDiscovered(mac: DiscoveredMac): List<DiscoveredMac> {
        macsByServiceName[mac.serviceName] = mac
        if (activeRefreshGeneration != null) {
            seenInActiveRefresh.add(mac.serviceName)
        }
        return snapshot()
    }

    fun onLost(serviceName: String): List<DiscoveredMac>? {
        seenInActiveRefresh.remove(serviceName)
        if (macsByServiceName.remove(serviceName) == null) return null
        return snapshot()
    }

    fun finishRefreshGraceWindow(generation: Long): List<DiscoveredMac>? {
        if (activeRefreshGeneration != generation) return null
        activeRefreshGeneration = null
        val staleKeys = macsByServiceName.keys.filter { it !in seenInActiveRefresh }
        seenInActiveRefresh.clear()
        if (staleKeys.isEmpty()) return null
        for (key in staleKeys) {
            macsByServiceName.remove(key)
        }
        return snapshot()
    }

    fun clearAll(): List<DiscoveredMac> {
        macsByServiceName.clear()
        activeRefreshGeneration = null
        seenInActiveRefresh.clear()
        return emptyList()
    }
}

/**
 * Discovers DroidToMac Mic macOS receivers advertising `_droidtomac._udp.` via Android [NsdManager].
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
    private val tracker = MacDiscoveryTracker()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolveInFlight = false
    private var discoveryGeneration: Long = 0L
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var pendingPruneTask: ScheduledFuture<*>? = null

    // API 34+ active ServiceInfoCallback registrations keyed by serviceName
    private val serviceInfoCallbacks = LinkedHashMap<String, Any>()
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DroidToMac-NsdCallback").apply { isDaemon = true }
    }
    private val pruneScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DroidToMac-NsdRefreshPrune").apply { isDaemon = true }
    }

    fun start() {
        synchronized(lock) {
            if (discoveryListener != null) return
            discoveryGeneration += 1L
            startDiscoveryLocked(generation = discoveryGeneration)
        }
    }

    /**
     * Softly restarts mDNS discovery while keeping currently displayed Macs visible
     * during the re-discovery grace window so the UI never flashes empty.
     */
    fun refresh() {
        synchronized(lock) {
            pendingPruneTask?.cancel(false)
            pendingPruneTask = null

            discoveryGeneration += 1L
            val generation = discoveryGeneration

            tearDownActiveSessionLocked()
            tracker.beginRefresh(generation)
            startDiscoveryLocked(generation = generation)

            pendingPruneTask = pruneScheduler.schedule(
                {
                    synchronized(lock) {
                        if (discoveryGeneration != generation) return@synchronized
                        val pruned = tracker.finishRefreshGraceWindow(generation)
                        if (pruned != null) {
                            publishIfChangedLocked(pruned)
                        }
                    }
                },
                REFRESH_GRACE_WINDOW_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    fun restart() {
        refresh()
    }

    fun stop() {
        synchronized(lock) {
            pendingPruneTask?.cancel(false)
            pendingPruneTask = null
            discoveryGeneration += 1L
            tearDownActiveSessionLocked()
            publishIfChangedLocked(tracker.clearAll())
            _isDiscovering.value = false
            releaseMulticastLock()
        }
    }

    private fun startDiscoveryLocked(generation: Long) {
        acquireMulticastLock()
        val listener = createDiscoveryListener(generation)
        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Throwable) {
            if (discoveryGeneration == generation) {
                discoveryListener = null
                _isDiscovering.value = false
                releaseMulticastLock()
            }
        }
    }

    private fun tearDownActiveSessionLocked() {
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
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("DroidToMac:mDNS")?.apply {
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

    private fun createDiscoveryListener(generation: Long): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    _isDiscovering.value = true
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!matchesServiceType(serviceInfo.serviceType)) return
                synchronized(lock) {
                    if (discoveryGeneration != generation || discoveryListener == null) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        registerServiceInfoCallbackApi34Locked(serviceInfo, generation)
                    } else {
                        enqueueLegacyResolveLocked(serviceInfo, generation)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    val key = serviceInfo.serviceName
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        unregisterServiceInfoCallbackApi34Locked(key)
                    }
                    val updated = tracker.onLost(key)
                    if (updated != null) {
                        publishIfChangedLocked(updated)
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    _isDiscovering.value = false
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    tearDownActiveSessionLocked()
                    _isDiscovering.value = false
                    releaseMulticastLock()
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    _isDiscovering.value = false
                }
            }
        }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerServiceInfoCallbackApi34Locked(
        serviceInfo: NsdServiceInfo,
        generation: Long,
    ) {
        val name = serviceInfo.serviceName
        if (serviceInfoCallbacks.containsKey(name)) return

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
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
                    if (discoveryGeneration != generation) return
                    publishIfChangedLocked(tracker.onDiscovered(mac))
                }
            }

            override fun onServiceLost() {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
                    val updated = tracker.onLost(name)
                    if (updated != null) {
                        publishIfChangedLocked(updated)
                    }
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                synchronized(lock) {
                    if (discoveryGeneration != generation) return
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

    private fun enqueueLegacyResolveLocked(serviceInfo: NsdServiceInfo, generation: Long) {
        if (resolveQueue.none { it.serviceName == serviceInfo.serviceName }) {
            resolveQueue.addLast(serviceInfo)
        }
        drainLegacyResolveQueueLocked(generation)
    }

    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueueLocked(generation: Long) {
        if (resolveInFlight || discoveryListener == null || discoveryGeneration != generation) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        resolveInFlight = true
        runCatching {
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(lock) {
                            if (discoveryGeneration != generation) return
                            resolveInFlight = false
                            drainLegacyResolveQueueLocked(generation)
                        }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val addresses = buildList<InetAddress> {
                            resolved.host?.let { add(it) }
                        }
                        val host = DiscoveredMac.selectPreferredHost(addresses)
                        val port = resolved.port
                        synchronized(lock) {
                            if (discoveryGeneration != generation) return
                            if (host != null && port in 1..65535) {
                                val mac = DiscoveredMac.fromResolvedService(
                                    serviceName = resolved.serviceName,
                                    host = host,
                                    port = port,
                                    txtAttributes = resolved.attributes,
                                )
                                publishIfChangedLocked(tracker.onDiscovered(mac))
                            }
                            resolveInFlight = false
                            drainLegacyResolveQueueLocked(generation)
                        }
                    }
                },
            )
        }.onFailure {
            resolveInFlight = false
            drainLegacyResolveQueueLocked(generation)
        }
    }

    private fun publishIfChangedLocked(next: List<DiscoveredMac>) {
        if (_discoveredMacs.value != next) {
            _discoveredMacs.value = next
        }
    }

    companion object {
        const val SERVICE_TYPE = "_droidtomac._udp."
        internal const val REFRESH_GRACE_WINDOW_MS = 2_800L

        internal fun matchesServiceType(rawType: String?): Boolean {
            if (rawType.isNullOrBlank()) return false
            // Android NsdManager may return "_droidtomac._udp.", "_droidtomac._udp", or "._droidtomac._udp".
            return rawType.trim().trim('.').equals("_droidtomac._udp", ignoreCase = true)
        }
    }
}
