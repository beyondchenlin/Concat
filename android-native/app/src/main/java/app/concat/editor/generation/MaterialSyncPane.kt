// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import androidx.compose.runtime.*
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import app.concat.editor.material.*
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable
internal fun MaterialSyncPane(g:Generation,d:JSONObject,act:(suspend ()->Unit)->Unit){
    val pin=d.str("pin")
    val lifecycle=androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    var waitingKey by remember(pin){mutableStateOf("")}
    var expanded by remember(pin){mutableStateOf(false)}
    var mode by remember(pin){mutableIntStateOf(0)}
    var url by remember(pin){mutableStateOf("")}
    var key by remember(pin){mutableStateOf("")}
    var autoPull by remember(pin){mutableStateOf(false)}
    var pending by remember(pin){mutableIntStateOf(0)}
    val modes=listOf("仅同步资料、封面与学习稿（原片按需拉取，推荐）","仅推原片到电脑并释放手机空间","双向同步原片（仅 Wi-Fi）")
    TextButton(onClick={expanded=!expanded}){Text("素材库同步与工程交接")}
    if(!expanded)return
    if(d.optJSONObject("caps")?.optJSONObject("materialSync")==null){
        Text("请在电脑「手机协同」中勾选允许同步素材库，再测试连接。")
        return
    }
    LaunchedEffect(pin){
        val state=withContext(Dispatchers.IO){g.app.materials.syncState.snapshot()}
        mode=state.child("policies").optInt(pin).coerceIn(0,2)
        pending=state.child("devices").child(pin+"-"+d.str("account")).child("purged").length()
        state.optJSONObject("pending")?.takeIf{it.str("pin")==pin}?.let{key=it.str("key");mode=it.optInt("mode")
            if(it.optBoolean("waitForDownload"))waitingKey=key}
    }
    modes.forEachIndexed {i,label->
        TextButton(onClick={mode=i;act{withContext(Dispatchers.IO){g.app.materials.syncState.edit{it.child("policies").put(pin,i)}}}}){
            Text(if(mode==i)"✓ $label" else label)
        }
    }
    Button(onClick={
        if(mode!=0)MaterialSyncService.start(g.app,pin,mode)
        else act{withContext(Dispatchers.IO){
            val sync=MaterialSync(MaterialSyncClient(g,d))
            sync.sync(true)
            pending=sync.pendingPurges()
            g.message.value=if(sync.refusedTrash>0)"同步完成，电脑保留了 "+sync.refusedTrash+" 条素材" else "资料与学习稿同步完成"
        }}
    }){Text(if(mode==1)"确认上传并清理已核验的手机原片" else "立即同步")}
    if(pending>0){
        Text("另一端已彻底删除 $pending 条，是否同步清理本机？")
        for(clear in listOf(false,true))TextButton(onClick={act{
            val sync=withContext(Dispatchers.IO){MaterialSync(MaterialSyncClient(g,d))}
            withContext(Dispatchers.IO){sync.acknowledge(clear)}
            pending=0
        }}){Text(if(clear)"同步清理本机" else "保留本机")}
    }
    OutlinedTextField(key,{key=it.trim()},label={Text("作品键，如 DY-作品编号")},singleLine=true)
    TextButton(onClick={MaterialSyncService.start(g.app,pin,0,key,waitForDownload=waitingKey==key)},enabled=workKey.matches(key)){Text("取回这条原片")}
    OutlinedTextField(url,{url=it},label={Text("公开作品链接")},singleLine=true)
    Row {Checkbox(autoPull,{autoPull=it});Text("电脑下载完成后取回手机")}
    if(workKey.matches(key))TextButton(onClick={act{
        val status=withContext(Dispatchers.IO){MaterialSyncClient(g,d).call("material/downloads?key=$key").str("status")}
        g.message.value=when(status){"gate_login_required"->"请在电脑平台窗口登录";"failed"->"电脑下载失败";"already_downloaded"->"可取回原片";else->"电脑正在下载"}
    }}){Text("查看电脑下载进度")}
    TextButton(enabled=url.isNotBlank(),onClick={act{
        val result=withContext(Dispatchers.IO){MaterialSyncClient(g,d).call("material/downloads",JSONObject().put("url",url.trim()).put("autoPull",autoPull))}
        url=""
        key=result.str("key")
        val requested=key
        val pendingPull=autoPull && workKey.matches(requested) && result.str("status") in setOf("queued","already_downloaded")
        if(pendingPull){
            waitingKey=requested
            withContext(Dispatchers.IO){
                g.app.materials.syncState.edit{it.put("pending",JSONObject().put("pin",pin).put("mode",0)
                    .put("key",requested).put("waitForDownload",true))}
            }
            val started=withContext(Dispatchers.Main.immediate){
                lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    MaterialSyncService.start(g.app,pin,0,requested,waitForDownload=true)
            }
            if(!started){
                g.message.value="已提交电脑下载，回到同步面板点「取回这条原片」继续"
                return@act
            }
        }
        g.message.value=when(result.str("status")){
            "gate_login_required"->"请在电脑平台窗口登录"
            "already_downloaded"->"电脑已有原片，可按需取回"
            "profile"->"请在电脑平台窗口收录主页"
            else->"已提交电脑下载，可稍后取回"
        }
    }}){Text("用电脑下载")}
    var choices by remember(pin){mutableStateOf(emptyList<Pair<String,String>>())}
    TextButton(onClick={act{withContext(Dispatchers.IO){
        val local=g.app.api.listProjects().filter{java.io.File(it.path,"project.concat").isFile}
            .map{("send:"+it.path.syncDigest()) to ("发到电脑 · "+it.name)}
        val remote=MaterialSyncClient(g,d).call("projects").getJSONArray("projects").objects()
            .map{("get:"+it.getString("projectId")) to ("另存到手机 · "+it.getString("name"))}
        choices=local+remote
        if(choices.isEmpty())g.message.value="没有可交接的原生工程"
    }}}){Text("查看两端已保存的工程")}
    if(choices.isNotEmpty())Text("将另存为独立工程，并同步工程引用的媒体。")
    choices.forEach{ (ref,name)->
        TextButton(onClick={MaterialSyncService.start(g.app,pin,0,project=ref)}){Text(name)}
    }
}
