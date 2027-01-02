// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.content.ClipData
import android.content.ClipboardManager
import android.media.MediaPlayer
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.ConcatApplication
import app.concat.editor.ui.editor.EditorViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private fun label(kind:String) = when(kind) { "tts"->"配音"; "text"->"转文字"; else->"生成字幕" }


@Composable
private fun Actions(vararg choices:String,selected:String,pick:(String)->Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        choices.forEach { item ->
            FilterChip(selected==item,{pick(item)},label={Text(item)})
        }
    }
}

@Composable
internal fun NetworkPane(onBack:()->Unit,editor:EditorViewModel?=null, speech:Boolean=false,
                         text:String="",setText:(String)->Unit={},clip:String?=null,
                         scanned:LanInvite?=null, clips:@Composable ()->Unit={}) {
    val g=(LocalContext.current.applicationContext as ConcatApplication).generation
    val db by g.state.collectAsState()
    val message by g.message.collectAsState()
    val scope=rememberCoroutineScope()
    val lifecycle=LocalLifecycleOwner.current
    val nearby by g.reconnect.nearby.collectAsState()
    val failures by g.reconnect.failures.collectAsState()
    val online by g.reconnect.online.collectAsState()
    val discoveryError by g.reconnect.discoveryError.collectAsState()
    var manage by rememberSaveable { mutableStateOf(editor==null) }
    var history by rememberSaveable { mutableStateOf(false) }
    var kind by rememberSaveable { mutableStateOf(if(speech)"tts" else "captions") }
    val devices=db.optJSONObject("devices")?.items().orEmpty()
    val available=devices.filterNot { it.optBoolean("off") || it.optBoolean("revoked") }
    var chosen by rememberSaveable(kind) { mutableStateOf(g.default(kind)?.str("pin").orEmpty()) }
    var model by rememberSaveable(kind) { mutableStateOf(g.default(kind)?.str("model")?:"auto") }
    var voice by rememberSaveable { mutableStateOf("Serena") }
    var host by rememberSaveable { mutableStateOf("") }
    var manual by rememberSaveable { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<JSONObject?>(null) }
    var send by remember { mutableStateOf<(() -> Unit)?>(null) }
    var destination by remember { mutableStateOf("") }
    var active by rememberSaveable { mutableStateOf("") }
    var wait by remember { mutableStateOf(true) }
    val remote=available.firstOrNull { it.str("pin")==chosen }
        ?: available.singleOrNull()?.takeIf { chosen.isEmpty() }
    val back:()->Unit={ when { history->history=false;manage && editor!=null->manage=false;else->onBack() } }
    BackHandler(onBack=back)
    fun act(action:suspend ()->Unit) {
        if(busy)return
        busy=true
        g.message.value=""
        scope.launch {
            try { action() } catch(e:Exception) { g.message.value=e.reason() }
            finally { busy=false }
        }
    }
    fun pair(address:String) = act {
        code=g.connect(address,true,scanned?.takeIf { it.address==address }?.pin)
        if(code.isBlank())g.message.value="已连接"
    }
    LaunchedEffect(lifecycle,g) {
        g.message.value=""
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            g.reconnect.panels.update { it+1 }
            try {
                wait=true
                delay(5000)
                wait=false
                awaitCancellation()
            } finally { g.reconnect.panels.update { it-1 } }
        }
    }
    if(remove!=null) AlertDialog(onDismissRequest={remove=null},
        title={Text(if(remove!!.has("request"))"删除任务记录？" else "移除这台电脑？")},
        text={Text(if(remove!!.has("request"))"会删除暂存结果和校对草稿，已添加的素材与字幕不受影响。"
            else "未领取的结果将无法用此授权取回。建议同时在电脑上撤销手机授权。")},
        confirmButton={TextButton(onClick={
            val item=remove!!
            remove=null
            act { withContext(Dispatchers.IO) {
                if(item.has("request"))g.delete(item.taskId()) else g.forget(item.str("pin"))
            } }
        }) {Text("确认删除")}},dismissButton={TextButton(onClick={remove=null}) {Text("取消")}})
    send?.let { confirm ->
        AlertDialog(onDismissRequest={send=null},title={Text("发送到已配对电脑？")},
            text={Text(destination+"\n仅在选定电脑本地计算，不转云、不收取云端费用。发送"+(if(speech)"输入的文案" else "所选片段的声音")+
                "。任务结束清除输入，结果领取后即清理，未领取保留 24 小时。")},
            confirmButton={TextButton(onClick={ send=null; confirm() }){Text("确认发送")}},
            dismissButton={TextButton(onClick={send=null}){Text("取消")}})
    }
    Column(Modifier.fillMaxWidth().imePadding()) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            TextButton(onClick=back){Text(if(manage||history)"返回" else "本机模型")}
            if(!manage && !history) TextButton(onClick={manage=true}) {Text("网络服务")}
            if(!history)TextButton(onClick={history=true}) {Text("任务记录")}
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if(history) {
            // A receipt may contain a long transcript. Walk and sort the immutable
            // journal snapshot off the main thread, and only while history is visible.
            val historyRows=remember(g) {
                g.state.map { it.historyByDate() }.flowOn(Dispatchers.Default)
            }
            val jobs=historyRows.collectAsState(initial=null).value
            LazyColumn(Modifier.fillMaxWidth().weight(1f,false),
                contentPadding=PaddingValues(horizontal=14.dp,vertical=6.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                if(message.isNotBlank()) item { Text(message,color=MaterialTheme.colorScheme.primary) }
                when {
                    jobs==null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    jobs.isEmpty() -> item { Text("还没有网络任务") }
                    else -> items(jobs,key={it.taskId()}) { t -> Task(g,t,editor,{remove=t}) }
                }
            }
            return@Column
        }
        Column(Modifier.fillMaxWidth().weight(1f,false).verticalScroll(rememberScrollState())
            .padding(horizontal=14.dp,vertical=6.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            if(message.isNotBlank()) Text(message,color=MaterialTheme.colorScheme.primary)
            if(manage) {
                Text("网络服务",style=MaterialTheme.typography.titleLarge)
                Text("在 Windows 的设置中打开手机协同。请勿开放自动化接口。")
                if (scanned!=null && code.isEmpty()) {
                    Text("扫码识别 · "+scanned.address+"\n核对证书后发起手机协同配对。此授权可使用电脑生成任务，素材同步需在电脑另行开启。")
                    Button(onClick={pair(scanned.address)}, enabled=!busy) { Text("核验证书并连接") }
                }
                if(code.isNotEmpty()) {
                    Text("两端核对码  ·  2 分钟有效")
                    Text(code,style=MaterialTheme.typography.titleLarge)
                    Button(onClick={act{g.confirm(code);code="";g.message.value="配对成功"}}) { Text("两端一致，电脑已允许") }
                    TextButton(onClick={code=""}){Text("放弃配对")}
                }
                devices.forEach { d -> key(d.str("pin")) {
                    if(!d.optBoolean("off") && !d.optBoolean("revoked"))
                        failures[d.connectionKey()]?.let { Text(d.str("name")+" · 自动重连中\n"+it) }
                    Device(g,d,{remove=d},::act) {
                        if(d.optBoolean("revoked"))pair(d.str("host"))
                        else act {g.test(d);g.message.value="已验证电脑连接"}
                    }
                } }
            } else if(editor!=null) {
                if(speech) {
                    OutlinedTextField(value=text,onValueChange=setText,modifier=Modifier.fillMaxWidth(),
                        label={Text("中文配音 · "+text.length+"/200")},maxLines=4)
                } else {
                    clips()
                    Actions("生成字幕","转文字",selected=label(kind)) { kind=if(it=="转文字")"text" else "captions" }
                }
                Text("局域网自动发现",style=MaterialTheme.typography.titleMedium)
                if(chosen.isNotEmpty() && remote==null) Text("服务已移除或停用，请重新选择")
                available.forEach { d ->
                    FilterChip(remote==d,onClick={ chosen=d.str("pin");model="auto" },
                        label={Text(d.str("name")+" · "+d.str("host"))})
                }
                if(remote!=null) {
                    val caps=remote.getJSONObject("caps")
                    val options=caps.installed(speech)
                    val resolved=options.resolveModel(model)
                    val connected=remote.str("pin") in online
                    val ready=connected && resolved!=null
                    val failure=failures[remote.connectionKey()]
                    Text(when {
                        failure!=null -> "自动重连中 · $failure"
                        !connected -> "正在检查连接"
                        caps.preparing() -> caps.preparationHint()
                        !ready -> "所选模型不可用，请重新选择或在电脑安装"
                        else -> "电脑本地计算 · "+modelName(resolved!!)+" · "+
                            if(caps.optInt("queued")>0)"需排队" else "模型已就绪"
                    })
                    if(connected && failure==null && caps.optBoolean("checking")) LinearProgressIndicator(Modifier.fillMaxWidth())
                    val choices=listOf("auto")+options
                    Actions(*choices.map(::modelName).toTypedArray(),selected=modelName(model)) { name ->
                        model=choices.first {modelName(it)==name}
                    }
                    if(speech) {
                        val voices=caps.getJSONArray("voices")
                        Actions(*Array(voices.length()){voices.getString(it)},selected=voice) { voice=it }
                    }
                    TextButton(enabled=ready,onClick={
                        val selectedKind=kind
                        val selectedModel=model
                        act {
                            withContext(Dispatchers.IO) { g.setDefault(selectedKind,remote.str("pin"),selectedModel) }
                            g.message.value="已设为"+label(selectedKind)+"默认服务"
                        }
                    }) {
                        Text("设为默认")
                    }
                    val enabled=ready && failure==null && !busy && g.record(active)?.unfinished()!=true &&
                        (if(speech)text.isNotBlank() && text.length<=200 else clip!=null)
                    fun submit(preview:Boolean) {
                        val position=editor.ui.value.position
                        val selected=if(speech)null else clip
                        val taskKind=kind
                        val selectedModel=model
                        val selectedVoice=voice
                        act {
                            val approved=g.snapshot(editor.path,selected)
                            val details=if(speech) "配音 · "+selectedVoice+" · "+text.length+" 字符" else {
                                val item=editor.ui.value.view?.clips?.firstOrNull { it.id==selected } ?: error("请重新选择片段")
                                val seconds=approved.getJSONObject("source").getDouble("duration")
                                item.name.take(48)+" · 时间线 %.2f 秒 · 源音频 %.2f 秒".format(approved.getDouble("at"),seconds)
                            }
                            destination=remote.str("name")+" · "+remote.str("host")+"\n"+modelName(resolved!!)+" · "+details
                            send={ act {
                                active=withContext(Dispatchers.IO) {
                                    g.submit(editor,remote,taskKind,selectedModel,selectedVoice,text,selected,preview,position,approved)
                                }
                            } }
                        }
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if(speech)OutlinedButton(onClick={submit(true)},enabled=enabled){Text("试听")}
                        Button(onClick={submit(false)},enabled=enabled){Text(if(speech)"生成并添加" else label(kind))}
                    }
                }
                db.optJSONObject("jobs")?.optJSONObject(active)?.let { item ->
                    key(active) { Task(g,item,editor,{remove=item},true) }
                }
            }
            if(manage || remote==null) {
                if(nearby.isEmpty()) Text(when {
                    discoveryError -> "局域网发现不可用，可手动连接"
                    wait -> "正在查找附近的电脑…"
                    devices.isNotEmpty() -> "未发现其他电脑，可手动连接。"
                    else -> "未发现电脑。请检查同一 Wi-Fi、设备隔离和防火墙。"
                })
                nearby.forEach { (name,address) ->
                    if(devices.none { it.str("host")==address }) OutlinedButton(onClick={
                        if(manage)pair(address) else {host=address;manage=true}
                    }) { Text("$name · $address") }
                }
                if(manage && (manual || available.isEmpty())) {
                    OutlinedTextField(host,{host=it},label={Text("电脑地址 · 例如 192.168.1.8:17421")},singleLine=true)
                    OutlinedButton(onClick={pair(host)},enabled=!busy && host.isNotBlank()){Text("手动连接")}
                } else OutlinedButton(onClick={manage=true;manual=true}) { Text("添加电脑或手动连接") }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun Device(g:Generation,d:JSONObject,remove:()->Unit,act:(suspend ()->Unit)->Unit,test:()->Unit) {
    var name by remember { mutableStateOf(d.str("name")) }
    var editing by remember { mutableStateOf(false) }
    val off=d.optBoolean("off")
    val caps=d.getJSONObject("caps")
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val revoked=d.optBoolean("revoked")
            Text(d.str("name")+" · "+when { revoked->"已撤权";off->"已停用";else->"已配对" },style=MaterialTheme.typography.titleMedium)
            Text(d.str("host")+"  ·  "+d.str("pin").take(12))
            val online by g.reconnect.online.collectAsState()
            if(!off && !revoked && d.str("pin") in online) {
                Text("在线")
                MaterialSyncPane(g,d,act)
                if(caps.preparing()) {
                    Text(caps.preparationHint())
                    if(caps.optBoolean("checking")) LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    Text("配音 · "+caps.installed(true).joinToString("、",transform=::modelName).ifBlank {"缺模型"})
                    Text("识别 · "+caps.installed(false).joinToString("、",transform=::modelName).ifBlank {"缺模型"})
                }
            }
            Row {
                TextButton(onClick=test,enabled=!off){Text(if(revoked)"重新配对" else "测试")}
                TextButton(onClick={editing=!editing}){Text("管理")}
                TextButton(onClick={act { withContext(Dispatchers.IO) {
                    g.saveDevice(d.copyJson().put("off",!off))
                } }}) {Text(if(off)"启用" else "停用")}
                TextButton(onClick=remove){Text("移除")}
            }
            if(editing) {
                OutlinedTextField(name,{name=it.take(32)},singleLine=true,label={Text("设备名称")})
                TextButton(onClick={
                    val value=name
                    act {
                        withContext(Dispatchers.IO) { g.saveDevice(d.copyJson().put("name",value)) }
                        editing=false
                    }
                },enabled=name.isNotBlank()) {Text("保存名称")}
                listOf("tts","captions","text").forEach { kind ->
                    TextButton(onClick={act {
                        withContext(Dispatchers.IO) { g.setDefault(kind,d.str("pin"),"auto") }
                        g.message.value="默认设备已保存"
                    }},enabled=!off && !revoked) {
                        Text("设为"+label(kind)+"默认电脑"+if(g.default(kind)?.str("pin")==d.str("pin"))" ✓" else "")
                    }
                }
            }
        }
    }
}

@Composable
private fun Task(g:Generation,t:JSONObject,editor:EditorViewModel?,remove:()->Unit,current:Boolean=false) {
    val id=t.taskId()
    val status=t.str("state")
    val payload=t.optJSONObject("payload")
    val preview=t.optBoolean("preview")
    var expand by rememberSaveable { mutableStateOf(current) }
    var retry by remember { mutableStateOf(false) }
    if(retry && editor!=null)AlertDialog(onDismissRequest={retry=false},
        title={Text("核对原工程并继续？")},
        text={Text("已存在的片段只重试保存。若上次修改没有保存或已被撤销，将用本机结果补加，不重新请求电脑。")},
        confirmButton={TextButton(onClick={retry=false;g.place(editor,id)}) {Text("核对并继续")}},
        dismissButton={TextButton(onClick={retry=false}) {Text("取消")}})
    val player=remember { lazy { MediaPlayer() } }
    DisposableEffect(player) {onDispose{ if(player.isInitialized())player.value.release() }}
    fun safely(f:()->Unit) { runCatching(f).onFailure { g.message.value=it.reason() } }
    fun play()=safely {
        val media=player.value
        media.reset()
        media.setDataSource(g.wave(id).path)
        media.prepare()
        media.start()
    }
    if(current && preview && status=="已接收") LaunchedEffect(id) { play() }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text(t.str("projectName")+" · "+(if(preview)"试听" else label(t.str("kind")))+" · "+status,
                style=MaterialTheme.typography.titleMedium)
            Text(t.str("name")+" · "+modelName(t.optString("actual",t.optString("resolved",t.str("model")))))
            if(t.has("error"))Text(t.str("error"),color=MaterialTheme.colorScheme.error)
            if(t.has("expires"))Text("暂存至 "+DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(t.getLong("expires"))))
            if(t.unfinished()) {
                Row {
                    TextButton(onClick={g.retry(id)}) {Text("查询原任务")}
                    if(!t.optBoolean("cancel")) TextButton(onClick={safely {g.cancel(id)}}){Text("取消任务")}
                }
            } else {
                if(payload!=null && status!="已保存") {
                    TextButton(onClick={expand=!expand}){Text(if(expand)"收起" else "查看结果")}
                    if(expand && (t.str("kind")=="text" || status=="仅全文")) {
                        Text(payload.str("text"))
                        TextButton(onClick={safely {
                            g.app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("转文字",payload.str("text")))
                            g.message.value="全文已复制"
                        }}) {Text("复制全文")}
                    } else if(expand && status=="待校对") {
                        Text("使用原始分段时间，不启用逐字高亮")
                        val lines=payload.getJSONArray("segments")
                        var page by rememberSaveable { mutableIntStateOf(0) }
                        for(i in page until minOf(lines.length(),page+10)) {
                            val item=lines.getJSONObject(i)
                            OutlinedTextField(item.str("text"),{safely {g.edit(id,i,it)}},modifier=Modifier.fillMaxWidth(),
                                label={Text(item.str("start")+" – "+item.str("end")+" 秒")})
                        }
                        if(lines.length()>10)Row {
                            TextButton(onClick={page-=10},enabled=page>0){Text("上一页")}
                            TextButton(onClick={page+=10},enabled=page+10<lines.length()){Text("下一页")}
                        }
                    }
                }
                if(t.str("kind")=="tts" && g.wave(id).isFile)TextButton(onClick={play()}) {Text("播放配音")}
                if(!preview && status in listOf("待校对","已接收","已入库","待核对","待保存")) {
                    if(editor==null)Text("回到原工程的网络生成面板继续添加")
                    else Button(onClick={
                        if(status in listOf("待保存","待核对","已入库"))retry=true else g.place(editor,id)
                    },enabled=status!="待校对" || expand) {
                        Text(when(status) { "待校对"->"添加字幕"; "待保存"->"重试保存"; "待核对"->"核对并继续";else->"添加配音" })
                    }
                }
                TextButton(onClick=remove){Text("删除记录")}
            }
        }
    }
}
