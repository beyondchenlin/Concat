// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.concat.editor.concat
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Spacing
import org.json.JSONObject

// A user gesture inspects one visible playing video. No bridge, resource interception or saved player URLs.
private const val READ_PLAYER = """
(() => {
  const playing = Array.from(document.querySelectorAll('video')).filter(v => {
    const box = v.getBoundingClientRect(), style = getComputedStyle(v);
    return !v.paused && !v.ended && v.readyState >= 2 && box.width > 80 && box.height > 80 &&
      box.bottom > 0 && box.right > 0 && box.left < innerWidth && box.top < innerHeight &&
      style.visibility === 'visible' && style.display !== 'none' && Number(style.opacity) > 0;
  });
  if (playing.length !== 1) return null;
  const v = playing[0], source = v.currentSrc;
  if (!source.startsWith('https://') || source.length > 16000 || v.mediaKeys || v.srcObject ||
      v.controlsList?.contains('nodownload')) return null;
  const owners = new Set();
  for (let node = v; node && node !== document.body; node = node.parentElement) {
    if (node !== v && node.querySelectorAll('video').length !== 1) break;
    for (const key of ['awemeId','photoId','noteId','shortcode']) {
      if (node.dataset[key]) owners.add(node.dataset[key]);
    }
    if (node.matches('article,section,li,[role=listitem]')) break;
  }
  if (owners.size > 1) return null;
  const urls = new Set(Array.from(document.querySelectorAll(
    'meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]'
  ), tag => tag.content).filter(Boolean));
  return {
    page: location.href, source, owner: Array.from(owners)[0] || '',
    canonical: document.querySelector('link[rel="canonical"]')?.href ||
      document.querySelector('meta[property="og:url"]')?.content || '',
    declared: urls.size === 1 ? Array.from(urls)[0] : '',
    width: v.videoWidth, height: v.videoHeight
  };
})()
"""

private data class PlayingVideo(val source: String, val width: Int, val height: Int)

@Composable
internal fun MaterialBrowserScreen(link: String, onBack: () -> Unit, onLogin: (MaterialSite) -> Unit) {
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    val parser = remember(link) { MaterialSourceParser(link) }
    val store = context.concat.materials
    val original = remember(link) { store.itemByKey(parser.workKey)?.row?.toString() }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<PlayingVideo?>(null) }
    var notice by remember { mutableStateOf("请先播放这条作品，再识别当前视频") }

    fun inspect(expected: PlayingVideo? = null) {
        val view = browser ?: return
        if (!parser.sameVideoPage(view.url)) {
            notice = "请在平台账号中登录，再重新加载作品"
            return
        }
        val token = ++revision
        view.evaluateJavascript(READ_PLAYER) { raw ->
            if (browser !== view || revision != token) return@evaluateJavascript
            val data = runCatching { JSONObject(raw) }.getOrNull()
            val source = data?.let(parser::confirmedVideo)
            if (source == null || !parser.sameVideoPage(view.url) ||
                original != store.itemByKey(parser.workKey)?.row?.toString()) {
                notice = "无法确认当前作品，请重新打开并播放视频"
                return@evaluateJavascript
            }
            val result = PlayingVideo(source, data.optInt("width"), data.optInt("height"))
            when {
                expected == null -> preview = result
                expected != result -> notice = "视频已变化，请重新识别"
                MaterialTransferService.submit(context, link, source) -> onBack()
            }
        }
    }

    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(parser.site.labelZh, style = ConcatType.heading, color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(onClick = { onLogin(parser.site) }) { Text("平台账号", color = ConcatColors.fgMuted) }
            TextButton(onClick = { browser?.loadUrl(link) }) { Text("重新加载", color = ConcatColors.accent) }
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    configureWebView(this, parser.site.defaultDesktopWeb)
                    isSaveEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                            request.isForMainFrame && !parser.sameVideoPage(request.url.toString())

                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                            revision++
                            preview = null
                            if (!parser.sameVideoPage(url)) {
                                view.stopLoading()
                                notice = "请在平台账号中登录，再重新加载作品"
                            }
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            if (browser === view) {
                                browser = null
                                onBack()
                            }
                            return true
                        }
                    }
                    browser = this
                    loadUrl(link)
                }
            },
            onRelease = { view ->
                if (browser === view) browser = null
                view.destroy()
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Column(Modifier.fillMaxWidth().padding(Spacing.md)) {
            Text(notice, style = ConcatType.caption, color = ConcatColors.fgMuted)
            Spacer(Modifier.height(Spacing.sm))
            AccentButton("识别当前视频", onClick = { inspect() }, height = 44.dp, modifier = Modifier.fillMaxWidth())
        }
    }
    preview?.let { video ->
        AlertDialog(
            onDismissRequest = { preview = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text("下载当前视频", style = ConcatType.title, color = ConcatColors.fg) },
            text = { Text("${parser.site.labelZh} · ${video.width} × ${video.height}", color = ConcatColors.fgMuted) },
            confirmButton = {
                TextButton(onClick = { preview = null; inspect(video) }) {
                    Text(locale.text("bkcut.material.download"), color = ConcatColors.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { preview = null }) { Text(locale.text("common.cancel"), color = ConcatColors.fgMuted) }
            },
        )
    }
}
