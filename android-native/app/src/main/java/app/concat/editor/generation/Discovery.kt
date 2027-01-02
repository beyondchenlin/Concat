// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.callbackFlow

internal data class Nearby(val name: String, val host: String)

internal fun Map<String, String>.withSyncService(event: Nearby): Map<String, String> =
    if (event.host.endsWith(":17423")) this + (event.name to event.host)
    else this - event.name

internal class LanInvite(val address: String, val pin: String) {
    companion object {
        fun parse(raw: String): LanInvite {
            require(raw.length in 1..1024)
            val parser = org.json.JSONTokener(raw)
            val obj = parser.nextValue() as org.json.JSONObject
            require(parser.nextClean() == '\u0000')
            require(obj.length() == 4 && obj.get("version") == 1 && obj.get("kind") == "bkcut-lan-pair")
            val address = obj.get("address") as String
            val pin = obj.get("pin") as String
            require(!address.endsWith(":17423") && endpoint(address) == address && Regex("[0-9A-F]{64}").matches(pin))
            return LanInvite(address, pin)
        }
    }
}

@Suppress("DEPRECATION")
internal fun Generation.discover(syncOnly: Boolean = false) = callbackFlow {
    val manager = app.getSystemService(NsdManager::class.java)
    val queue = ArrayDeque<NsdServiceInfo>()
    val present = mutableMapOf<String, NsdServiceInfo>()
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
                if(address!=null && present[next.serviceName] === next)
                    trySend(Nearby(next.serviceName.take(64),address))
                active=false
                resolveNext()
            }
        }
        runCatching { manager.resolveService(next,listener) }.onFailure { active=false; resolveNext() }
    }
    val listener=object:NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(type:String,code:Int) { close(IllegalStateException("未能发现设备，请手动连接")) }
        override fun onStopDiscoveryFailed(type:String,code:Int) {}
        override fun onDiscoveryStarted(type:String) {}
        override fun onDiscoveryStopped(type:String) {}
        override fun onServiceLost(info:NsdServiceInfo) {
            present.remove(info.serviceName)
            queue.removeAll { it.serviceName == info.serviceName }
            trySend(Nearby(info.serviceName.take(64),""))
        }
        override fun onServiceFound(info:NsdServiceInfo) {
            if(queue.size<16) {
                present[info.serviceName] = info
                queue.add(info)
                resolveNext()
            }
        }
    }
    manager.discoverServices(if(syncOnly) "_bkcut-sync._tcp." else "_bkcut-gen._tcp.",NsdManager.PROTOCOL_DNS_SD,listener)
    awaitClose { runCatching { manager.stopServiceDiscovery(listener) } }
}
