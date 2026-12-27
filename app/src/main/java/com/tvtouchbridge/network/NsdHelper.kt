package com.tvtouchbridge.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.tvtouchbridge.protocol.Protocol
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredTv(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int
)

class NsdHelper(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val discovered = ConcurrentHashMap<String, DiscoveredTv>()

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
        try {
            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val host = serviceInfo.host?.hostAddress ?: return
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
            })
        } catch (_: Exception) {
            // Иногда NsdManager возвращает FAILURE_ALREADY_ACTIVE при параллельном resolve
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // no-op: пользователь может нажать «Обновить»
            }
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }
}
