// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ui.editor.CopyBook
import app.concat.editor.ui.editor.CopyEntry
import app.concat.editor.generation.Nearby
import app.concat.editor.generation.withSyncService
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudConnectionTest {
    @Test fun uncertainPairReplyPreservesThePendingDevice() {
        for (status in listOf(200, 408, 500, 502, 503, 504)) assertFalse(pairingRejected(status))
        for (status in listOf(400, 403, 410, 429)) assertTrue(pairingRejected(status))
    }

    @Test fun offlineAndMovedLanServicesLeaveNoStaleAddress() {
        val old = Nearby("home", "192.168.1.10:17423")
        val next = Nearby("home", "192.168.1.11:17423")
        val found = emptyMap<String,String>().withSyncService(old).withSyncService(next)
        assertEquals(mapOf("home" to next.host), found)
        assertTrue(found.withSyncService(Nearby("home", "")).isEmpty())
        assertTrue(found.withSyncService(Nearby("home", "192.168.1.11:17421")).isEmpty())
    }

    @Test fun batchCopiesExcludeAutomaticHistoryAndHiddenRows() {
        val saved = CopyEntry("AI", "手动保存")
        val hidden = CopyEntry("手写", "隐藏")
        val book = CopyBook(rows = listOf(saved, hidden, CopyEntry("AI","候选","ai:3:1"),
            CopyEntry("版本 2","历史","v:2"), CopyEntry("素材","外部")), hidden = setOf(hidden.key))
        assertEquals(listOf(saved), book.privateDrafts(includeHistory = false))
        assertEquals(3, book.privateDrafts().size)
    }

    @Test fun onlyExplicitlySavedOrEditedHistoryBecomesAPrivateDraft() {
        val ai = CopyEntry("AI", "🎬𠮷", "ai:3:1", "一组", 2)
        val version = CopyEntry("版本 1", "初稿", "v:1")
        val book = CopyBook(listOf(ai, version), mapOf("一组" to 2))
        assertTrue(book.privateDrafts(false).isEmpty())
        val saved = book.saveExplicitly(ai).merge(listOf(ai), history = true)
        assertEquals(listOf(ai.copy(ref = "")), saved.privateDrafts(false))
        val edited = book.put(version.copy(text = "修改稿"), version)
        assertEquals(listOf("修改稿"), edited.privateDrafts(false).map { it.text })
    }

    @Test fun lostOriginalCanBeRestoredButPartialAlbumIsProtected() {
        val file = java.io.File.createTempFile("bkcut-test", ".jpg")
        try {
            val row = JSONObject().put("album",org.json.JSONArray().put("missing.jpg")
                .put(JSONObject().put("file",file.name)))
            assertTrue(row.hasOriginalOnDisk(file.parentFile!!))
            assertTrue(JSONObject().put("file",file.name).hasOriginalOnDisk(file.parentFile!!))
            assertTrue(file.delete())
            assertFalse(row.hasOriginalOnDisk(file.parentFile!!))
        } finally { file.delete() }
    }
    @Test fun fullSelectionRequiresMaterialsForOriginals() {
        assertEquals("full:pcbmo:both",fullKey("ombpc".toSet(),"both"))
        assertEquals("full:p:download",fullKey(setOf('p','o'),"download"))
        assertTrue(runCatching { fullKey(setOf('o'),"upload") }.isFailure)
        assertTrue(runCatching { fullKey(setOf('p'),"auto") }.isFailure)
    }

    @Test fun lanRelayRequiresDedicatedPortAndPinnedPrivateHost() {
        val invite=JSONObject().put("version",1).put("kind","bkcut-lan-sync")
            .put("gateway","https://192.168.3.10:17423").put("code","a".repeat(22)).put("pin","C".repeat(64))
        assertEquals("C".repeat(64),CloudInvite.parse(invite.toString()).pin)
        for (bad in listOf("https://192.168.3.10:17421","https://8.8.8.8:17423","https://example.org:17423")) {
            invite.put("gateway",bad)
            assertTrue(runCatching { CloudInvite.parse(invite.toString()) }.isFailure)
        }
    }
    @Test fun audioResumesOnlyCompleteChunks() {
        val block = 4L * 1024 * 1024
        assertEquals(block, resumableAudioOffset(block + 14, block * 2))
        assertEquals(0L, resumableAudioOffset(block + 14, block))
        assertEquals(23L, resumableAudioOffset(23, 23))
    }
    @Test fun lanCodeIsPrivatePinnedAndDifferentFromAnOwnerInvite() {
        val qr = JSONObject().put("kind","bkcut-lan-pair").put("version",1)
            .put("address","192.168.1.20:17421").put("pin","A".repeat(64))
        fun scan() = app.concat.editor.generation.LanInvite.parse(qr.toString())
        assertEquals("192.168.1.20:17421",scan().address)
        assertTrue(runCatching { app.concat.editor.generation.LanInvite.parse(qr.toString()+"{}") }.isFailure)
        assertTrue(runCatching { CloudInvite.parse(qr.toString()) }.isFailure)
        qr.put("address","8.8.8.8:17421")
        assertTrue(runCatching { scan() }.isFailure)
        qr.put("address","10.0.0.1:17421").put("pin","")
        assertTrue(runCatching { scan() }.isFailure)
    }

    @Test fun scanRequiresExactPurposeCodeAndHttpsOrigin() {
        val obj = JSONObject().put("kind","bkcut-project-pair").put("version",1)
            .put("code","A".repeat(22)).put("gateway","https://host.example:443")
        assertEquals("https://host.example:443",CloudInvite.parse(obj.toString()).origin)
        assertTrue(runCatching { CloudInvite.parse(obj.toString()+"{}") }.isFailure)
        for (url in listOf("http://host", "https://user@host", "https://host:0","https://host:65536",
            "https://host/path","https://host/?query=1","https://host#test","https://host/")) {
            obj.put("gateway",url)
            assertTrue(runCatching { CloudInvite.parse(obj.toString()) }.isFailure)
        }
        obj.put("gateway","https://host").put("kind","other-app")
        assertTrue(runCatching { CloudInvite.parse(obj.toString()) }.isFailure)
        obj.put("kind","bkcut-project-pair").put("token","x")
        assertTrue(runCatching { CloudInvite.parse(obj.toString()) }.isFailure)
    }

    @Test fun directionRequiresAnExplicitCapability() {
        val row = JSONObject().put("key","id").put("canDownload",true)
        assertEquals("download:id",cloudKey(row,false))
        assertTrue(runCatching { cloudKey(row,true) }.isFailure)
        assertEquals("upload:id",cloudKey(row.put("canUpload",true),true))
    }

    @Test fun importingCopiesKeepsEpisodesAndNeverOverwrites() {
        val input = JSONObject().put("text","第一稿").put("group","视频").put("episode",3)
        val book = CopyBook().importCloudCopy(input)
        assertEquals(3,book.rows.single().episode)
        assertEquals(book,book.importCloudCopy(input))
        assertTrue(runCatching {book.importCloudCopy(input.put("group","另一个分组"))}.isFailure)
        assertTrue(runCatching {book.importCloudCopy(input.put("group","视频").put("text","不同的稿"))}.isFailure)
        assertEquals("第一稿",book.rows.single().text)
    }

    @Test fun indexedBgmMustStillMatchTheActualFile() {
        val file = java.io.File.createTempFile("bkcut-test", ".mp3")
        try {
            val track = app.concat.editor.quickcut.BgmTrack("cloud-test", "music", file.absolutePath)
            val meta = JSONObject().put("size", 3L)
                .put("sha", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            assertFalse(track.matchesCloudAudio(meta))
            file.writeText("abc")
            assertTrue(track.matchesCloudAudio(meta))
            meta.put("name",track.name).put("favorite",false).put("volume",track.defaultVolume)
                .put("fade",track.fadeOutSec).put("ext","mp3")
            assertTrue(track.copy(id="local-uuid").sameCloudTrack(meta))
            assertFalse(track.copy(favorite=true).sameCloudTrack(meta))
            assertFalse(track.copy(defaultVolume=1.0).sameCloudTrack(meta))
            file.writeText("xyz")
            assertFalse(track.matchesCloudAudio(meta))
            file.delete()
            assertFalse(track.matchesCloudAudio(meta))
        } finally { file.delete() }
    }
}
