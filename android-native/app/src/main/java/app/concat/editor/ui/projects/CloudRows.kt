// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.rememberBoundedImageBitmap
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import org.json.JSONObject
import java.io.File

@Composable
internal fun CloudDevice(local: Boolean, connected: Boolean, manage: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(ConcatColors.launchRaised)
        .clickable(onClick = manage).padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(if (connected) ConcatColors.green else ConcatColors.fgDim, CircleShape))
        Spacer(Modifier.width(10.dp))
        val device = if (local) "局域网电脑" else "服务器"
        Text(if (connected) "已连接$device" else device, Modifier.weight(1f), style = ConcatType.body, color = ConcatColors.fg)
        Text("管理", style = ConcatType.label, color = ConcatColors.fgMuted)
        Spacer(Modifier.width(4.dp))
        Icon(ConcatIcons.ChevronRight, null, Modifier.size(16.dp), tint = ConcatColors.fgMuted)
    }
}

@Composable
internal fun CloudRows(rows: List<JSONObject>, target: CloudTarget?, batch: Boolean, privateLibrary: Boolean = false,
                      openBatch: () -> Unit, submit: (String) -> Unit) {
    if (!privateLibrary && target == null && (rows.isNotEmpty() || batch)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("我的工程", Modifier.weight(1f), style = ConcatType.dialogTitle, color = ConcatColors.fg)
            if (batch) TextButton(onClick = openBatch, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Text("批量同步", style = ConcatType.body)
                Icon(ConcatIcons.ChevronRight, null, Modifier.size(16.dp))
            }
        }
    }
    rows.forEachIndexed { index, row ->
        key(row.getString("key")) {
            val upload = target?.upload != false && row.optBoolean("canUpload")
            val download = target?.upload != true && row.optBoolean("canDownload")
            val label = row.getString("label")
            val version = row.optInt("revision", 0)
            val detail = label.substringAfter(" · ")
            val name = if (version > 0) detail.substringBeforeLast(" · v$version · ") else detail
            val state = when (val status = label.substringBefore(" · ")) {
                "下载" -> "仅云端"
                "检查同步" -> "已关联"
                else -> status
            }
            val info = if (privateLibrary) (if (upload) "仅本机" else "仅远端") else if (version > 0) "$state · v$version" else state
            val path = row.optString("path").takeIf { it.isNotBlank() && it != "null" }
            val cover = rememberBoundedImageBitmap(path?.let { File(it, THUMBNAIL).path }, 144)
            if (index > 0) HorizontalDivider(Modifier.padding(start = 60.dp), color = ConcatColors.line)
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)).background(ConcatColors.launchField),
                    contentAlignment = Alignment.Center) {
                    if (cover != null) Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Icon(ConcatIcons.Film, null, Modifier.size(22.dp), tint = ConcatColors.fgMuted)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).padding(end = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, color = ConcatColors.fg,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(info, style = ConcatType.label, color = ConcatColors.fgMuted)
                }
                if (upload) CloudAction(true) { submit(cloudKey(row, true)) }
                if (upload && download) Spacer(Modifier.width(6.dp))
                if (download) CloudAction(false) { submit(cloudKey(row, false)) }
            }
        }
    }
}

@Composable
private fun CloudAction(upload: Boolean, action: () -> Unit) {
    TextButton(onClick = action, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = ConcatColors.accentSoft, contentColor = ConcatColors.accent)) {
        Icon(if (upload) ConcatIcons.Export else ConcatIcons.Import, null, Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text(if (upload) "上传" else "下载", style = ConcatType.label)
    }
}

@Composable
internal fun CloudSetting(icon: ImageVector, label: String, danger: Boolean = false, onClick: () -> Unit) {
    val tint = if (danger) ConcatColors.danger else ConcatColors.fg
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(19.dp), tint = tint)
        Spacer(Modifier.width(12.dp))
        Text(label, Modifier.weight(1f), style = ConcatType.body, color = tint)
        if (!danger) Icon(ConcatIcons.ChevronRight, null, Modifier.size(16.dp), tint = ConcatColors.fgMuted)
    }
}
