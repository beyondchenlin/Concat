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
import app.concat.editor.ui.editor.AutoCaptionReviewToggle
import app.concat.editor.settings.DEFAULT_CAPTION_REVIEW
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
                         scanned:LanInvite?=null, speechPosition:(()->Double?)?=null,
                         autoReview:Boolean=DEFAULT_CAPTION_REVIEW, changeAutoReview:((Boolean)->Unit)?=null,
                         clips:@Composable ()->Unit={}) {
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
            text={Text(destination+"\n\n音频或配音文案只发给选定电脑，不上传工程。连接器在领取后清理结果，未领取保留 24 小时。LocalAI 可能另存推理记录。")},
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
                Text("模型中心与网络服务",style=MaterialTheme.typography.titleLarge)
                Text("LocalAI 在模型电脑启动独立连接器（17425）。使用桌面内置模型请打开手机协同（17421）。同步连接单独设置。")
                if(scanned==null) ModelScanner { address,pin ->
                    act { code=g.connect(address,true,pin);if(code.isBlank())g.message.value="已连接" }
                }
                if (scanned!=null && code.isEmpty()) {
                    Text("扫码识别 · "+scanned.address+"\n核对证书后发起语音配对。工程和素材请在「同步连接」单独配置。")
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
                    Device(g,d,{remove=d},::act, onDefault = { task, selected ->
                        // Management shares this composition. Adopt an explicit
                        // choice immediately, without rerouting on device removal.
                        if (task == kind) {
                            chosen = d.str("pin")
                            model = selected
                        }
                    }) {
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
                    if (kind == "captions" && changeAutoReview != null) {
                        AutoCaptionReviewToggle(autoReview, changeAutoReview)
                    }
                }
                Text("局域网自动发现",style=MaterialTheme.typography.titleMedium)
                if(chosen.isNotEmpty() && remote==null) Text("服务已移除或停用，请重新选择")
                available.forEach { d ->
                    FilterChip(remote==d,onClick={ chosen=d.str("pin");model="auto" },
                        label={Text(d.str("name")+" · "+d.str("host"))})
                }
                if(remote!=null) {
                    val caps=remote.getJSONObject("caps")
                    val options=caps.installed(speech,kind)
                    val resolved=options.resolveModel(model)
                    val connected=remote.str("pin") in online
                    val ready=connected && resolved!=null
                    val failure=failures[remote.connectionKey()]
                    Text(when {
                        failure!=null -> "自动重连中 · $failure"
                        !connected -> "正在检查连接"
                        caps.preparing() -> caps.preparationHint()
                        caps.str("providerStatus").isNotBlank() -> caps.str("providerStatus")
                        !ready -> "所选模型不可用，请重新选择或在电脑安装"
                        else -> (if(caps.localAi())"LocalAI · " else "电脑本地计算 · ")+modelName(resolved!!)+" · "+
                            if(caps.optInt("queued")>0)"需排队" else if(caps.localAi())"已登记" else "模型已就绪"
                    })
                    if(connected && failure==null && caps.optBoolean("checking")) LinearProgressIndicator(Modifier.fillMaxWidth())
                    val choices=listOf("auto")+options
                    Actions(*choices.map(::modelName).toTypedArray(),selected=modelName(model)) { name ->
                        model=choices.first {modelName(it)==name}
                    }
                    if(speech && caps.localAi()) Text("音色 · 模型中心默认")
                    else if(speech) {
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
                        val position=if (speechPosition != null) speechPosition() else editor.ui.value.position
                        val selected=if(speech)null else clip
                        val taskKind=kind
                        val review = taskKind == "captions" && autoReview
                        val selectedModel=model
                        val selectedVoice=when { !speech->""; caps.localAi()->"default";else->voice }
                        act {
                            checkNotNull(position) { "原文字片段已删除，请重新选择" }
                            val approved=g.snapshot(editor.path,selected)
                            val details=if(speech) {
                                val tone=if(caps.localAi()) "默认音色" else selectedVoice
                                "配音 · $tone\n发送 ${text.length} 个字符，取回 WAV 音频。" +
                                    (if(preview) "只试听。" else "添加到原播放头位置。")
                            } else {
                                val item=editor.ui.value.view?.clips?.firstOrNull { it.id==selected } ?: error("请重新选择片段")
                                val seconds=approved.getJSONObject("source").getDouble("duration")
                                val budget = caps.optLong("maxInput",32000044L)
                                check(seconds <= (budget - 44) / 32000.0) { "所选音频超过服务上限，请缩短片段后重试" }
                                val size = android.text.format.Formatter.formatShortFileSize(g.app, (seconds * 32000).toLong() + 44)
                                item.name.take(48)+" · 时间线 %.2f 秒\n只发送 %.2f 秒音频，约 %s。".format(approved.getDouble("at"),seconds,size) +
                                    if(taskKind=="text") "只取回文字。" else "取回全文和字幕时间，校对后再添加。无时间时只保留文字。"
                            }
                            destination=remote.str("name")+" · "+remote.str("host")+"\n"+modelName(resolved!!)+" · "+details
                            if (review) destination += "\n已配置 AI 时，自动发送每处断点左右各最多 6 个汉字给当前模型，可能产生费用。"
                            send={ act {
                                active=withContext(Dispatchers.IO) {
                                    g.submit(editor,remote,taskKind,selectedModel,selectedVoice,text,selected,preview,position,approved,review)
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
                    OutlinedTextField(host,{host=it},label={Text("电脑地址 · 例如 192.168.1.8:17425")},singleLine=true)
                    OutlinedButton(onClick={pair(host)},enabled=!busy && host.isNotBlank()){Text("手动连接")}
                } else OutlinedButton(onClick={manage=true;manual=true}) { Text("添加电脑或手动连接") }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun Device(g:Generation,d:JSONObject,remove:()->Unit,act:(suspend ()->Unit)->Unit,
                   onDefault:(String,String)->Unit,test:()->Unit) {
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
                if(!caps.localAi()) MaterialSyncPane(g,d,act)
                else Text(caps.str("providerStatus").ifBlank { "LocalAI · 仅语音，不含工程或素材权限" })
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
                    val choices=caps.installed(kind=="tts",kind)
                    val current=g.default(kind)?.takeIf {it.str("pin")==d.str("pin")}
                    if(choices.isNotEmpty() && !off && !revoked) {
                        Text(label(kind)+"默认模型")
                        val ids=listOf("auto")+choices
                        Actions(*ids.map(::modelName).toTypedArray(),selected=current?.let {modelName(it.str("model"))}.orEmpty()) { name ->
                            val selected=ids.first {modelName(it)==name}
                            act {
                                withContext(Dispatchers.IO) { g.setDefault(kind,d.str("pin"),selected) }
                                onDefault(kind, selected)
                                g.message.value="已设为"+label(kind)+"默认服务 · "+name
                            }
                        }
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
    var checking by remember(id) { mutableStateOf(false) }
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
                if (status == "接收中" && t.optBoolean("reviewStarted")) Text("正在检查字幕断点")
                Row {
                    TextButton(onClick={g.retry(id)}) {Text("查询原任务")}
                    if(!t.optBoolean("cancel")) TextButton(onClick={safely {g.cancel(id)}}){Text("取消任务")}
                }
            } else {
                if(payload!=null && t.str("kind")=="captions" && status!="仅全文" && payload.str("text").isNotBlank()) {
                    TextButton(onClick={safely {
                        g.app.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                            ClipData.newPlainText("识别原文",payload.str("text")))
                        g.message.value="已复制识别原文"
                    }}) { Text("复制识别原文") }
                }
                if(payload!=null && status!="已保存") {
                    TextButton(onClick={expand=!expand}){Text(if(expand)"收起" else "查看结果")}
                    if(expand && (t.str("kind")=="text" || status=="仅全文")) {
                        Text(payload.str("text"))
                        TextButton(onClick={safely {
                            g.app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("转文字",payload.str("text")))
                            g.message.value="全文已复制"
                        }}) {Text("复制全文")}
                    } else if(expand && status=="待校对") {
                        Text("时间从所选音频开头算起。修改文字后，该句仅保留整句时间。")
                        CaptionProofreading(g, t, checking) { checking = it }
                        val lines=payload.getJSONArray("segments")
                        var page by rememberSaveable { mutableIntStateOf(0) }
                        for(i in page until minOf(lines.length(),page+10)) {
                            val item=lines.getJSONObject(i)
                            OutlinedTextField(item.str("text"),{safely {g.edit(id,i,it)}},modifier=Modifier.fillMaxWidth(), enabled = !checking,
                                label={Text(item.str("start")+" – "+item.str("end")+" 秒")})
                            val words = remember(item) { item.validatedWords() }
                            if (words != null) {
                                var details by remember(id, i) { mutableStateOf(false) }
                                TextButton(onClick = { details = !details }) {
                                    Text(if (details) "收起字词时间" else "查看字词时间")
                                }
                                if (details) Text((0 until words.length()).joinToString("  ·  ") { j ->
                                    val word = words.getJSONObject(j)
                                    word.str("text") + " " + word.str("start") + "–" + word.str("end") + " 秒"
                                }, style = MaterialTheme.typography.bodySmall)
                            }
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
                    },enabled=!checking && (status!="待校对" || expand)) {
                        Text(when(status) { "待校对"->"添加字幕"; "待保存"->"重试保存"; "待核对"->"核对并继续";else->"添加配音" })
                    }
                }
                TextButton(onClick=remove){Text("删除记录")}
            }
        }
    }
}

@Composable
private fun ModelScanner(onConnect:(String,String)->Unit) {
    var scanning by remember { mutableStateOf(false) }
    var candidate by remember { mutableStateOf<LanInvite?>(null) }
    var error by remember { mutableStateOf("") }
    if(scanning) {
        TextButton(onClick={scanning=false}) {Text("取消扫码")}
        app.concat.editor.ui.projects.PairingCamera { raw ->
            scanning=false
            candidate=runCatching { LanInvite.parse(raw) }.getOrNull()
            error=if(candidate==null)"请扫描语音连接器的二维码。同步库请在同步连接配对。" else ""
        }
    } else OutlinedButton(onClick={scanning=true;error=""}) {Text("扫码连接模型电脑")}
    if(error.isNotEmpty()) Text(error)
    candidate?.let { invite ->
        AlertDialog(onDismissRequest={candidate=null},title={Text("连接语音服务？")},
            text={Text(invite.address+" · 请在电脑端核对配对码。不会更改同步连接。")},
            confirmButton={TextButton(onClick={candidate=null;onConnect(invite.address,invite.pin)}){Text("核验证书")}},
            dismissButton={TextButton(onClick={candidate=null}){Text("取消")}})
    }
}
