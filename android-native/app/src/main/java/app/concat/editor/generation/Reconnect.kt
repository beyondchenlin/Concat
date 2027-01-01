// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

internal fun retryMillis(failures:Int) = when(failures) {
    1 -> 350L
    2 -> 900L
    3 -> 2000L
    4 -> 4000L
    5 -> 8000L
    else -> 15000L
}

internal fun JSONObject.enabledDevice() = !optBoolean("revoked") && !optBoolean("off")
internal fun JSONObject.connectionKey() = listOf(str("pin"),str("account"),str("host"),str("checked")).joinToString("/")

// One workbench monitor shared by settings, both tools and outstanding jobs.
// Only capability probes and receipt queries are automatic. Never submit a task here.
internal class Reconnect(private val g:Generation) {
    val panels=MutableStateFlow(0)
    val nearby=MutableStateFlow<Map<String,String>>(emptyMap())
    val failures=MutableStateFlow<Map<String,String>>(emptyMap())
    val discoveryError=MutableStateFlow(false)
    val online=MutableStateFlow<Set<String>>(emptySet())
    private val probes=Semaphore(3)

    private fun networkChanges()=callbackFlow<Network?> {
        val manager=g.app.getSystemService(ConnectivityManager::class.java)
        val listener=object:ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network:Network) { trySend(network) }
            override fun onLost(network:Network) { trySend(null) }
        }
        trySend(runCatching { manager.activeNetwork }.getOrNull())
        val registered=runCatching { manager.registerDefaultNetworkCallback(listener) }.isSuccess
        awaitClose { if(registered)runCatching {manager.unregisterNetworkCallback(listener)} }
    }.conflate().distinctUntilChanged()

    suspend fun monitor() {
        val active=g.state.map { db ->
            db.optJSONObject("devices")?.items().orEmpty().filter { it.enabledDevice() }
                .associate { it.str("pin") to it.str("account") }
        }.distinctUntilChanged()
        try {
            // Showing a panel should wake idle probes, not discard a verified connection
            // or tear down discovery. Without grants only an open panel needs discovery.
            combine(active,panels) { devices,count -> devices.takeIf { it.isNotEmpty() || count>0 } }
                .distinctUntilChanged().collectLatest { devices ->
                    nearby.value=emptyMap()
                    discoveryError.value=false
                    online.value=emptySet()
                    failures.value=emptyMap()
                    if(devices==null)return@collectLatest
                    networkChanges().collectLatest {
                        online.value=emptySet()
                        failures.value=emptyMap()
                        nearby.value=emptyMap()
                        coroutineScope {
                            launch { browse(devices.isNotEmpty()) }
                            devices.forEach { (pin,account) -> launch { poll(pin,account) } }
                        }
                    }
                }
        } finally {
            online.value=emptySet()
            nearby.value=emptyMap()
            failures.value=emptyMap()
        }
    }

    private suspend fun poll(pin:String,account:String) {
        var misses=0
        while(currentCoroutineContext().isActive) {
            val device=g.device(pin)?.takeIf { it.enabledDevice() && it.str("account")==account } ?: return
            val visible=panels.value>0
            suspend fun pause(ms:Long) {
                if(visible)delay(ms) else withTimeoutOrNull(ms) { panels.first { it>0 } }
            }
            try {
                probes.withPermit { g.test(device,heartbeat=true) }
                val current=g.device(pin)?.takeIf { it.enabledDevice() && it.str("account")==account } ?: return
                confirmed(current)
                app.concat.editor.material.MaterialSync.onHeartbeat(g,current,CoroutineScope(currentCoroutineContext()))
                misses=0
                fun pending()=g.pending(pin,account)
                when {
                    current.optJSONObject("caps")?.preparing()==true -> pause(2000)
                    pending() -> pause(3000)
                    else -> withTimeoutOrNull(if(visible)5000L else 45000L) {
                        combine(g.state,panels) { _,count -> (!visible && count>0) || pending() }.first { it }
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                if(g.device(pin)?.connectionKey()==device.connectionKey()) {
                    online.update {it-pin}
                    failures.update {it+(device.connectionKey() to e.reason())}
                }
                pause(retryMillis(++misses))
            }
        }
    }

    private fun confirmed(device:JSONObject) {
        val pin=device.str("pin")
        failures.update { map -> map.filterKeys { !it.startsWith("$pin/") } }
        online.update { it+pin }
        g.recover(device)
    }

    private suspend fun browse(paired:Boolean) {
        while(currentCoroutineContext().isActive) {
            try {
                // A lost or stale advertisement can outlive its address in Android's
                // cache. Resubscribe while offline even when the network stays up.
                val missing=g.devices.any { it.enabledDevice() && it.str("pin") !in online.value }
                withTimeoutOrNull(if(missing)15000L else 90000L) {
                    g.discover().collect { found ->
                        discoveryError.value=false
                        if(found.host.isEmpty())nearby.update {it-found.name}
                        else {
                            nearby.update {it+(found.name to found.host)}
                            if(paired && g.devices.none {it.enabledDevice() && it.str("host")==found.host &&
                                    it.str("pin") in online.value}) {
                                try {
                                    probes.withPermit { g.connect(found.host,false) }
                                    g.devices.firstOrNull {it.enabledDevice() && it.str("host")==found.host}?.let(::confirmed)
                                } catch(e:CancellationException) {throw e}
                                catch(_:Exception) { /* Untrusted candidates remain visible for manual pairing. */ }
                            }
                        }
                    }
                }
                nearby.value=emptyMap()
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { discoveryError.value=true; delay(5000) }
        }
    }
}
