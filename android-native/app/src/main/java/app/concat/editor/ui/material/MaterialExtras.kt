// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.material.MaterialItem
import kotlinx.coroutines.*
import java.io.File

@Composable
internal fun AlbumPages(item: MaterialItem, close: () -> Unit, edit: (List<String>) -> Unit, quick: (List<String>) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var picks by remember(item.key) { mutableStateOf(emptyList<Int>()) }
    val pages = item.albumFiles
    val selected = picks.ifEmpty { pages.indices.toList() }.map { pages[it] }
    val paths = selected.map { it.absolutePath }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            var done = 0
            try {
                withContext(Dispatchers.IO) {
                    val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    val resolver = ctx.contentResolver
                    val prefix = "BK-CUT-" + System.currentTimeMillis()
                    selected.forEachIndexed { index, file ->
                        ensureActive()
                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
                        val target = DocumentsContract.createDocument(resolver, parent, mime,
                            "$prefix-" + (index + 1).toString().padStart(4, '0') + "-" + file.name)
                            ?: error("无法新建文件")
                        try {
                            val copied = resolver.openOutputStream(target)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                            check(copied != null && copied > 0 && copied == file.length()) { "原件不完整" }
                            done++
                        } catch (e: Exception) {
                            runCatching { DocumentsContract.deleteDocument(resolver, target) }
                            throw e
                        }
                    }
                }
                message = "已导出 $done 个原件"
            } catch (e: Exception) {
                message = "已保存 $done 个 · " + (e.message ?: "导出中断")
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("图集选页") },
        text = {
            Column {
                Text(if (picks.isEmpty()) "默认全部 · 点击按顺序选择" else "已选 " + picks.joinToString("、") { (it + 1).toString() })
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    itemsIndexed(pages) { i, file ->
                        val thumb by produceState<android.graphics.Bitmap?>(null, file) {
                            value = withContext(Dispatchers.IO) {
                                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeFile(file.path, opts)
                                opts.inJustDecodeBounds = false
                                opts.inSampleSize = (maxOf(opts.outWidth, opts.outHeight) / 240).coerceAtLeast(1)
                                BitmapFactory.decodeFile(file.path, opts)
                            }
                        }
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            picks = if (i in picks) picks - i else picks + i
                        }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(i in picks, onCheckedChange = null)
                            Box(Modifier.padding(horizontal = 8.dp).size(64.dp)) {
                                thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
                            }
                            Text("第 " + (i + 1) + " 页 · " + file.extension.uppercase())
                        }
                    }
                }
                TextButton(enabled = !busy, onClick = { folder.launch(null) }) {
                    Text(if (busy) "正在导出…" else "导出原件")
                }
                if (message.isNotBlank()) Text(message)
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { close(); edit(paths) }) { Text("创建剪辑") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { close(); quick(paths) }) { Text("送快剪") } },
    )
}

@Composable
internal fun ExtractedAudio(item: MaterialItem, close: () -> Unit, quick: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = File(item.audioLocalPath)
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    fun stop() { player?.release(); player = null }
    DisposableEffect(item.key) { onDispose { stop() } }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/mp4")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            message = runCatching {
                withContext(Dispatchers.IO) {
                    val n = ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    check(n != null && n > 0 && n == file.length()) { "音频保存失败" }
                }
                "已保存 M4A"
            }.getOrElse { it.message ?: "保存失败" }
            busy = false
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() }, title = { Text("已分离音频") },
        text = {
            Column {
                Text(item.title, maxLines = 2)
                TextButton(onClick = {
                    if (player != null) stop() else runCatching {
                        val p = MediaPlayer()
                        player = p
                        p.setDataSource(file.absolutePath)
                        p.setOnPreparedListener { if (player === it) it.start() }
                        p.setOnCompletionListener { if (player === it) stop() }
                        p.setOnErrorListener { _, _, _ -> stop(); message = "音频无法播放"; true }
                        p.prepareAsync()
                    }.onFailure { stop(); message = "音频无法播放" }
                }) { Text(if (player == null) "试听" else "停止") }
                TextButton(enabled = !busy, onClick = { save.launch(file.name) }) { Text("另存 M4A") }
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        message = runCatching {
                            withContext(Dispatchers.IO) {
                                val lib = ctx.concat.bgmLibrary
                                val dest = File.createTempFile("sound-", ".m4a", lib.bgmDir)
                                try {
                                    file.copyTo(dest, overwrite = true)
                                    checkNotNull(lib.importFile(dest, item.title + ".m4a", "素材库音频"))
                                } catch (e: Exception) {
                                    dest.delete()
                                    throw e
                                }
                            }
                            "已存入常用 BGM"
                        }.getOrElse { it.message ?: "保存失败" }
                        busy = false
                    }
                }) { Text("存入常用 BGM") }
                if (message.isNotEmpty()) Text(message)
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { close(); quick(file.absolutePath) }) { Text("送快剪") } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("返回") } },
    )
}
