// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.callbackFlow

internal data class Nearby(val name: String, val host: String)

@Suppress("DEPRECATION")
internal fun Generation.discover() = callbackFlow {
    val manager = app.getSystemService(NsdManager::class.java)
    val queue = ArrayDeque<NsdServiceInfo>()
    var active = false
    fun resolveNext() {
        if(active || queue.isEmpty() || !isActive) return
        active=true
        val next=queue.removeFirst()
        val listener=object:NsdManager.ResolveListener {
            override fun onResolveFailed(info:NsdServiceInfo,code:Int) { active=false; resolveNext() }
            override fun onServiceResolved(info:NsdServiceInfo) {
                val address=info.host?.hostAddress?.let { ip ->
                    runCatching { endpoint(ip+":"+info.port) }.getOrNull()
                }
                if(address!=null)trySend(Nearby(info.serviceName.take(64),address))
                active=false
                resolveNext()
            }
        }
        runCatching { manager.resolveService(next,listener) }.onFailure { active=false }
    }
    val listener=object:NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(type:String,code:Int) { close(IllegalStateException("未能发现设备，请手动连接")) }
        override fun onStopDiscoveryFailed(type:String,code:Int) {}
        override fun onDiscoveryStarted(type:String) {}
        override fun onDiscoveryStopped(type:String) {}
        override fun onServiceLost(info:NsdServiceInfo) { trySend(Nearby(info.serviceName.take(64),"")) }
        override fun onServiceFound(info:NsdServiceInfo) {
            if(queue.size<16) { queue.add(info); resolveNext() }
        }
    }
    manager.discoverServices("_bkcut-gen._tcp.",NsdManager.PROTOCOL_DNS_SD,listener)
    awaitClose { runCatching { manager.stopServiceDiscovery(listener) } }
}
