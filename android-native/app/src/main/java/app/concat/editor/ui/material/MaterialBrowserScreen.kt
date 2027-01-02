// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.graphics.Bitmap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import app.concat.editor.material.BrowserMediaSniffer
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialWorkTable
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private val NON_MEDIA_DEST = setOf("image", "script", "style", "font", "document", "iframe", "manifest")

/**
 * Inspects the active playing <video> AND hydrated DOM payloads (`xig_polaris_media`,
 * `xdt_shortcode_media`, `__INITIAL_STATE__`, `__APOLLO_STATE__`, `INIT_STATE`) so desktop
 * MSE `blob:` players can still resolve the exact progressive MP4 belonging to `expectedWorkId`.
 */
private fun buildReadPlayerScript(expectedWorkId: String): String {
    val quotedId = JSONObject.quote(expectedWorkId)
    return """
(() => {
  const workId = $quotedId;
  const videos = Array.from(document.querySelectorAll('video')).filter(v => {
    const box = v.getBoundingClientRect(), style = getComputedStyle(v);
    return box.width > 80 && box.height > 80 &&
      box.bottom > 0 && box.right > 0 && box.left < innerWidth && box.top < innerHeight &&
      style.visibility === 'visible' && style.display !== 'none' && Number(style.opacity) > 0;
  });
  const playing = videos.filter(v => !v.paused && !v.ended && v.readyState >= 2);
  const v = playing.length === 1 ? playing[0] : (videos.length === 1 ? videos[0] : null);
  const source = (v && !v.mediaKeys && !v.srcObject && !v.controlsList?.contains('nodownload')) ? (v.currentSrc || '') : '';
  const owners = new Set();
  if (v) {
    for (let node = v; node && node !== document.body; node = node.parentElement) {
      if (node !== v && node.querySelectorAll('video').length !== 1) break;
      for (const key of ['awemeId','photoId','noteId','shortcode']) {
        if (node.dataset[key]) owners.add(node.dataset[key]);
      }
      if (node.matches('article,section,li,[role=listitem]')) break;
    }
  }
  const urls = new Set(Array.from(document.querySelectorAll(
    'meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]'
  ), tag => tag.content).filter(Boolean));

  let domSource = '';
  let domOwner = '';
  const pickUrl = (u) => {
    if (typeof u !== 'string') return '';
    const norm = u.trim().replace(/^http:/i, 'https:');
    return (norm.startsWith('https://') && norm.length <= 16000) ? norm : '';
  };

  // 1) Instagram desktop Relay <script data-sjs> xig_polaris_media / xdt_shortcode_media
  if (!domSource && workId) {
    const visitKey = (o, k, d, cb) => {
      if (!o || typeof o !== 'object' || d > 28) return false;
      if (Object.prototype.hasOwnProperty.call(o, k) && o[k] && typeof o[k] === 'object') {
        if (cb(o[k])) return true;
      }
      if (Array.isArray(o)) {
        for (let i = 0; i < o.length; i++) { if (visitKey(o[i], k, d + 1, cb)) return true; }
      } else {
        for (const key of Object.keys(o)) { if (visitKey(o[key], k, d + 1, cb)) return true; }
      }
      return false;
    };
    const checkIgItem = (item) => {
      if (!item || (item.code !== workId && item.shortcode !== workId)) return false;
      const vv = Array.isArray(item.video_versions) ? item.video_versions : [];
      const u = pickUrl(vv[0]?.url || item.video_url || item.videoUrl);
      if (u) { domSource = u; domOwner = workId; return true; }
      return false;
    };
    for (const s of document.querySelectorAll('script[data-sjs],script[type="application/json"]')) {
      const txt = s.textContent || '';
      if (!txt.includes('xig_polaris_media') && !txt.includes('xdt_api__v1__media__shortcode__web_info') && !txt.includes('xdt_shortcode_media')) continue;
      try {
        const parsed = JSON.parse(txt);
        if (visitKey(parsed, 'xig_polaris_media', 0, pm => checkIgItem(pm.if_not_gated_logged_out || pm))) break;
        if (visitKey(parsed, 'xdt_api__v1__media__shortcode__web_info', 0, wi => Array.isArray(wi.items) && wi.items.some(checkIgItem))) break;
        if (visitKey(parsed, 'xdt_shortcode_media', 0, checkIgItem)) break;
      } catch (_) {}
    }
  }

  // 2) Xiaohongshu window.__INITIAL_STATE__
  if (!domSource && workId && window.__INITIAL_STATE__) {
    try {
      const note = window.__INITIAL_STATE__?.note?.noteDetailMap?.[workId]?.note;
      if (note) {
        const originKey = note?.video?.consumer?.originVideoKey;
        if (typeof originKey === 'string' && originKey !== 'null' && /^[A-Za-z0-9_./-]{4,300}$/.test(originKey) && !originKey.includes('..')) {
          domSource = 'https://sns-video-bd.xhscdn.com/' + originKey.replace(/^\/+/, '');
        }
        if (!domSource) {
          const stream = note?.video?.media?.stream;
          for (const codec of ['h264', 'h265', 'av1']) {
            const list = stream?.[codec];
            if (Array.isArray(list) && list.length) {
              domSource = pickUrl(list[0]?.masterUrl || list[0]?.backupUrls?.[0]);
              if (domSource) break;
            }
          }
        }
        if (domSource) domOwner = workId;
      }
    } catch (_) {}
  }

  // 3) Kuaishou window.__APOLLO_STATE__ / window.INIT_STATE
  if (!domSource && workId && (window.__APOLLO_STATE__ || window.INIT_STATE)) {
    try {
      const sources = [window.__APOLLO_STATE__?.defaultClient, window.__APOLLO_STATE__, window.INIT_STATE?.data, window.INIT_STATE];
      for (const root of sources) {
        if (!root || typeof root !== 'object') continue;
        const candidates = (root.id === workId || root.photoId === workId) ? [root] : Object.values(root);
        for (const val of candidates) {
          if (val && typeof val === 'object' && (val.id === workId || val.photoId === workId)) {
            domSource = pickUrl(val.photoUrl || val.photoH265Url || val.mainMvUrls?.[0]?.url);
            if (domSource) { domOwner = workId; break; }
          }
        }
        if (domSource) break;
      }
    } catch (_) {}
  }

  return {
    page: location.href,
    source: (playing.length === 1 && source.startsWith('https://')) ? source : '',
    isBlob: source.startsWith('blob:'),
    owner: owners.size === 1 ? Array.from(owners)[0] : '',
    canonical: document.querySelector('link[rel="canonical"]')?.href ||
      document.querySelector('meta[property="og:url"]')?.content || '',
    declared: urls.size === 1 ? Array.from(urls)[0] : '',
    domSource,
    domOwner,
    width: v ? (v.videoWidth || 0) : 0,
    height: v ? (v.videoHeight || 0) : 0
  };
})()
"""
}

