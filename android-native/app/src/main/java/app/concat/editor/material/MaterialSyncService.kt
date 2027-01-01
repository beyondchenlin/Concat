// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import app.concat.editor.concat
import app.concat.editor.generation.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException

class MaterialSyncService:Service(){
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val cm by lazy {getSystemService(ConnectivityManager::class.java)}
    private var task:Job?=null
    @Volatile private var client:MaterialSyncClient?=null
    @Volatile private var network:Network?=null
    private val listener=object:ConnectivityManager.NetworkCallback(){
        override fun onLost(n:Network){if(n==network)client?.stop()}
        override fun onCapabilitiesChanged(n:Network,c:NetworkCapabilities){
            if(!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)||n!=network)client?.stop()
        }
    }
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate(){super.onCreate();cm.registerDefaultNetworkCallback(listener)}
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        try { ServiceCompat.startForeground(this,17422,MaterialTransferService.buildNotification(this,"正在同步原片 · 仅 Wi-Fi"),
            if(Build.VERSION.SDK_INT>=29)ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        } catch(e:IllegalStateException) {
            applicationContext.concat.generation.message.value="请回到同步面板继续传输"
            stopSelf()
            return START_NOT_STICKY
        }
        if(task?.isActive==true)return START_NOT_STICKY
        val pin=intent?.getStringExtra("pin").orEmpty()
        val project=intent?.getStringExtra("project").orEmpty()
        val mode=intent?.getIntExtra("mode",0)?:0
        val key=intent?.getStringExtra("key").orEmpty()
        activePin=pin
        val waitForDownload=intent?.getBooleanExtra("waitForDownload",false)==true
        task=scope.launch {
            val g=applicationContext.concat.generation
            val state=g.app.materials.syncState
            try{
                require(mode in 0..2 && (key.isEmpty()||workKey.matches(key)))
                state.edit{it.put("pending",JSONObject().put("pin",pin).put("mode",mode).put("key",key).put("project",project).put("waitForDownload",waitForDownload))}
                while(isActive){
                    val net=wifiNetwork()
                    if(net==null){g.message.value="原片传输已暂停，等待 Wi-Fi";delay(2000);continue}
                    network=net
                    val lock=applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"BKCut:MaterialSync")
                    try{
                        lock.acquire()
                        val d=g.device(pin)?.takeIf{it.enabledDevice()}?:error("已停用手机协同")
                        val session=MaterialSyncClient(g,d)
                        client=session
                        val sync=MaterialSync(session)
                        if(waitForDownload){
                            val limit=android.os.SystemClock.elapsedRealtime()+600000
                            while(true){
                                when(session.call("material/downloads?key=$key").str("status")){
                                    "already_downloaded"->break
                                    "gate_login_required"->error("请在电脑平台窗口登录")
                                    "failed"->error("电脑下载失败")
                                }
                                check(android.os.SystemClock.elapsedRealtime()<limit)
                                delay(3000)
                            }
                            sync.awaitOriginal(key)
                        }
                        val result=when{
                            project.startsWith("send:")->ProjectHandoff(session).send(project.removePrefix("send:"))
                            project.startsWith("get:")->ProjectHandoff(session).receive(project.removePrefix("get:"))
                            else->{
                                sync.originals(mode,key)
                                if(waitForDownload)check(g.app.materials.itemByKey(key)?.hasCompleteOriginal()==true)
                                if(sync.refusedTrash>0)"同步完成，电脑保留了 "+sync.refusedTrash+" 条素材" else "素材同步完成"
                            }
                        }
                        ensureActive()
                        state.edit{it.remove("pending")}
                        g.message.value=result
                        break
                    }catch(e:CancellationException){throw e}
                    catch(e:Exception){
                        if(e is Refusal || e is DesktopFontUnavailable || wifiNetwork()==net)throw e
                    }finally{client=null;if(lock.isHeld)lock.release()}
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){g.message.value=if(e is Refusal || e is DesktopFontUnavailable || e.message in listOf("请在电脑平台窗口登录","电脑下载失败"))e.message.orEmpty() else "传输已暂停，保留断点，请回到同步面板重试"}
            finally{stopSelf()}
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId:Int,fgsType:Int){
        // Each response is appended directly to .part. Upload progress is held by the desktop.
        task?.cancel()
        client?.stop()
        stopSelf()
    }
    override fun onDestroy(){
        activePin=null
        cm.unregisterNetworkCallback(listener)
        scope.cancel()
        client?.stop()
        super.onDestroy()
    }
    companion object {
        @Volatile internal var activePin:String?=null
            private set
        fun start(context:Context,pin:String,mode:Int,key:String="",project:String="",waitForDownload:Boolean=false):Boolean{
            return try {
                context.startForegroundService(Intent(context,MaterialSyncService::class.java)
                .putExtra("pin",pin).putExtra("mode",mode).putExtra("key",key).putExtra("project",project).putExtra("waitForDownload",waitForDownload))!=null
            }catch(e:IllegalStateException){
                context.concat.generation.message.value="请回到同步面板继续传输"
                false
            }catch(e:SecurityException){
                context.concat.generation.message.value="系统未允许启动传输，请回到同步面板重试"
                false
            }
        }
    }
}
