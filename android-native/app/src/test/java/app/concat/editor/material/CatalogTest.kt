// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    private val row = JSONObject().put("title","上海").put("likes","500").put("duration",12000)
        .put("width",480).put("height",320).put("url","https://www.kuaishou.com/short-video/abcdef")
        .put("profile","https://www.kuaishou.com/profile/demo?token=privateSession")
    private val m = MaterialItem("KS-abcdef", MaterialSite.KS, "abcdef",row,null, emptyList(),
        null,null,null,false,true,"城市漫步",JSONObject().put("note","地铁口").put("label","旅行"))

    @Test fun filters() {
        assertTrue(m.matchesCatalog("学习稿","旅行 -广告 点赞>=500 时长<13 横屏 地铁口"))
        assertTrue(m.matchesCatalog("全部","本地收藏 有笔记 播放=? 分辨率=320"))
        assertFalse(m.matchesCatalog("全部","点赞>500"))
        assertFalse(m.matchesCatalog("全部","-上海"))
        assertFalse(m.matchesCatalog("全部","ai"))
        assertTrue(m.matchesCatalog("全部","demo"))
    }

    @Test fun creator() {
        row.put("author","同名")
        assertEquals(m.creatorKey,m.copy(row=JSONObject(row.toString()).put("profile","https://www.kuaishou.com/profile/demo/")).creatorKey)
        assertFalse(m.copy(row=JSONObject().put("author","同名")).hasKnownCreator)
    }

    @Test fun downloadedAlbumUsesRealExtensionsInPrivatePackage() {
        val file = java.io.File.createTempFile("download-p1-", ".img")
        try {
            val album = m.copy(albumFiles = listOf(file), downloaded = true)
            for ((ext, signature) in listOf(
                "jpg" to byteArrayOf(-1, -40, -1, -32),
                "png" to byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10),
                "webp" to "RIFF1234WEBP".toByteArray(),
            )) {
                file.writeBytes(signature.copyOf(32))
                val output = ByteArrayOutputStream()
                PersonalPackage.write(listOf(album), output)
                val data = java.io.DataInputStream(output.toByteArray().inputStream())
                data.skipBytes(6)
                val rowBytes = ByteArray(data.readInt())
                data.readFully(rowBytes)
                assertEquals(ext, JSONObject(String(rowBytes)).getJSONArray("parts").getJSONObject(0).getString("ext"))
            }
            file.writeBytes(ByteArray(32))
            assertTrue(runCatching { PersonalPackage.write(listOf(album), ByteArrayOutputStream()) }.isFailure)
        } finally { file.delete() }
    }

    @Test fun privatePackage() {
        row.put("audioPath","private-local-path").put("cookie","sensitive")
        val stream=ByteArrayOutputStream()
        PersonalPackage.write(listOf(m), stream)
        val content=stream.toString("UTF-8")
        assertTrue(content.contains("城市漫步") && content.contains("地铁口"))
        assertFalse(content.contains("privateSession") || content.contains("sensitive") || content.contains("private-local-path"))
    }
}
