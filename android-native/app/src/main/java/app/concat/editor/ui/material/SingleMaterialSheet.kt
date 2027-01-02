// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.net.ConnectivityManager
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.material.*
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.projects.rememberDataPrompt
import app.concat.editor.ui.projects.CloudLogin
import app.concat.editor.ui.projects.CloudProjects
import app.concat.editor.ui.projects.hasOriginalOnDisk
import kotlinx.coroutines.*

@Composable
internal fun SingleMaterialSheet(item: MaterialItem, dismiss: () -> Unit) {
    val context = LocalContext.current
    val store = context.concat.materials
    val scope = rememberCoroutineScope()
    var pairing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var head by remember { mutableStateOf<CloudHead?>(null) }
    var owner by remember { mutableStateOf<CloudLogin?>(null) }
    var upload by remember { mutableStateOf<Boolean?>(null) }
    var original by remember { mutableStateOf(false) }
    var partial by remember(item) { mutableStateOf(false) }
    var privateText by remember { mutableStateOf(false) }
    val dataPrompt = rememberDataPrompt()
    fun run(direction: Boolean? = null, allowMetered: Boolean = false) {
        if (busy) return
        busy = true
        message = if (direction == null) "正在核对云端版本…" else "正在传输，请保持应用在前台…"
        scope.launch {
            try {
                val login = withContext(Dispatchers.IO) { CloudLogin.load(context) }
                if (login == null) {
                    message = "请先连接电脑或服务器。"
                    return@launch
                }
                check(login.check.isEmpty()) { "请先在云同步完成设备授权" }
                val network = context.getSystemService(ConnectivityManager::class.java)
                if (network?.activeNetwork == null) {
                    message = "未连接网络，请检查网络后重试。"
                    return@launch
                }
                if (direction != null && !allowMetered && network.isActiveNetworkMetered) {
                    message = "可连接 Wi-Fi 后重试。"
                    dataPrompt { run(direction, allowMetered = true) }
                    return@launch
                }
                val client = SingleMaterialCloud(store, login.origin, login.token, item, direction == null || allowMetered, login)
                if (direction == null) {
                    owner = login
                    val remote = withContext(Dispatchers.IO) { client.head() }
                    partial = remote.media && !item.downloaded && withContext(Dispatchers.IO) {
                        item.row.hasOriginalOnDisk(store.mediaRoot)
                    }
                    head = remote
                    original = false
                    privateText = false
                    upload = if (remote.revision == 0) true else null
                    message = if (remote.revision == 0) "云端尚无此条素材" else
                        "云端 v${remote.revision} · " + if (remote.media) "含原片" else "未传原片"
                } else {
                    val version = checkNotNull(head)
                    check(owner?.origin == login.origin && owner?.token == login.token) { "连接已变化，请重新核对" }
                    val result = withContext(Dispatchers.IO) {
                        if (direction) {
                            if (client.upload(version, original, privateText)) "已上传所选内容"
                            else if (version.media) "所选内容已同步" else "资料已同步 · 未传原片"
                        } else {
                            client.download(version, original, privateText)
                            "已补齐本机缺失内容"
                        }
                    }
                    Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
                    dismiss()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message = if (e is IllegalStateException) e.message ?: "请重新核对" else "同步失败，请检查网络、权限及可用空间"
                head = null
                upload = null
            } finally { busy = false }
        }
    }
    if (pairing) {
        CloudProjects(null, onChanged = {}, dismiss = { pairing = false; run() })
        return
    }
    LaunchedEffect(Unit) { run() }
    MaterialActionSheet(title = "云同步", subtitle = item.title, onDismiss = { if (!busy) dismiss() }) {
        SheetNote(message)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else {
            val version = head
            val up = upload
            if (version == null) {
                SheetOptionRow("连接与配对", ConcatIcons.Link) { pairing = true }
                SheetOptionRow("重新核对", ConcatIcons.Reset) { run() }
            } else {
                SheetNote(owner?.origin.orEmpty())
                if (up == null) {
                    SheetOptionRow("上传到云端", ConcatIcons.Export) { upload = true }
                    SheetOptionRow("从云端下载", ConcatIcons.Import) { upload = false }
                } else {
                    SheetNote(if (up) "本机 → 云端 · 此条资料、标签和封面，保留历史版本"
                        else "云端 → 本机 · 补齐缺失资料与封面，保留已有内容")
                    if (!up && partial) SheetNote("本机仍有部分原片，请先核对。此次仅补齐资料和封面。")
                    if (if (up) item.downloaded else version.media && !item.downloaded && !partial)
                        SheetOptionRow("包含原片", if (original) ConcatIcons.Check else ConcatIcons.Film, accent = original) {
                            original = !original
                        }
                    if (if (up) item.studyDraft.isNotBlank() || item.personal.optString("note").isNotBlank() else version.privateText)
                        SheetOptionRow("包含私人学习稿和备注", if (privateText) ConcatIcons.Check else ConcatIcons.Book,
                            accent = privateText) { privateText = !privateText }
                    val estimated = remember(item, version, original, up) {
                        if (up) item.assets().filter { (role, _) ->
                            role == "thumb" || role == "cover" || (original && role == "media")
                        }.sumOf { it.second.length() }
                        else version.imageBytes + (if (original) version.mediaBytes else 0L)
                    }
                    SheetNote("所选附件约 ${sizeText(estimated)}，已有文件会跳过")
                    Spacer(Modifier.height(8.dp))
                    AccentButton(if (up) "确认上传" else "确认下载", { run(up) }, Modifier.fillMaxWidth())
                    if (version.revision > 0) TextButton(onClick = { upload = null; original = false; privateText = false }) {
                        Text("返回选择方向")
                    }
                }
            }
        }
    }
}

@Composable
internal fun RepairShareSheet(item: MaterialItem, dismiss: () -> Unit) {
    val context = LocalContext.current
    var text by remember(item.key) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var checking by remember(item.key) { mutableStateOf(false) }
    var problem by remember(item.key) { mutableStateOf("") }
    val prompt = rememberDownloadPrompt()
    MaterialActionSheet(title = "补充分享链接", subtitle = item.title, onDismiss = dismiss) {
        SheetNote("请粘贴同一条快手作品的分享链接。核对作品编号后才会合并。")
        OutlinedTextField(text, { text = it.take(8192); problem = "" }, Modifier.fillMaxWidth(), enabled = !checking, maxLines = 4,
            placeholder = { Text("快手分享链接") })
        Spacer(Modifier.height(12.dp))
        if (problem.isNotEmpty()) SheetNote(problem)
        AccentButton(if (checking) "正在核对作品…" else "核对并下载", {
            val link = text
            prompt.request { options ->
                checking = true
                problem = ""
                scope.launch {
                    try {
                        val failure = MaterialTransferService.repair(context, item.key, link, options)
                        if (failure == null) dismiss() else problem = failure
                    } finally { checking = false }
                }
            }
        }, Modifier.fillMaxWidth(), enabled = !checking && text.isNotBlank())
    }
}
