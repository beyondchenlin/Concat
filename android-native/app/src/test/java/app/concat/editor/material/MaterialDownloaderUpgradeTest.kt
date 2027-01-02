// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException

/**
 * Unit verification for PRD v1.0 (bk-cut-material-downloader-20270101):
 * M1 Unified Login/Cookie codec & UA alignment,
 * M2 Scheme A (IG Polaris, XHS originVideoKey/LivePhoto, KS visionVideoDetail),
 * M3 Scheme B (yt-dlp trigger policy & info.json metadata),
 * M4 Browser Media Sniffer (blob: DOM state & passive CDN capture).
 */
class MaterialDownloaderUpgradeTest {

    private data class Reply(val body: String = "", val status: Int = 200)

    private fun parserWith(
        link: String,
        responses: Map<String, Reply>,
        signedIn: Boolean = false,
        capturedHeaders: MutableList<Map<String, String>> = mutableListOf(),
    ): MaterialSourceParser = MaterialSourceParser(
        link,
        { url ->
            val reply = responses[url.toString()] ?: error("Unexpected request to $url")
            val headers = linkedMapOf<String, String>()
            capturedHeaders.add(headers)
            object : HttpURLConnection(url) {
                override fun setRequestProperty(key: String?, value: String?) {
                    super.setRequestProperty(key, value)
                    if (key != null && value != null) headers[key] = value
                }
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = reply.status
                override fun getInputStream() = reply.body.byteInputStream()
                override fun getErrorStream() = reply.body.byteInputStream()
            }
        },
        { signedIn },
    )

    // --- M1: Unified UA, Login Domains, Session Detection, Netscape Cookie Codec ---

    @Test fun unifiedDesktopUaRejectsMobileAndControlChars() {
        val valid = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
        PlatformSession.rememberDesktopAgent(valid)
        assertEquals(valid, PlatformSession.desktopUserAgent())
        PlatformSession.rememberDesktopAgent("Mozilla/5.0 (Linux; Android 14; wv) Mobile Safari/537.36")
        assertEquals(valid, PlatformSession.desktopUserAgent())
        PlatformSession.rememberDesktopAgent("Mozilla/5.0\r\nInjected: 1")
        assertEquals(valid, PlatformSession.desktopUserAgent())
    }

    @Test fun loginDomainsPermitOAuthAndBlockExternalHosts() {
        assertTrue(MaterialSite.permitted(URL("https://www.facebook.com/login.php"), MaterialSite.IG.loginDomains))
        assertTrue(MaterialSite.permitted(URL("https://accountscenter.meta.com/"), MaterialSite.IG.loginDomains))
        assertFalse(MaterialSite.permitted(URL("https://evil.example.com/"), MaterialSite.IG.loginDomains))
        assertTrue(MaterialSite.permitted(URL("https://passport.kuaishou.com/pc/account/login"), MaterialSite.KS.loginDomains))
        assertTrue(MaterialSite.permitted(URL("https://sso.douyin.com/login"), MaterialSite.DY.loginDomains))
    }

