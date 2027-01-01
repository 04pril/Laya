package com.music.laya.connect

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

internal class AndroidConnectDiscovery(context: Context) : ConnectDiscovery {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val type = CONNECT_SERVICE_TYPE.trimEnd('.')
    private var browse: Browse? = null
    private var resolution: NsdManager.ResolveListener? = null

    @Synchronized
    override fun start(
        self: ConnectIdentity,
        port: Int,
        onFound: (ConnectService) -> Unit,
        onLost: (instanceName: String) -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val current = Browse(onFound, onLost, onError)
        browse = current
        val info = NsdServiceInfo().apply {
            serviceName = self.name
            serviceType = type
            setPort(port)
            setAttribute(ConnectTxt.ID, self.id)
            setAttribute(ConnectTxt.VERSION, PROTOCOL_VERSION.toString())
            setAttribute(ConnectTxt.PLATFORM, self.platform.wire)
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, current.registration)
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, current)
        } catch (failure: RuntimeException) {
            stop()
            throw failure
        }
    }

    @Synchronized
    override fun stop() {
        val current = browse ?: return
        browse = null
        current.pending.clear()
        resolution?.let {
            if (Build.VERSION.SDK_INT >= 34) runCatching { nsd.stopServiceResolution(it) }
        }
        runCatching { nsd.stopServiceDiscovery(current) }
        runCatching { nsd.unregisterService(current.registration) }
    }

    private inner class Browse(
        private val onFound: (ConnectService) -> Unit,
        private val onLost: (String) -> Unit,
        private val onError: (String) -> Unit,
    ) : NsdManager.DiscoveryListener {
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = dispatch {
                onError("NSD registration failed ($errorCode)")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        val pending = ArrayDeque<NsdServiceInfo>()
        private var resolvingName: String? = null

        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = dispatch {
            onError("NSD discovery failed to start ($errorCode)")
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

        override fun onServiceFound(info: NsdServiceInfo) = dispatch {
            pending.addLast(info)
            resolveNext()
        }

        override fun onServiceLost(info: NsdServiceInfo) = dispatch {
            pending.removeAll { it.serviceName == info.serviceName }
            if (resolvingName == info.serviceName) resolvingName = null
            onLost(info.serviceName)
        }

        private fun dispatch(action: () -> Unit) {
            main.post {
                synchronized(this@AndroidConnectDiscovery) {
                    if (browse === this) action()
                }
            }
        }

        @Suppress("DEPRECATION")
        fun resolveNext() {
            if (resolution != null) return
            val next = pending.removeFirstOrNull() ?: return
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = finished(null)
                override fun onServiceResolved(info: NsdServiceInfo) = finished(info)
                override fun onResolutionStopped(info: NsdServiceInfo) = finished(null)

                private fun finished(info: NsdServiceInfo?) {
                    main.post {
                        synchronized(this@AndroidConnectDiscovery) {
                            if (resolution !== this) return@synchronized
                            resolution = null
                            val present = resolvingName != null
                            resolvingName = null
                            if (browse === this@Browse && present) info?.toConnectService()?.let(onFound)
                            browse?.resolveNext()
                        }
                    }
                }
            }
            resolution = listener
            resolvingName = next.serviceName
            try {
                nsd.resolveService(next, listener)
            } catch (_: RuntimeException) {
                listener.onResolveFailed(next, NsdManager.FAILURE_INTERNAL_ERROR)
            }
        }
    }

    private fun NsdServiceInfo.toConnectService(): ConnectService? {
        val attributes = attributes ?: return null
        fun text(key: String) = attributes[key]?.decodeToString()
        val id = text(ConnectTxt.ID)?.takeIf { it.isNotBlank() } ?: return null
        val version = text(ConnectTxt.VERSION)?.toIntOrNull() ?: return null
        return ConnectService(
            id = id,
            instanceName = serviceName,
            name = serviceName,
            platform = ConnectPlatform.fromWire(text(ConnectTxt.PLATFORM)),
            version = version,
            host = hostAddress() ?: return null,
            port = port,
        )
    }

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.hostAddress(): String? {
        val addresses = if (Build.VERSION.SDK_INT >= 34) hostAddresses else listOfNotNull(host)
        return (addresses.firstOrNull { it is Inet4Address && ConnectLan.isLanAddress(it) }
            ?: addresses.firstOrNull { ConnectLan.isLanAddress(it) })?.hostAddress
    }
}
