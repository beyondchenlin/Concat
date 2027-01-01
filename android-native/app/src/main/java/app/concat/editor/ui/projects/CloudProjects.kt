// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.net.ConnectivityManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.concat.editor.ConcatNative
import app.concat.editor.concat
import app.concat.editor.quickcut.TextFace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private data class CloudChoice(val key: String, val label: String)

@Composable
internal fun CloudProjects(onChanged: () -> Unit, dismiss: () -> Unit) {
    val app = LocalContext.current.concat
    val scope = rememberCoroutineScope()
    // Never put a device credential in saved UI state, preferences or engine logs.
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var metered by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf(emptyList<CloudChoice>()) }
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<JSONObject?>(null) }
    var selected by remember { mutableStateOf("") }

    fun reset() {
        choices = emptyList()
        message = ""
        pending = null
        selected = ""
    }

    fun submit(key: String, confirmation: JSONObject? = null) {
        if (busy) return
        val network = app.getSystemService(ConnectivityManager::class.java)
        val unmeteredOnly = if (metered) null else network
        if (!metered && (network == null || network.isActiveNetworkMetered)) {
            message = "当前网络按流量计费，请连接 Wi-Fi 或允许本次使用流量。"
            return
        }
        selected = key
        busy = true
        message = "正在核对工程和素材…"
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val faces = JSONObject()
                    TextFace.entries.filter { it.file.isNotEmpty() }.forEach {
                        faces.put(it.family, it.file.substringAfterLast('/'))
                    }
                    val fonts = confirmation?.optJSONArray("fonts") ?: JSONArray()
                    for (i in 0 until fonts.length()) {
                        checkNotNull(app.quickProjects.fontCommand(fonts.getString(i))) { "该工程使用了不支持的字体" }
                    }
                    fun call(target: String, proof: String): JSONObject {
                        val request = JSONObject().put("url", address.trim()).put("token", token.trim())
                            .put("key", target).put("confirm", proof).put("faces", faces)
                        return JSONObject(ConcatNative.cloudSyncChecked(request.toString(), unmeteredOnly))
                    }
                    val response = call(key, confirmation?.optString("confirm").orEmpty())
                    if (key.isNotBlank() && !response.has("error") && !response.has("confirm")) {
                        response.put("done", true)
                        response.put("rows", call("", "").optJSONArray("rows") ?: JSONArray())
                    }
                    response
                }
                pending = result.takeIf { it.has("confirm") }
                result.optJSONArray("rows")?.let { rows ->
                    choices = List(rows.length()) { index ->
                        val row = rows.getJSONObject(index)
                        CloudChoice(row.getString("key"), row.getString("label"))
                    }
                }
                message = when {
                    result.has("error") -> result.getString("error")
                    result.has("message") -> result.getString("message")
                    choices.isEmpty() -> "暂无可同步工程，请先保存工程。"
                    else -> "选择一个工程，核对后再传输。"
                }
                if (result.optBoolean("done")) onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (_: UnsatisfiedLinkError) {
                message = "当前原生引擎未包含云同步，请使用配套版本。"
            } catch (_: Exception) {
                message = "同步未完成，请检查网络、素材和本机存储。"
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("云端工程 · 试用") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("先保存并关闭工程。设备码仅在本次窗口使用。同步期间请保持应用在前台。")
                OutlinedTextField(address, { address = it; reset() }, enabled = !busy,
                    singleLine = true, label = { Text("HTTPS 服务地址") })
                OutlinedTextField(token, { token = it; reset() }, enabled = !busy,
                    singleLine = true, label = { Text("设备码") }, visualTransformation = PasswordVisualTransformation())
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(metered, { metered = it }, enabled = !busy)
                    Text("本次允许使用计费网络")
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message)
                if (pending == null && !busy) {
                    choices.forEach { item ->
                        OutlinedButton(onClick = { submit(item.key) }, modifier = Modifier.fillMaxWidth()) {
                            Text(item.label)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = !busy && address.isNotBlank() && token.isNotBlank(),
                onClick = { if (pending == null) submit("") else submit(selected, pending) }) {
                Text(if (pending == null) "连接并刷新" else "确认同步")
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = {
                if (pending == null) dismiss() else { pending = null; message = "" }
            }) { Text(if (pending == null) "关闭" else "取消") }
        }
    )
}
