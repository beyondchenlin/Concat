// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory

/** Keep the activity orientation and show only the QR preview inside the pairing dialog. */
@Composable
internal fun PairingCamera(onRead: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val read by rememberUpdatedState(onRead)
    var allowed by remember {
        mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var problem by remember { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        if (!it) problem = "相机权限未开启。可以手动输入配对码，或在系统设置中允许使用相机。"
    }
    LaunchedEffect(Unit) { if (!allowed) permission.launch(Manifest.permission.CAMERA) }
    if (problem.isNotEmpty()) {
        Text(problem)
        return
    }
    if (!allowed) {
        Text("请允许使用相机，以扫描配对二维码。")
        return
    }
    val camera = remember(context) {
        BarcodeView(context).apply {
            isUseTextureView = true
            marginFraction = 0.03
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            addStateListener(object : CameraPreview.StateListener {
                override fun cameraError(error: Exception) { problem = "相机无法打开，请关闭占用相机的应用或手动输入配对码。" }
                override fun previewSized() {}
                override fun previewStarted() {}
                override fun previewStopped() {}
                override fun cameraClosed() {}
            })
        }
    }
    val shape = RoundedCornerShape(16.dp)
    AndroidView(factory = { camera }, modifier = Modifier.fillMaxWidth().aspectRatio(1f)
        .clip(shape).border(2.dp, MaterialTheme.colorScheme.primary, shape))
    DisposableEffect(owner, camera) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    camera.decodeSingle { result -> read(result.text) }
                    camera.resume()
                }
                Lifecycle.Event.ON_PAUSE -> camera.pause()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            camera.stopDecoding()
            camera.pause()
        }
    }
}
