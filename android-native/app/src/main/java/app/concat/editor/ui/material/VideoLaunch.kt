// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.widget.Toast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import app.concat.editor.concat
import app.concat.editor.material.MaterialDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import java.util.UUID

class FeedResume(var key: String? = null, var position: Int = 0)

@Composable
internal fun VideoLaunch(input: VideoRequest, dismiss: () -> Unit, retry: (VideoRequest) -> Unit,
                         open: (String) -> Unit) {
    val app = LocalContext.current.concat
    var attempt by remember(input) { mutableIntStateOf(0) }
    val task = remember(input, attempt) { UUID.randomUUID().toString() }
    var committing by remember(task) { mutableStateOf(false) }
    var error by remember(task) { mutableStateOf<String?>(null) }
    LaunchedEffect(task) {
        try {
            val result = app.buildVideoProject(input, task, onCommit = { committing = true })
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val note = result.warning ?: if (result.noCuts) "未检测到切换，已保留完整视频" else null
            if (note != null) Toast.makeText(app, note, Toast.LENGTH_LONG).show()
            open(result.path)
        } catch (e: CancellationException) {
            app.scope.launch { app.api.cancelStudy(task) }
            throw e
        } catch (e: Exception) {
            android.util.Log.e("VideoLaunch", "Video import failed", e)
            MaterialDiagnostics.failure("video.import", e)
            error = e.message ?: "无法创建工程"
        }
    }
    fun cancel() {
        if (committing && error == null) return
        if (error == null) app.scope.launch { app.api.cancelStudy(task) }
        dismiss()
    }
    AlertDialog(onDismissRequest = ::cancel,
        title = { Text(input.action.title) },
        text = {
            if (error != null) Text(error.orEmpty())
            else androidx.compose.foundation.layout.Column {
                Text(if (committing) "正在保存工程…" else if (input.action == VideoAction.SPLIT_ADVANCED)
                    "正在使用 TransNetV2 识别镜头，首次使用需下载约 31 MB 模型…"
                else if (input.action == VideoAction.SPLIT_QUICK)
                    "正在识别镜头…" else "正在准备原片…")
                LinearProgressIndicator()
            }
        },
        confirmButton = {
            if (error != null) {
                if (input.action.splitQuick) TextButton(onClick = { retry(input.copy(action = VideoAction.EDIT)) }) {
                    Text("直接剪辑原片")
                }
                TextButton(onClick = { attempt++ }) { Text("重试") }
            }
        },
        dismissButton = { if (!committing || error != null) TextButton(onClick = ::cancel) { Text("取消") } })
}
