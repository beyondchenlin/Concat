// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.material.MaterialActionSheet
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.concat.editor.ConcatNative
import app.concat.editor.concat
import app.concat.editor.generation.NetworkPane
import app.concat.editor.generation.LanInvite
import app.concat.editor.generation.discover
import app.concat.editor.generation.withSyncService
import app.concat.editor.generation.endpoint
import app.concat.editor.material.wifiNetwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.quickcut.TextFace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun CloudProjects(target: CloudTarget?, onChanged: () -> Unit, dismiss: () -> Unit) {
    val app = LocalContext.current.concat
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var rememberLogin by remember { mutableStateOf(false) }
    var temporary by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var checkCode by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(true) }
    var lan by remember { mutableStateOf(false) }
    var local by remember { mutableStateOf(CloudLogin.local(app)) }
    var certificate by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    var flags by remember { mutableStateOf(setOf('p')) }
    var nearby by remember { mutableStateOf(emptyMap<String,String>()) }
    var switchInvite by remember { mutableStateOf<CloudInvite?>(null) }
    var incoming by remember { mutableStateOf<CloudInvite?>(null) }
    var unreadable by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current
    var scanned by remember { mutableStateOf<LanInvite?>(null) }
    var manual by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var showBatch by remember { mutableStateOf(false) }
    val dataPrompt = rememberDataPrompt()
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<JSONObject?>(null) }
    var applicant by remember { mutableStateOf<JSONObject?>(null) }
    var connected by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf("") }
    var batch by remember { mutableStateOf(false) }
    var previewSelected by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    fun reset() {
        library = ""
        rows = emptyList()
        connected = false
        message = ""
        pending = null
        selected = ""
        applicant = null
        batch = false
        showBatch = false
        previewSelected = false
        flags = setOf('p')
    }
    fun changeTarget(invite: CloudInvite? = null) {
        busy = true
        reset()
        address=""; secret=""; fingerprint=""; certificate=""; checkCode=""
        temporary=false; saved=false; unreadable=false; pairing=true; rememberLogin=false
        settings = false
        incoming = invite
        CloudLogin.switch(app,!local)
        local=!local
    }
    fun fill(invite: CloudInvite) {
        reset()
        fingerprint = invite.pin
        address = invite.origin
        secret = invite.code
        pairing = true
        manual = false
        settings = false
    }
    fun useLogin(login: CloudLogin) {
        address = login.origin
        secret = login.token
        checkCode = login.check
        certificate = login.certificate
        pairing = false
        saved = true
        rememberLogin = true
    }
    fun readCode(contents: String) {
        scanning = false
        val invite = runCatching { CloudInvite.parse(contents) }.getOrNull()
        val computer = runCatching { LanInvite.parse(contents) }.getOrNull()
        when {
            computer != null -> scanned = computer
            invite == null -> message = "请扫描 BK CUT 生成的同步二维码。"
            (invite.pin.isNotEmpty() == local) && (saved || unreadable) ->
                message = "已保留当前连接。更换前请在连接管理中移除此连接。"
            else -> switchInvite = invite
        }
    }
    fun directoryKey() = if (library.isEmpty()) "" else "library:$library"
    fun submit(key: String = "", confirmation: JSONObject? = null, metered: Boolean = false, receipt: String = "") {
        if (busy) return
        // A failed confirmation must never leave a clickable proof behind
        // while replacing the plan with an error message.
        if (confirmation != null) pending = null
        val origin = runCatching { cloudOrigin(address) }.getOrNull()
        if (origin == null) { message = "请输入 HTTPS 主机地址，不含路径"; return }
        var token = secret.trim()
        if (local && (app.wifiNetwork()==null || !origin.endsWith(":17423") ||
                runCatching { endpoint(origin.removePrefix("https://")) }.isFailure)) {
            connected = false
            message = "请连接 Wi-Fi 并选择局域网电脑，端口为 17423"
            return
        }
        if (local && pairing && !Regex("[A-F0-9]{12}([A-F0-9]{52})?").matches(fingerprint)) {
            message = "请扫码或填写电脑上显示的 12 位证书指纹"
            return
        }
        val network = app.getSystemService(ConnectivityManager::class.java)
        // Pairing and directory checks never transfer project files. Ask about
        // data usage only when an actual sync action may use a metered network.
        val metadataOnly = confirmation == null
        val guard = if (metered || metadataOnly) null else network
        if (network?.activeNetwork == null) {
            connected = false
            message = "未连接网络，请检查网络后重试。"
            return
        }
        if (!metadataOnly && !metered && network.isActiveNetworkMetered) {
            pending = confirmation
            dataPrompt { submit(key, confirmation, metered = true) }
            return
        }
        if (pairing && !Regex("[A-Za-z0-9_-]{22}").matches(token)) {
            message = "请输入完整的 22 位配对码。"
            return
        }
        busy = true
        connected = false
        showBatch = false
        selected = key
        message = if (pairing) "正在配对…" else "正在核对版本和素材…"
        scope.launch {
            var refresh = false
            try {
                if (pairing) {
                    val login = withContext(Dispatchers.IO) {
                        CloudLogin.claim(app, CloudInvite(origin, token, fingerprint))
                    }
                    reset()
                    useLogin(login)
                    // Verify by reading the authenticated directory, even if the
                    // claim reply was lost. Never retry the one-time code.
                    token = login.token
                    message = "正在验证连接…"
                }
                val result = withContext(Dispatchers.IO) {
                    val faces = JSONObject()
                    TextFace.entries.filter { it.file.isNotEmpty() }.forEach {
                        faces.put(it.family, it.file.substringAfterLast('/'))
                    }
                    val fonts = confirmation?.optJSONArray("fonts") ?: JSONArray()
                    for (i in 0 until fonts.length()) {
                        checkNotNull(app.quickProjects.fontCommand(fonts.getString(i))) { "该工程使用了不支持的字体" }
                    }
                    val request = JSONObject().put("url", origin).put("token", token)
                        .put("key", key).put("confirm", confirmation?.optString("confirm").orEmpty())
                        .put("faces", faces).put("localPath", target?.path.orEmpty())
                    if (local) {
                        check(certificate.isNotEmpty())
                        request.put("lanCert",certificate)
                    }
                    val scopeFlags = when {
                        key.startsWith("full:") || key.startsWith("library:") -> key.split(':')[1]
                        key.startsWith("upload:lib:") || key.startsWith("download:lib:") -> key.split(':')[2]
                        else -> ""
                    }
                    if (scopeFlags.isNotEmpty()) request.put("inventory", app.inventory(scopeFlags))
                    val policy = if(local) WifiGuard(app, metered || metadataOnly) else guard
                    JSONObject(ConcatNative.cloudSyncChecked(request.toString(), policy)).also { response ->
                        response.optJSONArray("imports")?.takeIf { it.length()>0 }?.let {
                            response.put("message",response.optString("message")+"\n"+app.importAdditions(it))
                        }
                    }
                }
                connected = !result.has("error")
                pending = result.takeIf { it.has("confirm") }
                applicant = result.optJSONObject("pendingDevice")
                when {
                    result.has("error") -> {
                        val error = result.getString("error")
                        if (error.startsWith("素材缺失或路径不可用")) {
                            connected = true
                            message = "无法读取工程原片。请打开工程，重新关联素材后再上传。"
                        } else {
                            batch = false
                            rows = emptyList()
                            message = if (checkCode.isNotEmpty() && "设备码" in error)
                                "尚未连接。若对端要求核对，请完成核对后重试。"
                            else error.replace("允许计费网络", "允许使用流量")
                        }
                    }
                    result.has("rows") -> {
                        // Private library lists use their own directional keys and do not return the project flag.
                        val category = if (key.startsWith("library:")) key.substringAfter(':') else ""
                        if (category.isEmpty() && !result.optBoolean("explicitDirection")) {
                            message = "请升级原生引擎，当前版本不能保证上传下载方向。"
                            return@launch
                        }
                        if (rememberLogin && (!saved || checkCode.isNotEmpty())) {
                            val login = CloudLogin(origin, token, certificate=certificate)
                            withContext(Dispatchers.IO) { login.save(app) }
                            useLogin(login)
                        }
                        settings = false
                        temporary = !saved
                        manual = false
                        val all = result.getJSONArray("rows")
                        library = category
                        batch = target == null && result.optBoolean("canCreate")
                        rows = List(all.length()) { all.getJSONObject(it) }
                            .filter { target == null || it.optString("path") == target.path }
                        if (category.isNotEmpty()) rows.forEach { row ->
                            // Earlier native builds listed originals under lib:m, even for library:mo.
                            val itemKey = row.getString("key")
                            val prefix = if (category == "mo" && itemKey.startsWith("lib:m:")) "lib:m:" else "lib:$category:"
                            require(itemKey.startsWith(prefix) && ':' !in itemKey.removePrefix(prefix))
                            if (category == "mo") row.put("key", "lib:mo:" + itemKey.removePrefix(prefix))
                        }
                        previewSelected = target != null && rows.size == 1 &&
                            (target.upload != null || (rows.single().optInt("revision", -1) == 0 &&
                                rows.single().optBoolean("canUpload") && !rows.single().optBoolean("canDownload")))
                        message = when {
                            target != null && rows.isEmpty() -> "未找到可用绑定，请保存原生工程并核对权限。"
                            target?.upload == false && rows.none { it.optBoolean("canDownload") } ->
                                "此工程尚未上传。可在首页云同步浏览远端工程。"
                            category.isNotEmpty() -> when {
                                rows.isEmpty() -> "没有需要补齐的条目"
                                category == "c" -> "仅列单边文案。下载后在工程文案库的「待导入」领取。"
                                category == "mo" -> "包含可用原片，确认前请核对大小。"
                                category == "m" -> "只传视频资料，不含原片、私人备注和学习稿。"
                                else -> "仅列单边 BGM，下载后存入常用 BGM。"
                            }
                            rows.isEmpty() -> "暂无可同步的工程"
                            else -> ""
                        }
                    }
                    else -> {
                        message = result.optString("message")
                        if (pending == null) {
                            batch = false
                            rows = emptyList()
                            onChanged()
                            refresh = target == null && key.isNotEmpty()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsatisfiedLinkError) {
                message = "当前原生引擎未包含云同步，请使用配套版本。"
            } catch (e: Exception) {
                message = if (pairing && e is IllegalStateException) e.message.orEmpty()
                    else "操作未完成，请检查连接、安全存储和工程素材。"
            } finally {
                if (receipt.isNotBlank()) message = listOf(receipt, message).filter { it.isNotBlank() }.joinToString("\n")
                busy = false
                scroll.scrollTo(0)
            }
            // Refresh only the directory. Never replay a confirmed operation or a project shortcut.
            if (refresh) submit(directoryKey(), receipt = message)
        }
    }

    LaunchedEffect(lifecycle,local,saved,lan,manual) {
        nearby=emptyMap()
        if(!local || saved || lan || !manual) return@LaunchedEffect
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            flow {
                while(currentCoroutineContext().isActive) { emit(app.wifiNetwork());delay(1000) }
            }.distinctUntilChanged().collectLatest { network ->
                nearby=emptyMap()
                if(network!=null) try {
                    app.generation.discover(syncOnly=true).collect { candidate ->
                        if(app.wifiNetwork()==network) nearby=nearby.withSyncService(candidate)
                    }
                } catch(e:CancellationException){ throw e }
                catch(_:Exception){message="查找受限，可扫码或手填地址"}
                finally { nearby=emptyMap() }
            }
        }
    }
    LaunchedEffect(local) {
        val invite = incoming
        incoming = null
        try {
            val login = withContext(Dispatchers.IO) { CloudLogin.load(app, includePending = true) }
            if (login != null) {
                useLogin(login)
                if (invite != null) message = "已有连接，未使用新二维码。更换前请在连接管理中移除此连接。"
            } else if (invite != null) fill(invite)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unreadable = true
            message = "无法读取保存的连接，请在连接管理中移除此连接后重新配对。"
        } finally { busy = false }
        if (invite != null && !saved && !unreadable) submit()
        else if (invite == null && saved) submit()
    }
    // A new local project has only one possible direction. Preview it without
    // committing. Existing bindings still let the user choose the direction.
    LaunchedEffect(previewSelected, busy) {
        if (previewSelected && !busy) {
            previewSelected = false
            val upload = target?.upload ?: true
            val row = rows.singleOrNull() ?: return@LaunchedEffect
            if (row.optBoolean(if (upload) "canUpload" else "canDownload")) submit(cloudKey(row, upload))
        }
    }
    switchInvite?.let { invite ->
        val isComputer = invite.pin.isNotEmpty()
        AlertDialog(
            onDismissRequest = { switchInvite = null },
            title = { Text(if (isComputer) "连接这台电脑？" else "连接此服务器？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(invite.origin, style = MaterialTheme.typography.titleMedium)
                    Text("请确认这是你自己的设备。配对后可读写全部个人工程，文案、音乐和素材按出码时的授权同步。")
                    Text("配对仅查看目录，不会自动上传或下载。")
                }
            },
            confirmButton = { Button(onClick = {
                switchInvite = null
                if (isComputer != local) changeTarget(invite)
                else { fill(invite); submit() }
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { switchInvite = null }) { Text("取消") } }
        )
        return
    }
    if (scanned != null && !lan) {
        AlertDialog(onDismissRequest = { scanned = null },
            title = { Text("这是语音服务二维码") },
            text = { Text("语音服务与同步连接分别授权。要同步工程，请扫描「局域网同步」里的二维码。") },
            confirmButton = { TextButton(onClick = { lan = true }) { Text("打开网络服务") } },
            dismissButton = { TextButton(onClick = { scanned = null }) { Text("取消") } })
        return
    }
    if (lan) {
        Dialog(onDismissRequest = { lan = false; scanned = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize().safeDrawingPadding()) { NetworkPane(onBack = { lan = false; scanned = null }, scanned = scanned) }
        }
        return
    }
    val setup = !saved && !temporary && !unreadable && pending == null
    fun back() {
        when {
            pending != null -> { pending = null; message = "" }
            scanning -> scanning = false
            settings -> settings = false
            showBatch -> showBatch = false
            manual && setup -> {
                manual = false; pairing = true; rememberLogin = false
                address = ""; secret = ""; fingerprint = ""; reset()
            }
            else -> dismiss()
        }
    }
    val directory = !setup && !scanning && !settings && !showBatch && pending == null
    val title = when {
        scanning -> "扫码配对"
        settings -> "连接管理"
        showBatch -> "批量同步"
        manual && setup -> "手动连接"
        pending != null && selected.startsWith("upload:lib:") -> "核对上传内容"
        pending != null && selected.startsWith("download:lib:") -> "核对下载内容"
        pending != null && selected.startsWith("upload:") -> "上传工程"
        pending != null && selected.startsWith("download:") -> "下载工程"
        target?.upload == true -> "上传工程"
        target?.upload == false -> "下载工程"
        else -> "云同步"
    }
    LaunchedEffect(title, pending) { scroll.scrollTo(0) }
    MaterialActionSheet(title, onDismiss = { if (!busy) back() }, scrollable = false,
        headerAction = {
            if (directory && (saved || temporary) && !busy) IconAction(ConcatIcons.Reset, "刷新", onClick = { submit(directoryKey()) },
                size = 19.dp, box = 40.dp)
        },
        footer = if (!busy && (pending != null || (setup && manual && !scanning))) ({
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = ::back, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(enabled = address.isNotBlank() && secret.isNotBlank(), modifier = Modifier.weight(1f),
                    onClick = { if (pending == null) submit() else submit(selected, pending) }) {
                    Text(when {
                        pending == null -> if (pairing) "确认" else "连接"
                        selected.startsWith("batch:") || selected.startsWith("full:") -> "确认执行"
                        selected.startsWith("upload:") -> "确认上传"
                        else -> "确认下载"
                    })
                }
            }
        }) else null
    ) {
        CompositionLocalProvider(LocalContentColor provides ConcatColors.fgMuted) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (scanning) {
                    Text("将电脑或服务器上的 BK CUT 配对二维码放入框内。")
                    PairingCamera(::readCode)
                    if (setup) TextButton(onClick = { scanning = false; manual = true }) { Text("手动输入配对码") }
                    return@Column
                }
                if (!directory && !settings) target?.let { Text(it.name, style = MaterialTheme.typography.titleMedium) }
                if (setup && !busy && !manual && !settings) {
                    Text("在电脑的「BK CUT 局域网同步」或服务器上生成配对码，再用手机扫码。")
                    Button(onClick = { message = ""; scanning = true }, modifier = Modifier.fillMaxWidth()) { Text("扫码配对") }
                    TextButton(onClick = { message = ""; manual = true }, modifier = Modifier.fillMaxWidth()) { Text("手动输入配对码") }
                }
                if (setup && manual && !settings) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (local) "局域网电脑" else "服务器", modifier = Modifier.weight(1f))
                        TextButton(enabled = !busy, onClick = { changeTarget() }) { Text(if (local) "改连服务器" else "改连电脑") }
                    }
                    if (local) {
                        Text(if (nearby.isEmpty()) "连接电脑所在的 Wi-Fi，或手动填写电脑地址。" else "选择附近的电脑")
                        nearby.values.distinct().forEach { host ->
                            TextButton(enabled = !busy, onClick = {
                                address = "https://$host"; fingerprint = ""; secret = ""; reset()
                            }) { Text(host) }
                        }
                    }
                    OutlinedTextField(address, { address = it; secret = ""; fingerprint = ""; reset() }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, label = { Text(if (local) "电脑地址（含 https://）" else "服务器地址（含 https://）") })
                    if (local) OutlinedTextField(fingerprint, { fingerprint = it.trim().uppercase() }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, label = { Text("电脑上显示的 12 位证书指纹") })
                    OutlinedTextField(secret, {
                        if (pairing && it.trimStart().startsWith("{")) readCode(it)
                        else { secret = it; reset() }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(if (pairing) "一次性配对码" else "设备码") },
                        visualTransformation = PasswordVisualTransformation())
                    if (pairing) Text("配对码 5 分钟内有效。确认后可读写全部个人工程，请核对地址。")
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(rememberLogin, { rememberLogin = it }, enabled = !busy)
                        Text("验证后加密保存连接")
                    }
                    if (!local) TextButton(enabled = !busy, onClick = {
                        pairing = !pairing; secret = ""; rememberLogin = false; reset()
                    }) { Text(if (pairing) "连接旧版服务器" else "返回配对码") }
                }
                if (directory && !busy) {
                    CloudDevice(local, connected, manage = { settings = true })
                    if (target == null && (batch || library.isNotEmpty())) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("" to "工程", "m" to "视频", "b" to "BGM", "c" to "文案").forEach { (id, label) ->
                                FilterChip(selected = library.take(1) == id, label = { Text(label) },
                                    onClick = { submit(if (id.isEmpty()) "" else "library:$id") })
                            }
                        }
                        if (library.startsWith("m")) Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(library == "mo", onCheckedChange = { submit(if (it) "library:mo" else "library:m") })
                            Text("包含原片")
                        }
                    }
                    if (checkCode.isNotEmpty()) {
                        Text("核对码  $checkCode", style = MaterialTheme.typography.titleMedium)
                        Text("旧版或开启复核的服务需在对端核对。若已过期，请移除此连接并重新扫码。")
                    }
                }
                if (setup && !manual && !settings && !busy && CloudLogin.hasOther(app)) {
                    TextButton(onClick = { settings = true }) { Text("切换已保存的连接") }
                }
                if (settings) {
                    if (address.isNotEmpty()) {
                        Text(address, style = ConcatType.body)
                        HorizontalDivider(color = ConcatColors.line)
                    }
                    if (message.isNotBlank() && !connected) Text(message)
                    CloudSetting(ConcatIcons.CloudSync, if (local) "切换至服务器" else "切换至局域网电脑") { changeTarget() }
                    if (!setup) {
                        CloudSetting(ConcatIcons.Frame, "扫码连接其他设备") { message = ""; scanning = true }
                        HorizontalDivider(color = ConcatColors.line)
                        CloudSetting(ConcatIcons.Trash, "移除此连接", danger = true) {
                            if (!temporary) CloudLogin.forget(app)
                            temporary = false
                            address = ""; secret = ""; checkCode = ""; saved = false; unreadable = false
                            certificate = ""; fingerprint = ""; settings = false; manual = false
                            rememberLogin = false; pairing = true; reset()
                            message = "已移除本机连接。要撤销授权，请在对端移除这台手机。"
                        }
                    }
                    return@Column
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val plan = pending
                if (plan?.optString("action") == "upload" && selected.startsWith("upload:")) {
                    var details by remember(plan) { mutableStateOf(false) }
                    val row = rows.find { "upload:" + it.getString("key") == selected }
                    if (row != null && target == null) {
                        val revision = row.optLong("revision")
                        val name = row.getString("label").substringAfter(" · ")
                        Text(if (revision > 0) name.substringBeforeLast(" · v$revision · ") else name,
                            style = ConcatType.title, color = ConcatColors.fg)
                    }
                    Text("上传到 $address", style = ConcatType.body)
                    val bytes = plan.optLong("mediaBytes", -1)
                    if (bytes >= 0) Text("预计新增素材 " + android.text.format.Formatter.formatFileSize(app, bytes),
                        style = ConcatType.body, color = ConcatColors.fg)
                    Text("将上传工程和全部引用素材，包括工程外和未放入时间轴的原片。工程成员可以下载这些文件。")
                    TextButton(onClick = { details = !details }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (details) "收起上传详情" else "查看版本和文件明细")
                    }
                    if (details) Text(message, style = ConcatType.label)
                } else if (message.isNotBlank()) Text(message)
                if (pending == null && !busy) {
                    if (!showBatch) applicant?.let { a ->
                        Text("新设备 " + a.optString("label") + " · 核对码 " + a.optString("check"))
                        Text("批准后可读写全部个人工程。请在手机上核对相同代码。")
                        Row {
                            TextButton(onClick = { submit("deny:" + a.getString("request")) }) { Text("拒绝") }
                            TextButton(onClick = { submit("approve:" + a.getString("request")) }) { Text("一致，批准") }
                        }
                    }
                    if (batch && showBatch) {
                        Text("仅上传已绑定工程。私人库需单独授权，素材默认只传资料。文案取自最近工程，排除自动收录的历史稿，下载后进入待导入。")
                        listOf('p' to "工程", 'c' to "文案", 'b' to "常用 BGM", 'm' to "素材资料", 'o' to "同时传素材原片").forEach { (k,label) ->
                            if(k!='o' || 'm' in flags) Row(verticalAlignment=Alignment.CenterVertically) {
                                Checkbox(k in flags,{on->
                                    flags=if(on) flags+k else if(k=='m') flags-'m'-'o' else flags-k
                                })
                                Text(label)
                            }
                        }
                        Row {
                            TextButton(enabled=flags.isNotEmpty(),onClick = { submit(fullKey(flags,"upload")) }) { Text("上传") }
                            TextButton(enabled=flags.isNotEmpty(),onClick = { submit(fullKey(flags,"download")) }) { Text("下载") }
                            TextButton(enabled=flags.isNotEmpty(),onClick = { submit(fullKey(flags,"both")) }) { Text("双向补齐") }
                        }
                    }
                    if (directory) CloudRows(rows, target, batch && library.isEmpty(), privateLibrary = library.isNotEmpty(), openBatch = { showBatch = true }, submit = { submit(it) })
                }
                if (pending != null) Text("请先保存并关闭工程，传输期间保持应用在前台。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}


@Composable
internal fun rememberDataPrompt(): (() -> Unit) -> Unit {
    var action by remember { mutableStateOf<(() -> Unit)?>(null) }
    action?.let { proceed ->
        AlertDialog(onDismissRequest = { action = null },
            title = { Text("使用流量同步？") },
            text = { Text("当前网络可能按流量收费，传输视频会消耗较多流量。也可以连接 Wi-Fi 后再试。") },
            confirmButton = { TextButton(onClick = { action = null; proceed() }) { Text("本次允许") } },
            dismissButton = { TextButton(onClick = { action = null }) { Text("取消") } })
    }
    return { action = it }
}
