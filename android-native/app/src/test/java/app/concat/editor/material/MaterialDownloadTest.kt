// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/** Offline HTTP transcripts. Any unexpected request fails the test before it reaches the network. */
class MaterialDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = "7312345678901234567"
    private val work = "https://www.douyin.com/video/$id"
    private val share = "https://www.iesdouyin.com/share/video/$id/"
    private val first = "https://v1.douyinvod.com/file?sig=a%2Fb+c"
    private val second = "https://v2.douyinvod.com/other"
    private val edge = "https://a.b.c.jspcdn.cn/original"
    private val movie = "0000ftypisom-test"
    private val temp get() = File(folder.root, "download.part")
    private val responses = mutableMapOf<String, Reply>()
    private val requests = mutableListOf<HttpURLConnection>()

    private data class Reply(
        val body: String = "", val status: Int = 200, val location: String? = null,
        val retryAfter: String? = null, val size: Long = body.toByteArray().size.toLong(),
    )

    private fun parser(link: String = work, signedIn: Boolean = false) = MaterialSourceParser(link, { url ->
        val reply = responses[url.toString()] ?: error("Unexpected request to $url")
        object : HttpURLConnection(url) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getResponseCode(): Int {
                if (reply.status == -2) throw java.net.UnknownHostException()
                if (reply.status == -1) throw SocketTimeoutException()
                return reply.status
            }
            override fun getHeaderField(name: String?) = when (name) {
                "Location" -> reply.location
                "Retry-After" -> reply.retryAfter
                else -> null
            }
            override fun getContentLengthLong() = reply.size
            override fun getInputStream(): java.io.InputStream = if (reply.status == 200 && reply.body == "TRUNCATED") {
                object : java.io.InputStream() {
                    override fun read(): Int = throw java.net.ProtocolException("unexpected end of stream")
                }
            } else reply.body.byteInputStream()
            override fun getErrorStream() = reply.body.byteInputStream()
        }.also { requests.add(it) }
    }, { signedIn })

    private fun script(video: String, key: String = id) =
        """<script>{"aweme_id":"$key","video":$video}</script>"""
    private fun twoRoutes() = script("""{"play_addr":{"url_list":["$first","$second"]}}""")
    private fun fetch(p: MaterialSourceParser, verify: (File) -> Unit = {}) =
        p.downloadVerified(temp, { _, _, _ -> }, verify)

    @Test fun originalSizeMustMatchWhileLegacyFilesRemainUsable() {
        assertFalse(temp.completeOriginal(0))
        temp.writeText("test")
        assertTrue(temp.completeOriginal(0))
        assertTrue(temp.completeOriginal(4))
        assertFalse(temp.completeOriginal(100))
        temp.writeText("")
        assertFalse(temp.completeOriginal(0))
    }

    @Test fun fullRenditionListStillKeepsDirectAndLaterHighQualityRoutes() {
        val many = (1..100).joinToString(",") {
            """{"width":720,"height":1280,"url":"https://v1.douyinvod.com/$it"}"""
        }
        responses[share] = Reply(script("""{"play_addr":"$first","bit_rate":[$many]}""") +
            script("""{"playAddrH264":{"width":2160,"height":3840,"urlList":["$second"]}}"""))
        val p = parser()
        p.resolve()
        assertEquals(96, p.candidates().size)
        assertEquals(first, p.candidates().last().url)
        assertEquals(second, p.candidates().first().url)
    }

    @Test fun failedStorageNeverRetriesAnotherRendition() {
        responses[share] = Reply(twoRoutes())
        responses[first] = Reply(movie)
        val p = parser()
        p.resolve()
        assertThrows(java.io.IOException::class.java) { fetch(p) { throw java.io.IOException("no space") } }
        assertFalse(temp.exists())
        assertEquals(first, requests.last().url.toString())
    }

    @Test fun nestedAndEncodedRenditionsAreRankedOnlyWithinMatchedWork() {
        val data = """{"awemeId":"$id","video":{"bitRateList":[{"gearName":"hd_720p","playAddr":{"Width":1080,"Height":1920,"UrlList":["$second"]}}]}}"""
        val html = script("""{"play_addr":"$first","url":"https://v1.douyinvod.com/poster"}""") +
            script("""{"play_addr":"https://v1.douyinvod.com/unrelated"}""", "7312345678901234568") +
            """<script id="RENDER_DATA">${URLEncoder.encode(data, "UTF-8")}</script>"""
        responses[share] = Reply(html)
        val p = parser()
        p.resolve()
        assertEquals(listOf(second, first), p.candidates().map { it.url })
        assertEquals(1080, p.candidates().first().grade)
    }

    @Test fun suppliedRoutesRemainAndOnlyMissingPlaybackLineIsAdded() {
        val play = "https://aweme.snssdk.com/aweme/v1/play/?video_id=video1234&ratio=1080p&line=0"
        responses[share] = Reply(script("""{"playAddr":{"urlList":["$play","$first","$first"]}}"""))
        val p = parser()
        p.resolve()
        assertEquals(listOf(play, play.dropLast(1) + "1", first), p.candidates().map { it.url })
    }

    @Test fun transientOrInvalidMediaFallsBackAndOnlyVerifiedBytesSurvive() {
        responses[share] = Reply(twoRoutes())
        responses[second] = Reply(movie)
        for (bad in listOf(Reply(status = -1), Reply(status = 503), Reply(status = 410),
            Reply("<html>expired</html>"), Reply(movie, size = 2345), Reply("TRUNCATED"),
            Reply(movie, size = MaterialSourceParser.MAX_WORK_BYTES + 1),
            Reply(status = 302, location = "https://other.invalid/out"))) {
            responses[first] = bad
            val p = parser()
            p.resolve()
            assertEquals(64, fetch(p).length)
            assertEquals(second, requests.last().url.toString())
            assertEquals(movie, temp.readText())
        }
    }

    @Test fun decodeFailureTriesNextAndCleansUpWhenExhausted() {
        responses[share] = Reply(twoRoutes())
        responses[first] = Reply(movie)
        responses[second] = Reply(movie)
        val p = parser()
        p.resolve()
        val failure = assertThrows(MaterialReasonException::class.java) {
            fetch(p) { throw MaterialInvalidMediaException("无法解码") }
        }
        assertTrue(failure.message!!.contains("2 个地址"))
        assertFalse(temp.exists())
    }

    @Test fun accessRefusalsNeverAdvanceToSecondAddress() {
        responses[share] = Reply(twoRoutes())
        for (bad in listOf(Reply(status = 401), Reply(status = 403), Reply(status = 429),
            Reply(status = 503, retryAfter = "30"), Reply("<html>请完成验证</html>", status = 503),
            Reply("""{"error":"login_required"}"""), Reply("<title>安全验证</title>"))) {
            responses[first] = bad
            val p = parser()
            p.resolve()
            val failure = assertThrows(MaterialReasonException::class.java) { fetch(p) }
            assertTrue(failure.pauseSite)
            assertEquals(first, requests.last().url.toString())
            assertFalse(temp.exists())
        }
    }

    @Test fun edgeIsFinalOnlyAndReceivesNoSession() {
        responses[share] = Reply(twoRoutes())
        responses[first] = Reply(status = 302, location = edge)
        responses[edge] = Reply(movie)
        val p = parser()
        p.resolve()
        fetch(p)
        assertNull(requests.last().getRequestProperty("Cookie"))
        assertEquals(edge, requests.last().url.toString())
        responses[edge] = Reply(status = 302, location = "https://v1.douyinvod.com/unexpected")
        responses[second] = Reply(movie)
        fetch(p)
        assertEquals(second, requests.last().url.toString())
        assertFalse(MaterialSite.permitted(URL(edge), MaterialSite.DY.mediaDomains))
        for (bad in listOf("http://a.jspcdn.cn/", "https://a.jspcdn.cn.fake.invalid/",
            "https://user@a.jspcdn.cn/", "https://a.jspcdn.cn:8443/", "https://jspcdn.cn/")) {
            assertFalse(MaterialVideoRoutes.delegatedVideo(URL(first), 302, URL(bad)))
        }
        assertFalse(MaterialVideoRoutes.delegatedVideo(URL(first), 301, URL(edge)))
        assertFalse(MaterialVideoRoutes.delegatedVideo(URL(work), 302, URL(edge)))
    }

    @Test fun optionalDetailIsMergedWithItsOwnRefererAndDuplicateRemoved() {
        responses[share] = Reply(twoRoutes())
        responses[work] = Reply(script("""{"bit_rate":[{"width":1920,"height":1080,"play_addr":{"url_list":["$second"]}}]}"""))
        responses[second] = Reply(movie)
        val p = parser(signedIn = true)
        p.resolve()
        assertEquals(listOf(second, first), p.candidates().map { it.url })
        fetch(p)
        assertEquals("https://www.douyin.com/", requests.last().getRequestProperty("Referer"))
    }

    @Test fun optionalDetailFailureKeepsShareButMismatchAndLoginStop() {
        responses[share] = Reply(twoRoutes())
        responses[work] = Reply(status = 502)
        val p = parser(signedIn = true)
        p.resolve()
        assertEquals(2, p.candidates().size)
        for (bad in listOf(Reply(status = 302, location = work.dropLast(1) + "8"),
            Reply("<title>请先登录</title>"), Reply(status = 429))) {
            responses[work] = bad
            assertThrows(MaterialReasonException::class.java) { parser(signedIn = true).resolve() }
        }
    }

    @Test fun noVideoOnShareCanUseVerifiedDetailOnlyWhenSignedIn() {
        responses[share] = Reply("<html>empty</html>")
        assertThrows(MaterialReasonException::class.java) { parser().resolve() }
        responses[work] = Reply(twoRoutes())
        val p = parser(signedIn = true)
        p.resolve()
        assertEquals(2, p.candidates().size)
    }

    @Test fun conflictingIdsStopBeforeNetworkAndShareTokensAreNotWorks() {
        assertThrows(MaterialReasonException::class.java) { parser("$work?modal_id=123456789012") }
        assertTrue(requests.isEmpty())
        val link = "https://www.instagram.com/share/reel/abc123456/"
        val target = "https://www.instagram.com/reel/realid123/"
        responses[link] = Reply(status = 302, location = target)
        responses[target] = Reply("""<script>{"shortcode":"realid123","video_url":"https://a.cdninstagram.com/original"}</script>""")
        val p = parser(link)
        assertEquals("", p.workKey)
        p.resolve()
        assertEquals("IG-realid123", p.workKey)
    }

    @Test fun kuaishouLongVideoMatchesForwardedIdAndKeepsRetryRoute() {
        val link = "https://v.kuaishou.com/AbcDefgh"
        val clean = "https://v.m.chenzhongtech.com/fw/long-video/3xabcdefghi1234"
        val target = "$clean?photoId=3xabcdefghi1234&shareToken=private"
        val video = "https://txmov2.a.kwimgs.com/original.mp4"
        responses[link] = Reply(status=302, location=target)
        fun state(id: String) = Reply("""<script>window.INIT_STATE = {"data":{"photoId":"5199968940397630138",
            "manifest":{"adaptationSet":[{"representation":[{"url":"https://a.kwaicdn.com/list.m3u8?test=1","height":720}]}]},
            "share_info":"userId=a&photoId=$id","photoType":"VIDEO","mainMvUrls":[{"url":"$video"}]}}</script>""")
        responses[target] = state("3xabcdefghi1234")
        val p = parser("$link 点击链接，打开快手直接观看")
        p.resolve()
        assertEquals("KS-3xabcdefghi1234", p.workKey)
        assertEquals(video, p.candidates().single().url)
        assertEquals(clean, p.publicDownloadLink())
        assertEquals(clean, p.browserLink)
        assertEquals(clean, MaterialWorkTable.cleanWorkUrl(org.json.JSONObject().put("url", target)))
        responses[target] = state("other123")
        assertThrows(MaterialReasonException::class.java) { parser(link).resolve() }
        assertThrows(MaterialReasonException::class.java) { parser("$clean?photoId=other123") }
    }

    @Test fun kuaishouRetainsDirectAlternativeAndExcludesOtherPhotos() {
        val link = "https://www.kuaishou.com/short-video/abc123"
        val variants = (1..6).joinToString(",") { """{"url":"https://a.kwaicdn.com/$it","width":640,"height":$it}""" }
        responses[link] = Reply("""<script>[{"photoId":"other123","photoUrl":"https://a.kwaicdn.com/wrong"},
            {"photoId":"abc123","manifest":{"adaptationSet":[{"representation":[$variants]}]},
            "photoUrl":"https://a.kwaicdn.com/direct"}]</script>""")
        val p = parser(link)
        p.resolve()
        assertEquals(listOf("6","5","4","3","direct"), p.candidates().map { it.url.substringAfterLast('/') })
    }

    @Test fun browserRequiresOwnerOrMatchingCanonicalAndDeclaredVideo() {
        val p = parser()
        val record = org.json.JSONObject().put("page", work).put("source", first)
        assertNull(p.confirmedVideo(record))
        assertNull(p.confirmedVideo(record.put("canonical", work)))
        assertEquals(first, p.confirmedVideo(record.put("declared", first)))
        assertNull(p.confirmedVideo(record.put("owner", "different")))
        assertEquals(first, p.confirmedVideo(record.put("owner", id)))
        assertNull(p.confirmedVideo(record.put("canonical", "https://www.douyin.com/video/12345678901")))
        assertNull(p.confirmedVideo(record.put("canonical", work).put("source", edge)))
        assertNull(p.confirmedVideo(record.put("source", "blob:https://www.douyin.com/1")))
        assertFalse(p.sameVideoPage(work.replace("www.", "other.")))
        assertFalse(p.sameVideoPage(work.replace("/video/", "/note/")))
        assertFalse(p.sameVideoPage("$work?modal_id=123456789012"))
    }

    @Test fun browserOnlyDownloadsTheConfirmedSource() {
        val p = parser(signedIn = true)
        val play = "https://aweme.snssdk.com/aweme/v1/play/?video_id=abcde123456"
        p.selectPlayer(play, null)
        assertEquals(listOf(play), p.candidates().map { it.url })
        responses[play] = Reply(status = 404)
        assertThrows(MaterialReasonException::class.java) { fetch(p) }
        assertEquals(listOf(play), requests.map { it.url.toString() })
    }

    @Test fun incompleteAlbumsWaitForAnEntireSnapshotAndNeverStitchAcrossScripts() {
        fun album(images: String) = """<script>{"aweme_id":"$id","image_count":2,"images":[$images]}</script>"""
        val a = """{"url_list":["https://a.douyinpic.com/a"]}"""
        val b = """{"originImage":{"urlList":["https://a.douyinpic.com/b"]}}"""
        val note = work.replace("/video/", "/note/")
        val slides = share.replace("/video/", "/slides/")
        responses[slides] = Reply(album(a) + album(b))
        assertThrows(MaterialReasonException::class.java) { parser(note).resolve() }
        responses[slides] = Reply(album(a) + album("$b,$a"))
        val p = parser(note)
        p.resolve()
        assertEquals(listOf("b","a"), p.slides.map { it.url.substringAfterLast('/') })
        assertNull(p.browserLink)
    }

    @Test fun atlasMirrorsAreNotSeparatePagesAndInvalidImagesCanRetry() {
        val link = "https://www.kuaishou.com/short-video/abc123"
        responses[link] = Reply("""<script>{"photoId":"abc123","photoType":"ATLAS","ext_params":{"atlas":{"list":["photo.jpg"],"cdn":["a.yximgs.com","b.yximgs.com"]}}}</script>""")
        val p = parser(link)
        p.resolve()
        val page = p.slides.single()
        assertEquals(2, page.mirrors.size)
        responses[page.mirrors.first()] = Reply("bad")
        responses[page.mirrors.last()] = Reply("good")
        val bytes = p.downloadSlide(page, temp, 100) {
            if (it.readText() != "good") throw MaterialInvalidMediaException("bad")
        }
        assertEquals(4L, bytes)
        assertEquals("good", temp.readText())
    }

    @Test fun mirrorTimeoutAndTruncatedStreamRetryButRateLimitStops() {
        val page = MaterialAlbum.Page(listOf("https://a.douyinpic.com/a", "https://b.douyinpic.com/b"), false)
        val p = parser()
        responses[page.mirrors.last()] = Reply("image")
        for (failure in listOf(Reply(status = -1), Reply(status = 503), Reply("TRUNCATED"))) {
            responses[page.url] = failure
            assertEquals(5L, p.downloadSlide(page, temp, 100) {})
        }
        responses[page.url] = Reply(status = 429)
        assertThrows(MaterialReasonException::class.java) { p.downloadSlide(page, temp, 100) {} }
        assertEquals(page.url, requests.last().url.toString())
    }

    private val reel = "https://www.instagram.com/reel/Example1/"
    private val embed = "https://i.instagram.com/api/v1/oembed/?url=https%3A%2F%2Fwww.instagram.com%2Fp%2FExample1%2F"
    private val info = "https://i.instagram.com/api/v1/media/123456789_123/info/"

    @Test fun instagramErrorPageResolvesViaPublicMetadataForTheSameReel() {
        responses[reel] = Reply("""<script>{"pageID":"httpErrorPage"}</script>""")
        responses[embed] = Reply("""{"media_id":"123456789_123","thumbnail_url":"https://a.cdninstagram.com/cover"}""")
        val clip = "https://a.cdninstagram.com/video"
        responses[info] = Reply("""{"items":[{"code":"Example1","pk":"123456789","media_type":2,
            "video_versions":[{"url":"$clip","width":720,"height":1280}]}]}""")
        responses[clip] = Reply(movie)
        val p = parser(reel)
        p.resolve()
        assertEquals(reel, p.browserLink)
        assertEquals(clip, p.candidates().single().url)
        fetch(p)
        assertEquals(movie, temp.readText())
        assertEquals(listOf(reel, embed, info, clip), requests.map { it.url.toString() })
        assertTrue(requests.drop(1).all { it.getRequestProperty("Cookie") == null })
    }

    @Test fun instagramNeverUsesForeignMediaOrMistakesPreviewForVideo() {
        responses[reel] = Reply("""<script>{"pageID":"httpErrorPage"}</script>""")
        responses[embed] = Reply("""{"media_id":"123456789_123"}""")
        for (bad in listOf(Reply("""{"items":[{"code":"Other1","video_url":"https://a.cdninstagram.com/wrong"}]}"""),
            Reply("""{"items":[{"code":"Example1","pk":98765,"video_url":"https://a.cdninstagram.com/wrong"}]}"""),
            Reply("""{"status":"fail","status_code":"200"}"""), Reply(status=401), Reply(status=429),
            Reply(status=302, location="https://example.org/other"))) {
            responses[info] = bad
            val p = parser(reel)
            val ex = assertThrows(MaterialReasonException::class.java) { p.resolve() }
            if (bad.status != 200) assertTrue(ex.pauseSite)
            assertTrue(p.candidates().isEmpty() && p.slides.isEmpty())
        }
    }

    @Test fun diagnosticsPreserveShareUrlAndSeparateFailureCauses() {
        val link = reel + "?avpt=abc123=="
        assertEquals(link, parser(link + "&sessionid=private&token=secret#fragment").diagnosticLink())
        assertEquals("网络异常", taskReason("连接超时，请稍后再试"))
        assertEquals("未解析到媒体", taskReason("页面未提供可下载的图片或视频，请检查平台登录状态和链接"))
        assertEquals("平台限流", taskReason("作品页请求失败 HTTP 429"))
        assertEquals("需登录或验证", taskReason("请先登录"))
    }

    @Test fun instagramMixedCarouselKeepsVideoAndChoosesLargestPhotoFirst() {
        val link = "https://www.instagram.com/p/test123/"
        responses[link] = Reply("""<script>{"shortcode":"test123","carousel_media_count":2,"carousel_media":[
            {"image_versions2":{"candidates":[{"width":10,"height":10,"url":"https://a.cdninstagram.com/small"},
            {"width":20,"height":20,"url":"https://a.cdninstagram.com/big"}]}},
            {"media_type":2,"video_url":"https://a.cdninstagram.com/video"}]}</script>""")
        val p = parser(link)
        p.resolve()
        assertEquals(listOf(false,true), p.slides.map { it.isVideo })
        assertTrue(p.slides.first().url.endsWith("/big"))
    }

    @Test fun mobileShareRoutesKeepTheFullNoteUrlAndPinRetries() {
        val short = "https://xhslink.com/o/test123"
        val key = "1234567890abcdef12345678"
        val full = "https://www.xiaohongshu.com/discovery/item/$key?xsec_token=test%2Btoken"
        responses[short] = Reply(status = 302, location = full)
        responses[full] = Reply("""<script>window.__SETUP_SERVER_STATE__={"LAUNCHER_SSR_STORE_PAGE_DATA":{"noteData":{"noteId":"$key","imageList":[{"url":"https://a.xhscdn.com/pic"}]}}}</script>""")
        val source = parser(short)
        source.resolve()
        assertEquals("https://a.xhscdn.com/pic", source.slides.single().url)
        assertTrue(requests.all { it.getRequestProperty("User-Agent") == PlatformSession.MOBILE_UA })
        assertFalse(source.diagnosticLink().contains("token"))
        assertEquals(short, source.xhsShare)
        val retry = parser(source.publicDownloadLink())
        retry.restoreXhsShare(short)
        responses[short] = Reply(status = 302, location = full.replace(key, "abcdef1234567890abcdef12"))
        assertTrue(assertThrows(MaterialReasonException::class.java) { retry.resolve() }.message!!.contains("不一致"))
        assertEquals(short, requests.last().url.toString())
    }

    @Test fun kuaishouSharedProfileUsesMobileThroughBothHops() {
        val short = "https://v.kuaishou.com/test123"
        val full = "https://c.kuaishou.com/fw/user/3xtestowner?shareToken=test"
        responses[short] = Reply(status = 302, location = full)
        responses[full] = Reply("<html></html>")
        val source = parser(short)
        source.resolve()
        assertTrue(source.isProfile)
        assertTrue(requests.all { it.getRequestProperty("User-Agent") == PlatformSession.MOBILE_UA })
        assertEquals(full, MaterialProfileScan(source).entryUrl(false))
    }

    @Test fun alternateXhsShareDomainsStillRequireTheSameNoteAndAllowedMedia() {
        val key = "1234567890abcdef12345678"
        val short = "https://xhslink.cn/o/test123"
        val page = "https://www.rednote.com/discovery/item/$key"
        responses[short] = Reply(status = 302, location = page)
        responses[page] = Reply("""<script>{"noteId":"$key","imageList":[{"url":"https://a.xhscdn.com/1"}]}</script>""")
        val p = parser(short)
        p.resolve()
        assertEquals("XHS-$key", p.workKey)
        assertEquals(short, p.xhsShare)
        assertEquals(1, p.slides.size)
        assertFalse(MaterialSite.permitted(URL(page), MaterialSite.XHS.loginDomains))
    }

    @Test fun xhsOnlyAcceptsItsOwnMediaAndPreservesOrderOfPictures() {
        val key = "66a1b2c3000000001e01a2b3"
        val link = "https://www.xiaohongshu.com/explore/$key"
        responses[link] = Reply("""<script>{"noteId":"$key","imageList":[{"urlDefault":"https://a.xhscdn.com/2"},{"url":"https://a.xhscdn.com/1"}]}</script>""")
        val p = parser(link)
        p.resolve()
        assertEquals(listOf("2","1"), p.slides.map { it.url.substringAfterLast('/') })
        assertTrue(p.candidates().isEmpty())
    }

    @Test fun xhsOriginDnsFailureUsesDeclaredVideoInsteadOfAbandoningTheNote() {
        val key = "1234567890abcdef12345678"
        val link = "https://www.xiaohongshu.com/discovery/item/$key"
        val direct = "https://sns-video-bd.xhscdn.com/path/video"
        val declared = "https://a.xhscdn.com/video"
        responses[link] = Reply("""<script>{"noteId":"$key","type":"video","video":{"consumer":{"originVideoKey":"path/video"},"media":{"stream":{"h264":[{"masterUrl":"$declared"}]}}}}</script>""")
        responses[direct] = Reply(status = -2)
        responses[declared] = Reply(movie)
        val p = parser(link)
        p.resolve()
        fetch(p)
        assertEquals(listOf(link, direct, declared), requests.map { it.url.toString() })
    }
    @Test fun oldKuaishouRowsTryOneVerifiedMobileEntryAndRetainIt() {
        val desktop = "https://www.kuaishou.com/short-video/abc123"
        val mobile = "https://v.m.chenzhongtech.com/fw/photo/abc123"
        responses[desktop] = Reply("<html>empty</html>")
        responses[mobile] = Reply("""<script>{"photoId":"abc123","photoUrl":"https://a.kwaicdn.com/video"}</script>""")
        val p = parser(desktop)
        p.resolve()
        assertEquals(listOf(desktop, mobile), requests.map { it.url.toString() })
        assertEquals("KS-abc123", p.workKey)
        assertEquals(mobile, p.publicDownloadLink())
        assertEquals(1, p.candidates().size)
        val row = org.json.JSONObject().put("url", "$mobile?shareToken=private")
        assertEquals(mobile, MaterialWorkTable.cleanWorkUrl(row))
        val legacy = org.json.JSONObject().put("url", desktop)
        assertEquals(mobile, MaterialWorkTable.importLink(legacy, row))
        assertEquals(mobile, MaterialWorkTable.importLink(row, legacy))
        val csv = java.io.ByteArrayOutputStream()
        MaterialWorkTable.writeCsv(listOf(row.put("id","abc123").put("site","快手")), csv)
        assertEquals(mobile, MaterialWorkTable.parseCsvText(csv.toString("UTF-8")).items["KS-abc123"]?.optString("url"))
        val zip = java.io.File.createTempFile("ks-roundtrip", ".zip")
        try {
            MaterialWorkTable.writeSharePackage(listOf(row), zip, asZip = true)
            val shared = zip.inputStream().use { MaterialWorkTable.readSharePackage(it) }
            assertEquals(mobile, shared.items["KS-abc123"]?.optString("url"))
            assertFalse(shared.items.toString().contains("shareToken"))
        } finally { zip.delete() }
        responses[mobile] = Reply(status = 302, location = "https://v.m.chenzhongtech.com/fw/photo/other123")
        assertThrows(MaterialReasonException::class.java) { parser(desktop).resolve() }
    }

    @Test fun mobileProbeIsBoundedAndStopsOnAccessFailure() {
        val link = "https://www.kuaishou.com/short-video/abc123"
        val mobile = "https://v.m.chenzhongtech.com/fw/photo/abc123"
        responses[link] = Reply(status = 403)
        assertThrows(MaterialReasonException::class.java) { parser(link).resolve() }
        assertEquals(1, requests.size)
        requests.clear()
        responses[link] = Reply("empty")
        responses[mobile] = Reply("empty")
        assertThrows(MaterialReasonException::class.java) { parser(link).resolve() }
        assertEquals(2, requests.size)
    }

    @Test fun bothQualitiesRankPortraitAndLandscapeAcrossPlatforms() {
        for (site in listOf(MaterialSite.KS, MaterialSite.DY, MaterialSite.IG, MaterialSite.XHS)) {
            val routes = MaterialVideoRoutes(site)
            fun add(path: String, w: Int, h: Int, rate: Int = 1) =
                routes.add(MaterialVideoRoutes.Candidate("https://a.kwaicdn.com/$path", "variant", w, h, rate, 0, ""))
            add("low", 960, 540)
            repeat(5) { add("mirror$it", 1080, 1920, it + 1) }
            assertEquals(540, routes.ranked(true).first().grade)
            add("normal", 1280, 720)
            assertEquals(720, routes.ranked(true).first().grade)
            assertEquals(1080, routes.ranked().first().grade)
            assertTrue(routes.ranked().any { it.grade == 720 })
        }
    }

    @Test fun repairRejectsWrongWorkBeforeAdmittingShortLink() {
        val shareLink = "https://v.kuaishou.com/abc/"
        val wrong = "https://v.m.chenzhongtech.com/fw/photo/other123"
        assertThrows(MaterialReasonException::class.java) { parser(wrong).resolveRepair("KS-abc123") }
        assertTrue(requests.isEmpty())
        responses[shareLink] = Reply(status = 302, location = wrong)
        responses[wrong] = Reply("""<script>{"photoId":"other123","photoUrl":"https://a.kwaicdn.com/wrong"}</script>""")
        val failure = assertThrows(MaterialReasonException::class.java) { parser(shareLink).resolveRepair("KS-abc123") }
        assertTrue(failure.message.orEmpty().contains("另一条作品"))
    }

    @Test fun laterScriptsContributeOnlyRenditionsOfTheSameWork() {
        val link = "https://www.kuaishou.com/short-video/abc123"
        responses[link] = Reply("""<script>{"photoId":"abc123","caption":"first","photoUrl":"https://a.kwaicdn.com/direct"}</script>
            <script>{"photoId":"other123","photoUrl":"https://a.kwaicdn.com/wrong"}</script>
            <script>{"photoId":"abc123","caption":"later","manifest":{"adaptationSet":[{"representation":[
            {"url":"https://a.kwaicdn.com/high","width":1080,"height":1920},
            {"url":"https://a.kwaicdn.com/normal","width":1280,"height":720}]}]}}</script>""")
        val p = parser(link)
        p.resolve()
        assertEquals("first", p.title)
        assertEquals(1080, p.candidates().first().grade)
        assertFalse(p.candidates().any { it.url.endsWith("wrong") })
        p.options = DownloadOptions(standard = true)
        assertEquals(720, p.candidates().first().grade)
    }
}