    @Test fun xhsSessionDetectionDistinguishesGuestFromAuthenticated() {
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.XHS, "a1=visitor; webId=abc"))
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.XHS, "web_session=030037a1b2c3d4e5f6"))
        assertTrue(PlatformSession.hasSessionCookie(MaterialSite.XHS, "a1=abc; web_session=040069a1b2c3d4e5f6"))
        assertTrue(PlatformSession.hasSessionCookie(MaterialSite.XHS, "id_token=jwt_token_value"))
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.KS, "did=guest; userId=123"))
        assertFalse(PlatformSession.hasSessionCookie(MaterialSite.KS, "passToken=test; userId=0"))
        assertTrue(PlatformSession.hasSessionCookie(MaterialSite.KS, "passToken=test; userId=123"))
        assertTrue(PlatformSession.hasSessionCookie(MaterialSite.KS, "kuaishou.server.web_st=test"))
    }

    @Test fun netscapeCookieCodecFiltersForeignDomainsAndExportsCleanly() {
        val raw = """
            # Netscape HTTP Cookie File
            .instagram.com	TRUE	/	TRUE	2147483647	sessionid	ig_secret_123
            #HttpOnly_.instagram.com	TRUE	/	TRUE	0	csrftoken	csrf_456
            .evil.com	TRUE	/	TRUE	0	stolen	nope
            .instagram.com	TRUE	/	TRUE	1000	expired_key	old
        """.trimIndent()
        val parsed = PlatformCookieCodec.parseForSite(MaterialSite.IG, raw, nowSeconds = 1_700_000_000L)
        assertEquals(listOf("sessionid", "csrftoken"), parsed.map { it.name })
        assertTrue(parsed.all { it.domain.endsWith("instagram.com") })

        val headerParsed = PlatformCookieCodec.parseForSite(MaterialSite.XHS, "Cookie: a1=aaa; web_session=040069xyz")
        assertEquals(listOf("a1", "web_session"), headerParsed.map { it.name })

        val exported = PlatformCookieCodec.toNetscape(
            MaterialSite.IG,
            mapOf(
                "https://www.instagram.com/" to "sessionid=abc; csrftoken=def",
                "https://evil.example.com/" to "bad=1",
            ),
        )
        assertTrue(exported.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(exported.contains(".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tabc"))
        assertFalse(exported.contains("evil.example.com"))
    }

    // --- M2: Scheme A Four-Platform Parser Upgrade ---

    @Test fun instagramDesktopHeadersAndPolarisSjsExtractionWorkWithoutLogin() {
        val link = "https://www.instagram.com/reel/DhhibISSGAL/"
        val clip = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m86/sample.mp4"
        val cover = "https://instagram.fsac1-1.fna.fbcdn.net/v/cover.jpg"
        // Include huge filler script ahead of data-sjs to prove direct Polaris extraction bypasses 40k scan cap.
        val polarisHtml = """
            <html><head><link rel="canonical" href="$link"></head><body>
            <script type="application/json" data-sjs>{"require":[["RelayPrefetchedStreamCache","next",[],{"__bbox":{"result":{"data":{"xig_polaris_media":{"if_not_gated_logged_out":{"code":"DhhibISSGAL","pk":"4062679736768815115","media_type":2,"user":{"username":"jiwonbyun1957"},"caption":{"text":"Test reel caption"},"like_count":214,"comment_count":59,"image_versions2":{"candidates":[{"url":"$cover"}]},"video_versions":[{"type":101,"url":"$clip"}]}}}}}}]]}</script>
            </body></html>
        """.trimIndent()
        val headers = mutableListOf<Map<String, String>>()
        val p = parserWith(link, mapOf(link to Reply(polarisHtml)), signedIn = false, capturedHeaders = headers)
        p.resolve()

        assertEquals("IG-DhhibISSGAL", p.workKey)
        assertEquals("jiwonbyun1957", p.author)
        assertEquals(clip, p.candidates().single().url)
        assertEquals(cover, p.coverUrl)

        val reqHeaders = headers.single()
        assertEquals(PlatformSession.desktopUserAgent(), reqHeaders["User-Agent"])
        assertEquals("navigate", reqHeaders["Sec-Fetch-Mode"])
        assertTrue(reqHeaders["Accept"].orEmpty().contains("text/html"))
    }

    @Test fun xhsPrioritizesOriginVideoKeyAndSupportsLivePhotoAlbum() {
        val id = "674051740000000007027a15"
        val link = "https://www.xiaohongshu.com/explore/$id"
        val originKey = "spectrum/abc123456789.mp4"
        val streamUrl = "https://sns-video-qc.xhscdn.com/stream/low.mp4"
        val html = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{"$id":{"note":{"noteId":"$id","type":"video","title":"XHS Video","video":{"consumer":{"originVideoKey":"$originKey"},"media":{"stream":{"h264":[{"width":720,"height":1280,"masterUrl":"$streamUrl"}]}}}}}}}}</script>"""
        val p = parserWith(link, mapOf(link to Reply(html)))
        p.resolve()
        assertEquals(
            listOf("https://sns-video-bd.xhscdn.com/$originKey", streamUrl),
            p.candidates().map { it.url },
        )

        val liveId = "674051740000000007027a16"
        val liveLink = "https://www.xiaohongshu.com/explore/$liveId"
        val liveMp4 = "https://sns-video-bd.xhscdn.com/live/clip1.mp4"
        val liveHtml = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{"$liveId":{"note":{"noteId":"$liveId","type":"normal","imageList":[{"livePhoto":true,"urlDefault":"https://sns-webpic-qc.xhscdn.com/1.jpg","stream":{"h264":[{"masterUrl":"$liveMp4"}]}},{"livePhoto":false,"urlDefault":"https://sns-webpic-qc.xhscdn.com/2.jpg"}]}}}}}</script>"""
        val lp = parserWith(liveLink, mapOf(liveLink to Reply(liveHtml)))
        lp.resolve()
        assertEquals(2, lp.slides.size)
        assertTrue(lp.slides[0].isVideo)
        assertEquals(liveMp4, lp.slides[0].url)
        assertFalse(lp.slides[1].isVideo)
    }

    @Test fun kuaishouParsesPhotoH265AndVisionVideoDetail() {
        val link = "https://www.kuaishou.com/short-video/3xtestphoto123"
        val h265 = "https://txmov2.a.kwimgs.com/h265_clean.mp4"
        val html = """<script>window.__APOLLO_STATE__={"defaultClient":{"VisionVideoDetailPhoto:3xtestphoto123":{"id":"3xtestphoto123","caption":"KS Clip","photoH265Url":"$h265"}}}</script>"""
        val p = parserWith(link, mapOf(link to Reply(html)))
        p.resolve()
        assertEquals("KS-3xtestphoto123", p.workKey)
        assertEquals(h265, p.candidates().single().url)
    }

    // --- M3: Scheme B yt-dlp Trigger Policy & Metadata Parsing ---

    @Test fun ytDlpTriggerPolicyRespectsSiteAndFatalErrors() {
        assertTrue(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("Ins 未提供视频地址")))
        assertTrue(YtDlpFallbackEngine.shouldTrigger(MaterialSite.XHS, MaterialReasonException("页面未提供可下载的图片或视频")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.XHS, MaterialReasonException("请登录", pauseSite = true)))
        assertTrue(YtDlpFallbackEngine.shouldTrigger(MaterialSite.DY, MaterialReasonException("视频线路超时")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.KS, MaterialReasonException("未解析到媒体")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, UnknownHostException("offline")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("平台只返回带水印版本，未保存")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("手机存储空间不足", pauseBatch = true)))
    }

    @Test fun ytDlpInfoJsonPopulatesWorkMetadata() {
        val info = JSONObject()
            .put("title", "Video by jiwonbyun1957")
            .put("description", "First line caption\nSecond line")
            .put("uploader", "CreatorName")
            .put("uploader_id", "49947745255")
            .put("thumbnail", "https://instagram.fsac1-1.fna.fbcdn.net/thumb.jpg")
            .put("like_count", 214)
            .put("comment_count", 59)
        val parsed = YtDlpFallbackEngine.parseInfoObject(info)
        assertEquals("First line caption", parsed.title)
        assertEquals("CreatorName", parsed.author)
        assertEquals(214L, parsed.likes)
        assertEquals(59L, parsed.comments)
        assertEquals("49947745255", parsed.uploaderId)
    }

    // --- M4: Browser Media Sniffer (blob: DOM State + Passive CDN Capture) ---

    @Test fun browserSnifferResolvesBlobViaDomStateAndPassiveCapture() {
        val link = "https://www.instagram.com/reel/DhhibISSGAL/"
        val p = MaterialSourceParser(link)
        val domMp4 = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m86/full.mp4"
        val rangedChunk = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m367/chunk.mp4?bytestart=0&byteend=65535"
        val audioOnly = "https://instagram.fsac1-1.fna.fbcdn.net/o1/v/t2/f2/m78/audio.mp4"
        val imageThumb = "https://instagram.fsac1-1.fna.fbcdn.net/v/t51.2885-15/thumb.jpg"

        assertTrue(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.IG, domMp4))
        assertFalse(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.IG, audioOnly))
        assertFalse(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.IG, imageThumb))
        assertEquals(domMp4, BrowserMediaSniffer.bestCapturedUrl(MaterialSite.IG, listOf(rangedChunk, domMp4)))

        // Case 1: Desktop <video> is blob:, DOM state provides verified workId source.
        val blobDom = JSONObject()
            .put("page", link)
            .put("source", "")
            .put("isBlob", true)
            .put("domSource", domMp4)
            .put("domOwner", "DhhibISSGAL")
            .put("width", 1080)
            .put("height", 1920)
        val resolvedDom = BrowserMediaSniffer.resolve(p, link, blobDom, emptyList())
        assertNotNull(resolvedDom)
        assertEquals(domMp4, resolvedDom!!.source)
        assertEquals("页面数据", resolvedDom.originLabel)

        // Case 2: DOM has no source, passive shouldInterceptRequest capture resolves full MP4.
        val blobNoDom = JSONObject().put("page", link).put("source", "").put("isBlob", true)
        val resolvedNet = BrowserMediaSniffer.resolve(p, link, blobNoDom, listOf(rangedChunk, domMp4))
        assertNotNull(resolvedNet)
        assertEquals(domMp4, resolvedNet!!.source)
        assertEquals("网络嗅探", resolvedNet.originLabel)

        // Case 3: Foreign page URL is always rejected.
        assertNull(BrowserMediaSniffer.resolve(p, "https://www.instagram.com/reel/OtherId999/", blobNoDom, listOf(domMp4)))
    }

    // --- Independent Review #1 & #2 Regression Tests ---

    @Test fun reviewFixes_cookieSecurityAndPersistenceAndSsoOrigins() {
        // Foreign-only Netscape file must NEVER fall back to header parser.
        val foreignNetscape = "# Netscape HTTP Cookie File\n.evil.com\tTRUE\t/\tTRUE\t0\tprefs\ta=b;sessionid=stolen\n"
        assertTrue(PlatformCookieCodec.parseForSite(MaterialSite.IG, foreignNetscape).isEmpty())

        // Path injection with semicolon and tab characters in value are rejected.
        val badPath = ".instagram.com\tTRUE\t/; Domain=evil.com\tTRUE\t0\tsessionid\tabc\n"
        assertTrue(PlatformCookieCodec.parseForSite(MaterialSite.IG, badPath).isEmpty())

        // Set-Cookie header always carries Expires= and omits Domain= for __Host- cookies.
        val hostEntry = PlatformCookieCodec.CookieEntry(".instagram.com", true, "/", true, 0L, "__Host-sess", "val123")
        val hostHeader = PlatformCookieCodec.buildSetCookieHeader(hostEntry, nowSeconds = 1_700_000_000L)
        assertTrue(hostHeader.contains("Expires="))
        assertTrue(hostHeader.contains("Secure"))
        assertFalse(hostHeader.contains("Domain="))

        // SSO origins are included for clearing and detection.
        val igOrigins = PlatformCookieCodec.allCookieOrigins(MaterialSite.IG)
        assertTrue(igOrigins.any { it.contains("facebook.com") })
        assertTrue(igOrigins.any { it.contains("accountscenter.meta.com") })
    }

    @Test fun reviewFixes_xhsNullOriginKeyAnd403FallbackToStream() {
        val id = "674051740000000007027a17"
        val link = "https://www.xiaohongshu.com/explore/$id"
        val streamUrl = "https://sns-video-qc.xhscdn.com/stream/signed.mp4"
        // JSON null originVideoKey must not produce .../null
        val nullHtml = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{"$id":{"note":{"noteId":"$id","type":"video","video":{"consumer":{"originVideoKey":null},"media":{"stream":{"h264":[{"width":720,"height":1280,"masterUrl":"$streamUrl"}]}}}}}}}}</script>"""
        val pNull = parserWith(link, mapOf(link to Reply(nullHtml)))
        pNull.resolve()
        assertEquals(listOf(streamUrl), pNull.candidates().map { it.url })

        // Synthesized xhs_origin HTTP 403 must fall back to signed stream without pausing site.
        val originUrl = "https://sns-video-bd.xhscdn.com/spectrum/blocked.mp4"
        val originHtml = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{"$id":{"note":{"noteId":"$id","type":"video","video":{"consumer":{"originVideoKey":"spectrum/blocked.mp4"},"media":{"stream":{"h264":[{"width":720,"height":1280,"masterUrl":"$streamUrl"}]}}}}}}}}</script>"""
        val p403 = parserWith(
            link,
            mapOf(
                link to Reply(originHtml),
                originUrl to Reply("forbidden", status = 403),
                streamUrl to Reply("0000ftypisom-ok", status = 200),
            ),
        )
        p403.resolve()
        val tmp = java.io.File.createTempFile("xhs-fallback-", ".mp4")
        try {
            val sha = p403.downloadVerified(tmp, { _, _, _ -> }, {})
            assertEquals(64, sha.length)
            assertEquals("0000ftypisom-ok", tmp.readText())
        } finally {
            tmp.delete()
        }
    }

    @Test fun reviewFixes_igMultiplePolarisBlocksAndLoggedInLookupDesktopUaAndShareP() {
        assertEquals("https://www.instagram.com/share/p/Abc12345/", MaterialSourceParser("https://www.instagram.com/share/p/Abc12345/").publicDownloadLink())

        val link = "https://www.instagram.com/reel/TargetReel1/"
        val clip = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m86/target.mp4"
        // First xig_polaris_media is unrelated; second matches TargetReel1. Also short visible login banner must not falsely abort.
        val html = """
            <html><body><div>Log in to continue</div>
            <script data-sjs>[{"xig_polaris_media":{"if_not_gated_logged_out":{"code":"OtherReel"}}},{"xig_polaris_media":{"if_not_gated_logged_out":{"code":"TargetReel1","video_versions":[{"url":"$clip"}]}}}]</script>
            </body></html>
        """.trimIndent()
        val p = parserWith(link, mapOf(link to Reply(html)))
        p.resolve()
        assertEquals(clip, p.candidates().single().url)

        // Signed-in instagramLookup sends Desktop UA + Referer + X-IG-App-ID.
        val errLink = "https://www.instagram.com/reel/SignedReel1/"
        val canonicalPost = "https://www.instagram.com/p/SignedReel1/"
        val embed = "https://i.instagram.com/api/v1/oembed/?url=https%3A%2F%2Fwww.instagram.com%2Fp%2FSignedReel1%2F"
        val info = "https://i.instagram.com/api/v1/media/123456789_1/info/"
        val hdrs = mutableListOf<Map<String, String>>()
        val ps = parserWith(
            errLink,
            mapOf(
                errLink to Reply("""<script>{"pageID":"httpErrorPage"}</script>"""),
                canonicalPost to Reply("""<script>{"pageID":"httpErrorPage"}</script>"""),
                embed to Reply("""{"media_id":"123456789_1"}"""),
                info to Reply("""{"items":[{"code":"SignedReel1","pk":"123456789","video_versions":[{"url":"$clip"}]}]}"""),
            ),
            signedIn = true,
            capturedHeaders = hdrs,
        )
        ps.resolve()
        val infoHeaders = hdrs.last()
        assertEquals(PlatformSession.desktopUserAgent(), infoHeaders["User-Agent"])
        assertEquals("936619743392459", infoHeaders["X-IG-App-ID"])
        assertEquals("https://www.instagram.com/", infoHeaders["Referer"])
    }

    @Test fun reviewFixes_browserSnifferRejectsRangesAndConfirmsWithoutRace() {
        val link = "https://www.instagram.com/reel/DhhibISSGAL/"
        val p = MaterialSourceParser(link)
        val fullMp4 = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m86/full.mp4"
        val ranged = "https://instagram.fsac1-2.fna.fbcdn.net/o1/v/t2/f2/m367/chunk.mp4?bytestart=0&byteend=9999"
        assertFalse(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.IG, ranged))
        assertFalse(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.DY, "https://aweme.snssdk.com/aweme/v1/feed/"))
        assertTrue(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.DY, "https://aweme.snssdk.com/aweme/v1/play/?video_id=123"))
        assertFalse(BrowserMediaSniffer.isSniffableMediaUrl(MaterialSite.KS, "https://txmov2.a.kwimgs.com/upic/avatar.avif"))

        // Confirmation succeeds even when a second URL arrives or dimensions update while dialog is open.
        val preview = BrowserMediaSniffer.SniffedVideo(fullMp4, 0, 0, "网络嗅探")
        val domChanged = JSONObject().put("page", link).put("width", 1080).put("height", 1920)
        assertTrue(BrowserMediaSniffer.confirmSource(p, link, preview, domChanged, listOf(fullMp4, "https://instagram.fsac1-2.fna.fbcdn.net/other.mp4")))
        assertFalse(BrowserMediaSniffer.confirmSource(p, "https://www.instagram.com/reel/Other123/", preview, domChanged, listOf(fullMp4)))
    }

    @Test fun reviewFixes_ytDlpRateLimitAndDownloadFilesCleanup() {
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("平台限流（HTTP 429），请稍后重试", pauseSite = true)))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("作品页不可用（404），请重新复制完整分享链接")))
        assertTrue(YtDlpFallbackEngine.shouldTrigger(MaterialSite.IG, MaterialReasonException("媒体地址不可用（404），已尝试 1 个地址，未入库")))
        assertFalse(YtDlpFallbackEngine.shouldTrigger(MaterialSite.XHS, MaterialReasonException("平台未提供完整图集，未入库")))

        val dir = java.nio.file.Files.createTempDirectory("bkcut-stage-test").toFile()
        try {
            val id = java.util.UUID.randomUUID().toString()
            val files = DownloadFiles(dir, id)
            files.prepare()
            java.io.File(files.stage, "ytdlp_out.f137.mp4").writeText("part")
            java.io.File(files.stage, "bkcut-cookies-ig-test.txt").writeText("secret")
            files.discardStage()
            assertFalse(files.stage.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
