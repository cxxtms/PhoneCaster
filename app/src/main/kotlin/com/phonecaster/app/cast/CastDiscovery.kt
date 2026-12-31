package com.phonecaster.app.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper

data class CastDevice(val name: String, val address: String)

/** Finds Cast devices with a screen on the local network. Call it on the main thread. */
class CastDiscovery(context: Context, private val onChanged: (List<CastDevice>) -> Unit) {
  private val manager = context.getSystemService(NsdManager::class.java)
  private val mainThread = Handler(Looper.getMainLooper())
  private val devices = LinkedHashMap<String, CastDevice>()
  private val waiting = ArrayDeque<NsdServiceInfo>()
  private var resolving = false
  private var active: NsdManager.DiscoveryListener? = null

  fun start() {
    if (active != null) return
    val listener = Listener()
    active = listener
    manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
  }

  fun stop() {
    active?.let { listener -> runCatching { manager.stopServiceDiscovery(listener) } }
    active = null
    waiting.clear()
  }

  // Older Android versions resolve only one service at a time.
  @Suppress("DEPRECATION")
  private fun resolveNext() {
    if (resolving) return
    val service = waiting.removeFirstOrNull() ?: return
    resolving = true
    manager.resolveService(
      service,
      object : NsdManager.ResolveListener {
        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
          mainThread.post { finish(null) }
        }

        override fun onServiceResolved(info: NsdServiceInfo) {
          mainThread.post { finish(info) }
        }

        private fun finish(info: NsdServiceInfo?) {
          resolving = false
          val address = info?.host?.hostAddress
          if (info != null && address != null && hasScreen(info) && active != null) {
            val name = info.attributes["fn"]?.toString(Charsets.UTF_8) ?: info.serviceName
            devices[info.serviceName] = CastDevice(name, address)
            onChanged(devices.values.toList())
          }
          resolveNext()
        }
      },
    )
  }

  /** Bit 0 of the "ca" capabilities means video output; speakers do not have it. */
  private fun hasScreen(info: NsdServiceInfo): Boolean {
    val capabilities = info.attributes["ca"]?.toString(Charsets.UTF_8)?.toLongOrNull() ?: return true
    return capabilities and 1L == 1L
  }

  private inner class Listener : NsdManager.DiscoveryListener {
    override fun onServiceFound(service: NsdServiceInfo) {
      mainThread.post {
        if (active === this) {
          waiting.addLast(service)
          resolveNext()
        }
      }
    }

    override fun onServiceLost(service: NsdServiceInfo) {
      mainThread.post { if (devices.remove(service.serviceName) != null) onChanged(devices.values.toList()) }
    }

    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
      mainThread.post { if (active === this) active = null }
    }

    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

    override fun onDiscoveryStarted(serviceType: String) = Unit

    override fun onDiscoveryStopped(serviceType: String) = Unit
  }

  private companion object {
    const val SERVICE_TYPE = "_googlecast._tcp"
  }
}
