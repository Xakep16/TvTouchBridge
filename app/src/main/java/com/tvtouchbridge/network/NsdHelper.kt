package com.tvtouchbridge.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import com.tvtouchbridge.protocol.Protocol
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

data class DiscoveredTv(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int
)

class NsdHelper(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val discovered = ConcurrentHashMap<String, DiscoveredTv>()
    private val api34Resolver: Api34Resolver? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34Resolver(
                nsdManager = nsdManager,
                executor = appContext.mainExecutor,
                onResolved = ::addOrUpdateDiscovered,
                onLost = { serviceName, onUpdated ->
                    discovered.remove(serviceName)
                    onUpdated(discovered.values.sortedBy { it.displayName })
                }
            )
        } else {
            null
        }

    fun registerServer(serviceName: String, controlPort: Int, onResult: ((Boolean) -> Unit)? = null) {
        unregisterServer()
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = Protocol.SERVICE_TYPE
            this.port = controlPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onResult?.invoke(false)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                onResult?.invoke(true)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
        }
        registrationListener = listener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            onResult?.invoke(false)
        }
    }

    fun unregisterServer() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    fun startDiscovery(onUpdated: (List<DiscoveredTv>) -> Unit) {
        stopDiscovery()
        discovered.clear()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_tvtouchbridge")) return
                resolveService(service, onUpdated)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    api34Resolver?.unregister(service.serviceName)
                }
                discovered.remove(service.serviceName)
                onUpdated(discovered.values.sortedBy { it.displayName })
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discoveryListener = listener
        try {
            nsdManager.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
        }
    }

    private fun resolveService(service: NsdServiceInfo, onUpdated: (List<DiscoveredTv>) -> Unit) {
        if (api34Resolver != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            api34Resolver.resolve(service, onUpdated)
        } else {
            resolveServiceLegacy(service, onUpdated)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceLegacy(service: NsdServiceInfo, onUpdated: (List<DiscoveredTv>) -> Unit) {
        try {
            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress ?: return
                    addOrUpdateDiscovered(serviceInfo, host, onUpdated)
                }
            })
        } catch (_: Exception) {
            // Иногда NsdManager возвращает FAILURE_ALREADY_ACTIVE при параллельном resolve
        }
    }

    private fun addOrUpdateDiscovered(
        serviceInfo: NsdServiceInfo,
        host: String,
        onUpdated: (List<DiscoveredTv>) -> Unit
    ) {
        val cleanName = serviceInfo.serviceName.removePrefix(Protocol.SERVICE_NAME_PREFIX)
        val tv = DiscoveredTv(
            serviceName = serviceInfo.serviceName,
            displayName = cleanName.ifBlank { "Android TV" },
            host = host,
            port = serviceInfo.port
        )
        discovered[tv.serviceName] = tv
        onUpdated(discovered.values.sortedBy { it.displayName })
    }

    fun stopDiscovery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            api34Resolver?.unregisterAll()
        }
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private class Api34Resolver(
        private val nsdManager: NsdManager,
        private val executor: Executor,
        private val onResolved: (NsdServiceInfo, String, (List<DiscoveredTv>) -> Unit) -> Unit,
        private val onLost: (String, (List<DiscoveredTv>) -> Unit) -> Unit
    ) {
        private val callbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

        fun resolve(service: NsdServiceInfo, onUpdated: (List<DiscoveredTv>) -> Unit) {
            val serviceName = service.serviceName
            unregister(serviceName)
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    callbacks.remove(serviceName, this)
                }

                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                    val addresses = serviceInfo.hostAddresses
                    val preferred = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
                    val host = preferred?.hostAddress ?: return
                    onResolved(serviceInfo, host, onUpdated)
                }

                override fun onServiceLost() {
                    callbacks.remove(serviceName, this)
                    onLost(serviceName, onUpdated)
                }

                override fun onServiceInfoCallbackUnregistered() {
                    callbacks.remove(serviceName, this)
                }
            }
            callbacks[serviceName] = callback
            try {
                nsdManager.registerServiceInfoCallback(service, executor, callback)
            } catch (_: Exception) {
                callbacks.remove(serviceName, callback)
            }
        }

        fun unregister(serviceName: String) {
            val callback = callbacks.remove(serviceName) ?: return
            try {
                nsdManager.unregisterServiceInfoCallback(callback)
            } catch (_: Exception) {
            }
        }

        fun unregisterAll() {
            callbacks.keys.toList().forEach { unregister(it) }
        }
    }
}
