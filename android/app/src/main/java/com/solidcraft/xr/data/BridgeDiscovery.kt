package com.solidcraft.xr.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Discovers SolidCraft XR Mac companion bridges advertised via Bonjour/mDNS
 * (`_solidcraft-xr._tcp.`) on the local Wi-Fi network using Android's NsdManager.
 */
class BridgeDiscovery(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val executor = Executors.newSingleThreadExecutor()
    private val resolved = ConcurrentHashMap<String, BridgeServer>()
    private val infoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    private val _discoveredServers = MutableStateFlow<List<BridgeServer>>(emptyList())
    val discoveredServers: StateFlow<List<BridgeServer>> = _discoveredServers.asStateFlow()

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                Log.i(TAG, "Found bridge service: $name")
                registerResolveCallback(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                Log.i(TAG, "Lost bridge service: $name")
                infoCallbacks.remove(name)?.let { cb ->
                    runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
                }
                resolved.remove(name)
                emitServers()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "mDNS discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS start discovery failed: $errorCode")
                discoveryListener = null
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS stop discovery failed: $errorCode")
                discoveryListener = null
            }
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            Log.w(TAG, "Failed to start mDNS discovery", err)
            discoveryListener = null
        }
    }

    private fun registerResolveCallback(serviceInfo: NsdServiceInfo) {
        val serviceName = serviceInfo.serviceName ?: return
        if (infoCallbacks.containsKey(serviceName)) return

        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "Resolve registration failed for $serviceName: $errorCode")
                infoCallbacks.remove(serviceName)
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val ipv4List = updated.hostAddresses
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .distinct()
                    .sorted()
                val txtIp = updated.attributes["ip"]?.let { String(it, Charsets.UTF_8) }
                // Prefer the bridge's primary TXT IP if reachable in this mDNS record, else stable first IPv4
                val host = when {
                    txtIp != null && txtIp in ipv4List -> txtIp
                    ipv4List.isNotEmpty() -> ipv4List.first()
                    txtIp != null -> txtIp
                    else -> updated.hostAddresses.firstOrNull()?.hostAddress ?: return
                }
                val port = updated.port.takeIf { it > 0 } ?: 8765
                val displayName = updated.serviceName.removeSuffix(" SolidCraft XR").ifBlank { host }

                val next = BridgeServer(
                    name = displayName,
                    host = host,
                    port = port,
                    source = "mdns",
                )
                if (resolved[serviceName] != next) {
                    resolved[serviceName] = next
                    Log.i(TAG, "Resolved bridge $displayName -> $host:$port")
                    emitServers()
                }
            }

            override fun onServiceLost() {
                resolved.remove(serviceName)
                emitServers()
            }

            override fun onServiceInfoCallbackUnregistered() {
                infoCallbacks.remove(serviceName)
            }
        }
        infoCallbacks[serviceName] = cb
        runCatching {
            nsdManager.registerServiceInfoCallback(serviceInfo, executor, cb)
        }.onFailure { err ->
            Log.w(TAG, "Failed to register service info callback for $serviceName", err)
            infoCallbacks.remove(serviceName)
        }
    }

    private fun emitServers() {
        _discoveredServers.value = resolved.values.sortedBy { it.name.lowercase() }
    }

    fun stop() {
        discoveryListener?.let { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        for ((_, cb) in infoCallbacks) {
            runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
        }
        infoCallbacks.clear()
    }

    companion object {
        private const val TAG = "BridgeDiscovery"
        const val SERVICE_TYPE = "_solidcraft-xr._tcp."
    }
}
