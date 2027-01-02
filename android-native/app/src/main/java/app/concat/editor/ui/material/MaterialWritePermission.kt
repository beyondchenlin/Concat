// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.concat.editor.settings.LocalMobileLocale

/** Keep the selected rows or work key while Android 8/9 asks about writing to public storage. */
@Composable
internal fun rememberMaterialWritePermission(): (() -> Unit) -> Unit {
    val context = LocalContext.current
    val zh = LocalMobileLocale.current.code.startsWith("zh")
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pending
        pending = null
        if (granted && action != null) action()
        else Toast.makeText(context, when {
            granted -> if (zh) "权限已授予，请重新选择并保存" else "Permission granted. Select the files again to save."
            zh -> "未保存文件，请在系统设置中允许存储权限后重试"
            else -> "File not saved. Allow storage access in Settings and try again."
        }, Toast.LENGTH_LONG).show()
    }
    return { action ->
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT >= 29 || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else if (pending == null) {
            pending = action
            launcher.launch(permission)
        }
    }
}