@Composable
internal fun MaterialBrowserScreen(link: String, onBack: () -> Unit, onLogin: (MaterialSite) -> Unit) {
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    val parser = remember(link) { MaterialSourceParser(link) }
    val store = context.concat.materials
    val original = remember(link) { store.itemByKey(parser.workKey)?.row?.toString() }
    val short = remember(link) {
        if (parser.site == MaterialSite.XHS && parser.page.query == null && original != null)
            MaterialWorkTable.shareLink(JSONObject(original)) else null
    }
    val entry = short ?: link
    // A saved short URL is only an entry point. Recognition still requires the exact work ID.
    fun canNavigate(raw: String) = raw == short || parser.sameVideoPage(raw)
    var browser by remember { mutableStateOf<WebView?>(null) }
    val revision = remember(link) { AtomicInteger(0) }
    var preview by remember { mutableStateOf<BrowserMediaSniffer.SniffedVideo?>(null) }
    var notice by remember { mutableStateOf("请等待视频加载或播放后，点击下方按钮识别视频") }
    var sniffedCount by remember { mutableIntStateOf(0) }
    val capturedUrls = remember(link) { CopyOnWriteArrayList<String>() }
    val readPlayerScript = remember(parser.workId) { buildReadPlayerScript(parser.workId) }

    val downloadPrompt = rememberDownloadPrompt()
    fun inspect(expected: BrowserMediaSniffer.SniffedVideo? = null) {
        val view = browser ?: return
        if (!parser.sameVideoPage(view.url)) {
            notice = "请在平台账号中登录，再重新加载作品"
            return
        }
        val token = revision.incrementAndGet()
        val snapshotCaptured = capturedUrls.toList()
        view.evaluateJavascript(readPlayerScript) { raw ->
            if (browser !== view || revision.get() != token) return@evaluateJavascript
            val data = runCatching { JSONObject(raw) }.getOrNull()
            if (original != store.itemByKey(parser.workKey)?.row?.toString()) {
                notice = "作品已变化，请重新打开"
                return@evaluateJavascript
            }
            if (expected != null) {
                if (!BrowserMediaSniffer.confirmSource(parser, view.url, expected, data, snapshotCaptured)) {
                    notice = "视频已变化，请重新识别"
                    return@evaluateJavascript
                }
                downloadPrompt.request { options ->
                    if (browser !== view || revision.get() != token || original != store.itemByKey(parser.workKey)?.row?.toString())
                        notice = "作品已变化，请重新识别"
                    else if (MaterialTransferService.submit(context, link, expected.source, options)) onBack()
                }
                return@evaluateJavascript
            }
            val resolved = BrowserMediaSniffer.resolve(parser, view.url, data, snapshotCaptured)
            if (resolved == null || !parser.sameVideoPage(view.url)) {
                notice = if (data?.optBoolean("isBlob") == true) {
                    "当前视频为分段流，请点击播放几秒后再试，或先在平台账号登录"
                } else {
                    "无法确认当前作品，请重新打开并播放视频"
                }
                return@evaluateJavascript
            }
            preview = resolved
        }
    }

    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(parser.site.labelZh, style = ConcatType.heading, color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(onClick = { onLogin(parser.site) }) { Text("平台账号", color = ConcatColors.fgMuted) }
            TextButton(onClick = {
                revision.incrementAndGet()
                capturedUrls.clear()
                sniffedCount = 0
                browser?.loadUrl(entry)
            }) { Text("重新加载", color = ConcatColors.accent) }
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    configureWebView(this, short == null && !entry.contains("/discovery/item/") && ctx.desktopWeb(parser.site))
                    isSaveEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val raw = request.url.toString()
                            if (!raw.startsWith("https://", ignoreCase = true)) {
                                notice = "已阻止跳转外部 App，请继续在网页内播放"
                                return true
                            }
                            if (!canNavigate(raw)) {
                                notice = "请在平台账号中登录，再重新加载作品"
                                return true
                            }
                            return false
                        }

                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                            revision.incrementAndGet()
                            preview = null
                            capturedUrls.clear()
                            sniffedCount = 0
                            if (!canNavigate(url)) {
                                view.stopLoading()
                                notice = "请在平台账号中登录，再重新加载作品"
                            } else {
                                notice = "正在加载作品页，播放后点击识别…"
                            }
                        }

                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val dest = request.requestHeaders?.entries
                                ?.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
                                ?.value?.lowercase().orEmpty()
                            if (dest in NON_MEDIA_DEST) return null
                            val reqUrl = request.url?.toString().orEmpty()
                            val token = revision.get()
                            if (capturedUrls.size < 48 && BrowserMediaSniffer.isSniffableMediaUrl(parser.site, reqUrl)) {
                                if (!capturedUrls.contains(reqUrl)) {
                                    capturedUrls.add(reqUrl)
                                    val count = capturedUrls.size
                                    view.post {
                                        if (browser === view && revision.get() == token) {
                                            sniffedCount = count
                                            notice = "已捕获 $count 路媒体流，点击下方按钮确认下载"
                                        }
                                    }
                                }
                            }
                            return null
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
                    loadUrl(entry)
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
            AccentButton(
                if (sniffedCount > 0) "识别并下载当前视频（已嗅探 $sniffedCount 路）" else "识别当前视频",
                onClick = { inspect() },
                height = 44.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    preview?.let { video ->
        val dimText = if (video.width > 0 && video.height > 0) " · ${video.width} × ${video.height}" else ""
        AlertDialog(
            onDismissRequest = { preview = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text("下载当前视频", style = ConcatType.title, color = ConcatColors.fg) },
            text = { Text("${parser.site.labelZh} · ${video.originLabel}$dimText", color = ConcatColors.fgMuted) },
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
