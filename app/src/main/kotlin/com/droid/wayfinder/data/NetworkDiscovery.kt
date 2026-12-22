// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

data class DiscoveredHost(val label: String, val address: String)

/** Finds SMB servers on the LAN via passive mDNS (`_smb._tcp`), with throttled on-demand port-445 scan. */
class NetworkDiscovery @JvmOverloads constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val maxConcurrentProbes: Int = DEFAULT_MAX_CONCURRENT_PROBES,
    private val probeDelayMs: Long = DEFAULT_PROBE_DELAY_MS,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val minScanIntervalMs: Long = DEFAULT_MIN_SCAN_INTERVAL_MS,
    private val localIpv4Provider: (() -> String?)? = null,
    private val port445Probe: (suspend (String, Int) -> Boolean)? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val hasLocalNetworkPermission: () -> Boolean = { LocalNetworkAccess.hasPermission(context.applicationContext) },
) {
    companion object {
        internal const val DEFAULT_MAX_CONCURRENT_PROBES = 8
        internal const val DEFAULT_PROBE_DELAY_MS = 15L
        internal const val DEFAULT_CONNECT_TIMEOUT_MS = 250
        internal const val DEFAULT_MIN_SCAN_INTERVAL_MS = 10_000L
        internal const val MAX_PENDING_RESOLVES = 64

        internal fun computeSubnetHosts(selfIp: String, prefixLength: Int): List<String> {
            if (prefixLength !in 1..30) return emptyList()
            val parts = selfIp.split('.')
            if (parts.size != 4) return emptyList()
            val octets = parts.map { it.toIntOrNull() ?: return emptyList() }
            if (octets.any { it !in 0..255 }) return emptyList()
            val self = (octets[0].toLong() shl 24) or
                (octets[1].toLong() shl 16) or
                (octets[2].toLong() shl 8) or
                octets[3].toLong()
            val effectivePrefix = prefixLength.coerceIn(24, 30)
            val mask = (0xFFFF_FFFFL shl (32 - effectivePrefix)) and 0xFFFF_FFFFL
            val network = self and mask
            val broadcast = network or (mask.inv() and 0xFFFF_FFFFL)
            val hosts = ArrayList<String>((broadcast - network).toInt().coerceAtLeast(0))
            var addr = network + 1L
            while (addr < broadcast) {
                if (addr != self) {
                    hosts += "${(addr ushr 24) and 0xFF}.${(addr ushr 16) and 0xFF}.${(addr ushr 8) and 0xFF}.${addr and 0xFF}"
                }
                addr++
            }
            return hosts
        }
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _hosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val hosts: StateFlow<List<DiscoveredHost>> = _hosts
    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private var listener: NsdManager.DiscoveryListener? = null
    val isStarted: Boolean
        @Synchronized get() = listener != null
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var sessionGen = 0
    private var scanJob: Job? = null
    @Volatile private var hasCompletedScan = false
    @Volatile private var lastScanFinishedAtMs = 0L

    private fun add(found: DiscoveredHost) = _hosts.update { cur ->
        // Service names come from anyone on the LAN: bound their length and the list size.
        val h = found.copy(label = found.label.filter { it >= ' ' }.take(64).ifBlank { found.address })
        val existing = cur.indexOfFirst { it.address == h.address }
        when {
            existing < 0 && cur.size >= 256 -> cur
            existing < 0 -> (cur + h).sortedBy { it.label.lowercase() }
            // Prefer a real name over a bare IP label.
            cur[existing].label == cur[existing].address && h.label != h.address ->
                (cur.toMutableList().also { it[existing] = h }).sortedBy { it.label.lowercase() }
            else -> cur
        }
    }

    fun start() {
        if (!hasLocalNetworkPermission()) return
        synchronized(this) {
            if (listener != null || !hasLocalNetworkPermission()) return
            val gen = sessionGen
            val l = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onServiceFound(info: NsdServiceInfo) = enqueue(info, gen)
                override fun onServiceLost(info: NsdServiceInfo) {
                    val active = synchronized(this@NetworkDiscovery) { listener != null && gen == sessionGen }
                    if (active) {
                        _hosts.update { cur -> cur.filterNot { it.label == info.serviceName } }
                    }
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= 37) {
                    Api37NsdDiscovery.discoverServicesNoPicker(nsd, l)
                } else {
                    nsd.discoverServices("_smb._tcp", NsdManager.PROTOCOL_DNS_SD, l)
                }
                listener = l
            }
        }
    }

    fun stop() {
        val oldListener: NsdManager.DiscoveryListener?
        val oldScan: Job?
        synchronized(this) {
            sessionGen++
            oldListener = listener
            listener = null
            pending.clear()
            resolving = false
            oldScan = scanJob
            scanJob = null
            _scanning.value = false
        }
        oldListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        oldScan?.cancel()
    }

    @Suppress("unused")
    @Synchronized
    private fun enqueue(info: NsdServiceInfo) {
        enqueue(info, sessionGen, requireActiveListener = false)
    }

    @Synchronized
    private fun enqueue(info: NsdServiceInfo, gen: Int, requireActiveListener: Boolean = true) {
        if ((requireActiveListener && listener == null) || gen != sessionGen) return
        if (pending.size >= MAX_PENDING_RESOLVES) return
        if (pending.any { it.serviceName == info.serviceName }) return
        pending.addLast(info)
        resolveNext(gen, requireActiveListener)
    }

    @Synchronized
    private fun resolveNext(gen: Int, requireActiveListener: Boolean = true) {
        if ((requireActiveListener && listener == null) || gen != sessionGen || resolving) return
        val next = pending.removeFirstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = done()
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val active = synchronized(this@NetworkDiscovery) {
                        (!requireActiveListener || listener != null) && gen == sessionGen
                    }
                    if (active) {
                        val host = serviceInfo.host
                        if (host is Inet4Address) {
                            host.hostAddress?.let { add(DiscoveredHost(serviceInfo.serviceName, it)) }
                        }
                    }
                    done()
                }

                fun done() = synchronized(this@NetworkDiscovery) {
                    if (gen == sessionGen) {
                        resolving = false
                        resolveNext(gen, requireActiveListener)
                    }
                }
            })
        }.onFailure {
            if (gen == sessionGen) {
                resolving = false
                resolveNext(gen, requireActiveListener)
            }
        }
    }

    /**
     * Sweeps the local `/24` IPv4 subnet on TCP port 445 with bounded concurrency ([maxConcurrentProbes] = 8)
     * and inter-probe pacing ([probeDelayMs]) so Wi-Fi/ARP tables and network firewalls are not flooded.
     * Passive refreshes respect [minScanIntervalMs]; explicit user Rescan passes [force] = `true`.
     */
    @JvmOverloads
    fun scan(force: Boolean = false) {
        if (!hasLocalNetworkPermission()) return
        synchronized(this) {
            if (!hasLocalNetworkPermission()) return
            if (scanJob?.isActive == true) return
            if (!force && hasCompletedScan && clockMs() - lastScanFinishedAtMs < minScanIntervalMs) return
            _scanning.value = true
            lateinit var launched: Job
            launched = scope.launch(Dispatchers.IO) {
                var completedCleanly = false
                try {
                    val subnet = if (localIpv4Provider != null) {
                        localIpv4Provider.invoke()?.let { it to 24 }
                    } else {
                        detectLocalSubnet()
                    } ?: return@launch
                    val targets = computeSubnetHosts(subnet.first, subnet.second)
                    if (targets.isEmpty()) return@launch

                    val workerCount = maxConcurrentProbes.coerceIn(1, 32)
                    val nextIndex = AtomicInteger(0)
                    (0 until workerCount).map {
                        async {
                            while (true) {
                                coroutineContext.ensureActive()
                                val idx = nextIndex.getAndIncrement()
                                if (idx >= targets.size) break
                                val ip = targets[idx]
                                if (open445(ip)) {
                                    add(DiscoveredHost(ip, ip))
                                }
                                if (probeDelayMs > 0L) {
                                    delay(probeDelayMs)
                                }
                            }
                        }
                    }.awaitAll()
                    completedCleanly = true
                } finally {
                    if (completedCleanly) {
                        lastScanFinishedAtMs = clockMs()
                        hasCompletedScan = true
                    }
                    synchronized(this@NetworkDiscovery) {
                        if (scanJob === launched) {
                            scanJob = null
                            _scanning.value = false
                        }
                    }
                }
            }
            scanJob = launched
        }
    }

    @Suppress("unused")
    private fun localPrefix(): String? = detectLocalIpv4()?.substringBeforeLast('.')

    private fun detectLocalIpv4(): String? = detectLocalSubnet()?.first

    private fun detectLocalSubnet(): Pair<String, Int>? {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val isLanTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLanTransport ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        ) {
            return null
        }
        val props = cm.getLinkProperties(network) ?: return null
        val linkAddr = props.linkAddresses.firstOrNull { la ->
            val addr = la.address
            addr is Inet4Address &&
                !addr.isLoopbackAddress &&
                !addr.isLinkLocalAddress &&
                addr.isSiteLocalAddress &&
                la.prefixLength in 1..30
        } ?: return null
        val host = linkAddr.address.hostAddress ?: return null
        return host to linkAddr.prefixLength
    }

    private suspend fun open445(ip: String): Boolean {
        val custom = port445Probe
        if (custom != null) return custom(ip, connectTimeoutMs)
        return withContext(Dispatchers.IO) {
            try {
                Socket().use {
                    it.connect(InetSocketAddress(ip, 445), connectTimeoutMs)
                    true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }
}

@RequiresApi(37)
private object Api37NsdDiscovery {
    fun discoverServicesNoPicker(nsd: NsdManager, listener: NsdManager.DiscoveryListener) {
        val req = DiscoveryRequest.Builder("_smb._tcp")
            .setFlags(DiscoveryRequest.FLAG_NO_PICKER)
            .build()
        nsd.discoverServices(req, { it.run() }, listener)
    }
}
