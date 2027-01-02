// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ui.theme.ConcatType
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.ui.editor.CopyBook
import app.concat.editor.ui.editor.CopyEntry
import app.concat.editor.ui.editor.ProjectCopies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal fun CopyBook.importCloudCopy(item: JSONObject): CopyBook {
    val text = item.getString("text")
    val group = item.getString("group")
    val episode = item.getInt("episode")
    rows.firstOrNull { it.text == text }?.let {
        require(it.group == group && it.episode == episode) { "同文已存在于其他分组或集数，请先核对" }
        return this
    }
    if (group.isEmpty()) return put(CopyEntry("导入", text))
    require(episode in 1 until Int.MAX_VALUE && rows.none { it.group == group && it.episode == episode }) {
        "分组集数有冲突，请先核对本机稿"
    }
    val current = if (group in groups) this else create(group)
    val added = current.put(CopyEntry("导入", text, group = group))
    return added.copy(rows = listOf(added.rows.first().copy(episode = episode)) + added.rows.drop(1),
        groups = added.groups + (group to maxOf(current.groups.getValue(group), episode)))
}

@Composable
internal fun LibraryTransfers(copies: ProjectCopies?, dismiss: () -> Unit) {
    val app = LocalContext.current.concat
    val scope = rememberCoroutineScope()
    var login by remember { mutableStateOf<CloudLogin?>(null) }
    var message by remember { mutableStateOf("正在读取已保存的连接…") }
    var metered by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var upload by remember { mutableStateOf(true) }
    var remote by remember { mutableStateOf(emptyList<JSONObject>()) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var review by remember { mutableStateOf(false) }
    // Freeze the list shown at entry. Never use row indices against a changing live list.
    val drafts = remember { copies?.book?.value?.privateDrafts().orEmpty() }
    var inbox by remember { mutableStateOf<List<JSONObject>?>(null) }
    val tracks = remember { if (copies == null) app.bgmLibrary.tracks.value else emptyList() }
    val localLabels = remember {
        if (copies != null) drafts.map { it.group + " " + it.text.take(64) }
        else tracks.map { it.name + " · " + File(it.path).length() / 1024 + " kB" }
    }
    val labels = if (upload) localLabels else remote.map {
        it.optString("group") + " " + it.optString("name") + " · " + it.optLong("size") + " B"
    }
    LaunchedEffect(Unit) {
        login = withContext(Dispatchers.IO) { runCatching { CloudLogin.load(app) }.getOrNull() }
            ?.takeIf { it.check.isEmpty() }
        message = if (login == null) "请先在首页「云同步」完成配对或验证并保存连接。" else ""
    }
    fun runTransfer(listOnly: Boolean) {
        val identity = login ?: return
        if (busy) return
        val cloud = LibraryCloud(app, identity, copies == null, metered)
        val chosen = selected.sorted()
        busy = true
        message = "正在连接…"
        scope.launch {
            try {
                if (listOnly) {
                    remote = withContext(Dispatchers.IO) { cloud.list() }
                    upload = false
                    selected = emptySet()
                    message = if (remote.isEmpty()) "远端暂无条目" else ""
                    return@launch
                }
                val failed = mutableSetOf<Int>()
                var existing = 0
                var reason = ""
                for ((position, i) in chosen.withIndex()) {
                    message = "处理中 " + (position + 1) + " / " + chosen.size
                    try {
                        val repeated = withContext(Dispatchers.IO) {
                            val current = CloudLogin.load(app)
                            check(current?.origin == identity.origin && current.token == identity.token) {
                                "连接已更换，请重新核对"
                            }
                            if (upload && copies != null) {
                                val draft = drafts[i]
                                check(draft in copies.book.value.rows) { "文案已变化，请重新选择" }
                                cloud.saveCopy(JSONObject().put("text", draft.text)
                                    .put("group", draft.group).put("episode", draft.episode))
                            } else if (upload) {
                                check(tracks[i] in app.bgmLibrary.tracks.value) { "音频已变化，请重新选择" }
                                cloud.upload(tracks[i])
                            } else {
                                val id = remote[i].getString("id")
                                val item = cloud.read(id)
                                if (copies != null) {
                                    var same = false
                                    check(copies.change { old ->
                                        old.importCloudCopy(item).also { same = it == old }
                                    }) { copies.problem.value }
                                    same
                                } else {
                                    val currentTracks = app.bgmLibrary.tracks.value
                                    val local = currentTracks.firstOrNull { it.id == "cloud-$id" }
                                    if (local?.matchesCloudAudio(item) == true ||
                                        currentTracks.any { it.sameCloudTrack(item) }) true else {
                                        val file = cloud.audioFile(item)
                                        try { !app.bgmLibrary.restoreCloudTrack(id, file, item, local) }
                                        finally { file.delete() }
                                    }
                                }
                            }
                        }
                        if (repeated) existing++
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        failed.add(i)
                        reason = if (e is IllegalStateException || e is IllegalArgumentException)
                            e.message.orEmpty().take(90) else "请核对网络、素材和本机存储"
                    }
                }
                selected = failed
                review = false
                message = "新增 " + (chosen.size - failed.size - existing) + " · 已有 " + existing +
                    " · 失败 " + failed.size + if (failed.isEmpty()) "" else "（仅保留失败项）\n$reason"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message = if (e is IllegalStateException) e.message.orEmpty() else "获取目录失败，请检查网络和权限"
            } finally { busy = false }
        }
    }
    if(inbox != null && copies != null) {
        AlertDialog(onDismissRequest={ if(!busy) inbox=null },title={ Text("待导入 · 当前工程", style = ConcatType.dialogTitle) },
            text={
                Column {
                    Text(message)
                    LazyColumn(Modifier.heightIn(max=320.dp)) {
                        itemsIndexed(inbox.orEmpty()) { _, item ->
                            TextButton(enabled=!busy,onClick={
                                busy=true
                                scope.launch {
                                    try {
                                        val ok=copies.change { it.importCloudCopy(item) }
                                        if(ok) {
                                            app.finishInbox(item.getString("id"))
                                            inbox=inbox.orEmpty()-item
                                        }
                                        message=if(ok) "已导入，字幕未变动" else copies.problem.value
                                    } finally { busy=false }
                                }
                            }) { Text("导入 · "+item.optString("group")+" "+item.optString("name")) }
                        }
                    }
                }
            },confirmButton={ TextButton(enabled=!busy,onClick={inbox=null;message=""}) { Text("返回") } })
        return
    }
    AlertDialog(onDismissRequest = { if (!busy) dismiss() },
        title = { Text(if (copies == null) "常用 BGM · 云同步" else "工程文案 · 云同步", style = ConcatType.dialogTitle) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        login?.let { Text(it.origin) }
                        if(copies!=null && !review) TextButton(enabled=!busy,onClick={
                            busy=true
                            scope.launch {
                                try {
                                    inbox=withContext(Dispatchers.IO) { app.inboxRows() }
                                    message=if(inbox.isNullOrEmpty()) "暂无待导入文案" else "点选一条导入当前工程。冲突会保留在这里。"
                                } catch(_:Exception){ message="无法读取本机待导入文案" }
                                finally { busy=false }
                            }
                        }) { Text("待导入") }
                        if (!review && login != null) {
                            Row {
                                TextButton(onClick = { upload = true; selected = emptySet(); message = "" }, enabled = !busy) { Text("本机上传") }
                                TextButton(onClick = { runTransfer(true) }, enabled = !busy) { Text("浏览远端") }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(metered, { metered = it }, enabled = !busy)
                                Text("本次允许计费网络")
                            }
                        }
                        if (message.isNotEmpty()) Text(message)
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (login != null) {
                            Text((if (upload) "本机 → 服务器" else "服务器 → 本机") + " · 新增副本，不覆盖旧稿")
                            if (copies != null) Text("仅正文、分组和集数。下载到当前工程，不更改字幕。",style = MaterialTheme.typography.bodySmall)
                            if (!review && labels.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                                selected = if (selected.size == labels.size) emptySet() else labels.indices.toSet()
                            }) { Text(if (selected.size == labels.size) "取消全选" else "全选当前列表") }
                        }
                    }
                }
                if (login != null) {
                    itemsIndexed(labels) { i, label ->
                        if (!review || i in selected) Row(
                            Modifier.fillMaxWidth().toggleable(i in selected,enabled = !review && !busy) {
                                selected = if (it) selected + i else selected - i
                            }.padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(i in selected, null)
                            Text(label, Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (login != null) Button(enabled = !busy && selected.isNotEmpty(), onClick = {
                if (review) runTransfer(false) else { message = ""; review = true }
            }) { Text((if (!review) "核对" else if (upload) "确认上传" else "确认下载") + " · " + selected.size) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { if (review) review = false else dismiss() }) {
            Text(if (review) "返回" else "关闭")
        } })
}
