// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.quickcut.CopyFileParser
import app.concat.editor.quickcut.CopyImportResult
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CopyAction(label: String, modifier: Modifier = Modifier, accent: Boolean = false,
                        enabled: Boolean = true, click: () -> Unit) {
    Box(modifier.height(38.dp).clip(RoundedCornerShape(10.dp))
        .background(if (accent) ConcatColors.accentSoft else ConcatColors.launchField)
        .clickable(enabled = enabled, onClick = click).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
        Text(label, color = when { !enabled -> ConcatColors.fgDim; accent -> ConcatColors.accent; else -> ConcatColors.fg },
            fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun rememberTxtImport(onReading: (Boolean) -> Unit, onRead: (CopyEntry) -> Unit): () -> Unit {
    val context = LocalContext.current
    val callback by rememberUpdatedState(onRead)
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !reading) scope.launch {
            reading = true
            onReading(true)
            try {
                val parsed = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { CopyFileParser.read("文案.txt", it, single = true) }
                }
                when (parsed) {
                    is CopyImportResult.TextPack -> {
                        val text = parsed.lines.single()
                        if (text.length <= COPY_LIMIT) callback(CopyEntry("导入", text))
                        else Toast.makeText(context, "文案过长，请选择较短的 TXT 文件", Toast.LENGTH_LONG).show()
                    }
                    is CopyImportResult.BinaryRejected -> Toast.makeText(context, parsed.reason, Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(context, "请选择 TXT 纯文本文件", Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(context, "读取失败，请重新选择 TXT 文件", Toast.LENGTH_SHORT).show() }
            finally { reading = false; onReading(false) }
        }
    }
    return { if (!reading) picker.launch(arrayOf("text/plain")) }
}

@Composable
internal fun PasteAction(modifier: Modifier, select: (CopyEntry) -> Unit) {
    val context = LocalContext.current
    CopyAction("粘贴", modifier) {
        val value = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
        if (value.isNullOrBlank()) Toast.makeText(context, "剪贴板里没有文字", Toast.LENGTH_SHORT).show()
        else if (value.length > COPY_LIMIT) Toast.makeText(context, "内容过长，请分段粘贴", Toast.LENGTH_LONG).show()
        else select(CopyEntry("粘贴", value))
    }
}
