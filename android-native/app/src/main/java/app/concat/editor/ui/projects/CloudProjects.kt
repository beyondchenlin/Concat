// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ui.theme.ConcatType
import android.net.ConnectivityManager
import androidx.activity.compose.rememberLauncherForActivityResult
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
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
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
    var metered by remember { mutableStateOf(false) }
    var rememberLogin by remember { mutableStateOf(false) }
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
    var legacyWarning by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<JSONObject?>(null) }
    var applicant by remember { mutableStateOf<JSONObject?>(null) }
    var batch by remember { mutableStateOf(false) }
    var previewSelected by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    fun reset() {
        rows = emptyList()
        message = ""
        pending = null
        selected = ""
        applicant = null
        batch = false
        previewSelected = false
        flags = setOf('p')
    }
    fun changeTarget(invite: CloudInvite? = null) {
        busy = true
        reset()
        address=""; secret=""; fingerprint=""; certificate=""; checkCode=""
        saved=false; unreadable=false; pairing=true; rememberLogin=false; metered=false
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
        message = if (local) "请核对电脑地址，提交后在电脑端批准。" else "请核对域名，提交后在服务器或所有者设备上批准。"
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
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents == null) {
            message = "未扫码，可手动填写地址与配对码。"
        } else {
            val invite = runCatching { CloudInvite.parse(contents) }.getOrNull()
            val computer = runCatching { LanInvite.parse(contents) }.getOrNull()
            if (computer != null) {
                scanned = computer
                lan = true
            } else if (invite == null) message = "无法识别此码，请扫描 BK CUT 服务器或电脑生成的配对码。"
            else if (invite.pin.isNotEmpty() != local) switchInvite = invite
            else if (saved || unreadable) message = "已保留原连接，更换地址前请先忘记本机连接。"
            else fill(invite)
        }
    }
    fun submit(key: String = "", confirmation: JSONObject? = null) {
        if (busy) return
        // A failed confirmation must never leave a clickable proof behind
        // while replacing the plan with an error message.
        if (confirmation != null) pending = null
        val origin = runCatching { cloudOrigin(address) }.getOrNull()
        if (origin == null) { message = "请输入 HTTPS 主机地址，不含路径"; return }
        val token = secret.trim()
        if (local && (app.wifiNetwork()==null || !origin.endsWith(":17423") ||
                runCatching { endpoint(origin.removePrefix("https://")) }.isFailure)) {
            message = "请连接 Wi-Fi 并选择局域网电脑，端口为 17423"
            return
        }
        if (local && pairing && !Regex("[A-F0-9]{12}([A-F0-9]{52})?").matches(fingerprint)) {
            message = "请扫码或填写电脑上显示的 12 位证书指纹"
            return
        }
        val network = app.getSystemService(ConnectivityManager::class.java)
        val guard = if (metered) null else network
        if (!metered && (network == null || network.isActiveNetworkMetered)) {
            message = "请连接 Wi-Fi 或允许本次使用计费网络。"
            return
        }
        if (pairing && !Regex("[A-Za-z0-9_-]{22}").matches(token)) {
            message = "请输入 22 位一次性配对码，旧设备码请切换入口。"
            return
        }
        busy = true
        selected = key
        message = if (pairing) "正在申请配对…" else "正在核对版本和素材…"
        scope.launch {
            try {
                if (pairing) {
                    val login = withContext(Dispatchers.IO) {
                        CloudLogin.claim(app, CloudInvite(origin, token, fingerprint))
                    }
                    reset()
                    useLogin(login)
                    message = "等待核对。若服务器没有收到申请，请检查网络，忘记本机申请后重新扫码。"
                    return@launch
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
                    if (key.startsWith("full:")) request.put("inventory",app.inventory(key.split(':')[1]))
                    val policy = if(local) WifiGuard(app,metered) else guard
                    JSONObject(ConcatNative.cloudSyncChecked(request.toString(), policy)).also { response ->
                        response.optJSONArray("imports")?.takeIf { it.length()>0 }?.let {
                            response.put("message",response.optString("message")+"\n"+app.importAdditions(it))
                        }
                    }
                }
                pending = result.takeIf { it.has("confirm") }
                applicant = result.optJSONObject("pendingDevice")
                when {
                    result.has("error") -> {
                        batch = false
                        rows = emptyList()
                        message = if (checkCode.isNotEmpty() && "设备码" in result.getString("error"))
                            "尚未获批。若已拒绝或超过 5 分钟，请忘记此申请后重新扫码。"
                            else result.getString("error")
                    }
                    result.has("rows") -> {
                        if (!result.optBoolean("explicitDirection")) {
                            message = "请升级原生引擎，当前版本不能保证上传下载方向。"
                            return@launch
                        }
                        if (rememberLogin && (!saved || checkCode.isNotEmpty())) {
                            val login = CloudLogin(origin, token, certificate=certificate)
                            withContext(Dispatchers.IO) { login.save(app) }
                            useLogin(login)
                        }
                        val all = result.getJSONArray("rows")
                        batch = target == null && result.optBoolean("canCreate")
                        rows = List(all.length()) { all.getJSONObject(it) }
                            .filter { target == null || it.optString("path") == target.path }
                        previewSelected = target != null && rows.size == 1 &&
                            (target.upload != null || (rows.single().optInt("revision", -1) == 0 &&
                                rows.single().optBoolean("canUpload") && !rows.single().optBoolean("canDownload")))
                        message = when {
                            target != null && rows.isEmpty() -> "未找到可用绑定，请保存原生工程并核对权限。"
                            target?.upload == false && rows.none { it.optBoolean("canDownload") } ->
                                "此工程尚未上传。可在首页云同步浏览远端工程。"
                            rows.isEmpty() -> "已连接，暂无可用工程。"
                            else -> "已连接。选择操作后先核对版本及原片。"
                        }
                    }
                    else -> {
                        message = result.optString("message")
                        if (pending == null) {
                            batch = false
                            rows = emptyList()
                            onChanged()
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
                busy = false
                scroll.scrollTo(0)
            }
        }
    }

    LaunchedEffect(lifecycle,local,saved,lan) {
        nearby=emptyMap()
        if(!local || saved || lan) return@LaunchedEffect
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
                if (invite != null) message = "该目标已有连接或待核对申请，未使用新二维码。更换前请先忘记本机连接。"
            } else if (invite != null) fill(invite)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unreadable = true
            message = "无法读取保存的连接，请忘记本机连接后重新配对。"
        } finally { busy = false }
        if (invite == null && saved && checkCode.isEmpty() && target != null) submit()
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
        AlertDialog(
            onDismissRequest = { switchInvite = null },
            title = { Text(if (invite.pin.isEmpty()) "切换至公网服务器？" else "切换至局域网中转？") },
            text = { Text(invite.origin + "\n切换会保留已有连接。核对并确认申请后才会提交配对码。") },
            confirmButton = { TextButton(onClick = { switchInvite = null; changeTarget(invite) }) { Text("切换并核对") } },
            dismissButton = { TextButton(onClick = { switchInvite = null }) { Text("取消") } }
        )
        return
    }
    if (lan) {
        Dialog(onDismissRequest = { lan = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize().safeDrawingPadding()) { NetworkPane(onBack = { lan = false }, scanned = scanned) }
        }
        return
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(when (target?.upload) { true -> "上传工程"; false -> "下载工程"; null -> "云同步" }, style = ConcatType.dialogTitle) },
        text = {
            Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                target?.let { Text(it.name, style = MaterialTheme.typography.titleMedium) }
                if(pending==null) Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(if(local) "局域网中转" else "公网服务器",modifier=Modifier.weight(1f))
                    TextButton(enabled=!busy,onClick={ changeTarget() }) { Text(if(local) "切换至公网" else "切换至局域网") }
                }
                if (pending != null) Text((if(local) "局域网中转 · " else "公网服务器 · ") + address)
                if (pending == null && !saved && !unreadable) {
                    if (pairing) Button(onClick = {
                        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("扫描 BK CUT 服务器或电脑配对码").setBeepEnabled(false).setOrientationLocked(false))
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("扫码配对") }
                    if(local) {
                        Text(if(nearby.isEmpty()) "等待同一 Wi-Fi 下的电脑，可直接扫码。" else "选择电脑自动填写地址")
                        nearby.values.distinct().forEach { host ->
                            TextButton(enabled=!busy,onClick={
                                address="https://$host"; fingerprint="";secret="";reset()
                            }) { Text(host) }
                        }
                    }
                    OutlinedTextField(address, { address = it; secret = ""; fingerprint=""; reset() }, enabled = !busy,
                        singleLine = true, label = { Text("HTTPS 服务地址") })
                    if(local) OutlinedTextField(fingerprint,{fingerprint=it.trim().uppercase()},enabled=!busy,
                        singleLine=true,label={Text("证书指纹 · 扫码或填前 12 位")})
                    OutlinedTextField(secret, { secret = it; reset() }, enabled = !busy,
                        singleLine = true, label = { Text(if (pairing) "一次性配对码" else "设备码") },
                        visualTransformation = PasswordVisualTransformation())
                    if (pairing) Text("有效期 5 分钟。批准后可读写此服务器全部个人工程，凭据将加密保存。")
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(rememberLogin, { rememberLogin = it }, enabled = !busy)
                        Text("验证后加密保存连接")
                    }
                    if(!local) TextButton(enabled = !busy, onClick = {
                        pairing = !pairing; secret = ""; rememberLogin = false; reset()
                    }) { Text(if (pairing) "使用原设备码" else "改用扫码或配对码") }
                }
                if ((saved || unreadable) && pending == null) {
                    Text(address)
                    if (checkCode.isNotEmpty()) {
                        Text("核对码  " + checkCode, style = MaterialTheme.typography.titleMedium)
                        Text("在服务器上输入核对码批准，或用已有所有者设备刷新云同步并核对批准。批准后点下方检查连接。")
                    }
                    TextButton(enabled = !busy, onClick = {
                        CloudLogin.forget(app)
                        address = ""; secret = ""; checkCode = ""; saved = false; unreadable=false; certificate=""; fingerprint=""
                        rememberLogin = false; pairing = true; reset()
                        message = "本机已忘记连接。如需撤权请在服务器操作。"
                    }) { Text("忘记本机连接") }
                }
                if (pending == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(metered, { metered = it }, enabled = !busy)
                        Text("本次允许使用计费网络")
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message)
                if (pending == null && !busy) {
                    applicant?.let { a ->
                        Text("新设备 " + a.optString("label") + " · 核对码 " + a.optString("check"))
                        Text("批准后可读写全部个人工程。请在手机上核对相同代码。")
                        Row {
                            TextButton(onClick = { submit("deny:" + a.getString("request")) }) { Text("拒绝") }
                            TextButton(onClick = { submit("approve:" + a.getString("request")) }) { Text("一致，批准") }
                        }
                    }
                    if (batch) {
                        Text("全量同步 · 先预览", style = MaterialTheme.typography.titleMedium)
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
                    rows.forEach { row ->
                        Text(row.getString("label"))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (target?.upload != false && row.optBoolean("canUpload"))
                                OutlinedButton(onClick = { submit(cloudKey(row, true)) }) { Text("上传") }
                            if (target?.upload != true && row.optBoolean("canDownload"))
                                OutlinedButton(onClick = { submit(cloudKey(row, false)) }) { Text("下载") }
                        }
                    }
                    if (target == null) {
                        if (saved || !pairing) TextButton(onClick = {
                            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("扫描 BK CUT 配对码").setBeepEnabled(false).setOrientationLocked(false))
                        }) { Text("扫码配对其他目标") }
                        TextButton(onClick = { legacyWarning = !legacyWarning }) { Text("旧手机协同 · 发送工程副本") }
                        if (legacyWarning) {
                            Text("原「手机协同」会提供生成任务。勾选素材同步还会启用整库同步、远程下载和工程交接。交接只另存副本。")
                            OutlinedButton(onClick = { scanned = null; lan = true }) { Text("进入手机协同") }
                        }
                    }
                }
                Text("请先保存并关闭工程，传输期间保持应用在前台。", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(enabled = !busy && address.isNotBlank() && secret.isNotBlank(),
                onClick = { if (pending == null) submit() else submit(selected, pending) }) {
                Text(when {
                    pending != null -> when {
                        selected.startsWith("batch:") || selected.startsWith("full:") -> "确认执行"
                        selected.startsWith("upload:") -> "确认上传"
                        else -> "确认下载"
                    }
                    pairing -> "确认申请"
                    checkCode.isNotEmpty() -> "检查连接"
                    else -> "连接并刷新"
                })
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = {
                if (pending == null) dismiss() else { pending = null; message = "" }
            }) { Text(if (pending == null) "关闭" else "取消") }
        }
    )
}
