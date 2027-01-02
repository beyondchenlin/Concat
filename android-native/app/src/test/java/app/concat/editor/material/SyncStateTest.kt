// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material
import org.json.JSONObject
import app.concat.editor.generation.withoutCursor
import org.junit.Assert.*
import org.junit.Test
class SyncStateTest {
 @Test fun restoringAnArchiveInvalidatesInflightPullsAndPreservesThePublicRevision(){
    val peer=JSONObject()
    val base=peer.child("bases").child("DY-1").put("baseRev",42)
        .put("label","desktop").put("origins","[{}]")
        .put("baseDraftSha","draft".syncDigest()).put("baseNoteSha","note".syncDigest())
    val snapshot=JSONObject(peer.toString())
    peer.resetArchivedBase("DY-2")
    peer.requireCurrentBases(snapshot)
    peer.resetArchivedBase("DY-1")
    assertThrows(IllegalStateException::class.java){peer.requireCurrentBases(snapshot)}
    assertEquals(42,base.getInt("baseRev"))
    assertEquals(1,base.length())
    peer.requireCurrentBases(JSONObject(peer.toString()))
    assertEquals("draft" to false,mergeText("","draft",base.optString("baseDraftSha","".syncDigest())))
 }
 @Test fun clockBoundsAndUtf16(){
    val c=HybridClock.read(JSONObject().put("physicalMs",Long.MAX_VALUE),1)
    assertEquals(300001L,c.physicalMs)
    assertTrue(c.next(1,"a")>c)
    assertTrue(c.copy(nodeId="b")>c.copy(nodeId="a"))
    assertEquals("甲", "甲😀乙".limitUnits(2))
 }
 @Test fun twoPhonesAndHeartbeat(){
    val hash="base".syncDigest()
    assertTrue(hash.matches(hashPattern))
    assertEquals("remote" to false,mergeText("base","remote",hash))
    assertEquals("local" to false,mergeText("local","base",hash))
    assertTrue(mergeText("local","remote",hash).second)
    assertEquals(JSONObject().put("materialSync",JSONObject()).toString(),JSONObject().put("materialSync",JSONObject().put("cursor",32)).withoutCursor().toString())
    assertFalse(workKey.matches("DY-url:x"))
 }
 @Test fun localRenditionSizesCannotBeReplacedByPublicMetadata(){
    val site=MaterialSite.fromCode("DY")!!
    val local=JSONObject().put("bytes","1080").put("albumSizes","1080")
    val remote=JSONObject().put("bytes","720").put("albumSizes","720").put("title","sample").syncPublic(site)
    for(k in remote.keys())local.put(k,remote.get(k))
    assertEquals("1080",local.getString("bytes"))
    assertEquals("1080",local.getString("albumSizes"))
    assertEquals("sample",local.getString("title"))
 }
 @Test fun missingPreviewDoesNotBlockFollowingFrames(){
    val a="a".syncDigest()
    val b="b".syncDigest()
    val frame=byteArrayOf(0,0,0,0)+a.toByteArray()+byteArrayOf(1,0,0,0)+b.toByteArray()+byteArrayOf(7)
    var seen=0
    readPreviewFrames(frame.inputStream(),listOf(a,b)){hash,input,n->
        assertEquals(b,hash);assertEquals(1L,n);assertEquals(7,input.read());seen++
    }
    assertEquals(1,seen)
    assertThrows(IllegalArgumentException::class.java){readPreviewFrames(frame.inputStream(),listOf(b,a)){_,_,_->}}
 }
 @Test fun expiredCursorRetainsSameLibraryMergeBase(){
    val peer=JSONObject().put("libraryId","a")
    val base=peer.child("bases").child("DY-1")
    base.put("baseDraftSha","old".syncDigest()).put("baseNoteSha","old note".syncDigest())
    peer.beginFullPull("a")
    val retained=peer.child("bases").child("DY-1")
    assertEquals("new" to false,mergeText("old","new",retained.getString("baseDraftSha")))
    assertEquals("old note".syncDigest(),retained.getString("baseNoteSha"))
    peer.beginFullPull("b")
    assertEquals(0,peer.child("bases").length())
 }
 @Test fun streamingBounds(){
    val bytes=ByteArray(CHUNK+1){(it%17).toByte()}
    val input=bytes.inputStream()
    assertTrue(input.copyExact(null,CHUNK.toLong()).matches(hashPattern))
    assertEquals(1,input.available())
    assertThrows(java.io.EOFException::class.java){input.copyExact(null,2)}
 }
 @Test fun handoffRejectsLocalPathsAndTokens(){
    assertFalse(safeProject(JSONObject().put("path","C:\\Users\\A")))
    assertFalse(safeProject(JSONObject().put("cookie","secret")))
    assertFalse(safeProject(JSONObject().put("path","/storage/emulated/0/test")))
    assertTrue(safeProject(JSONObject().put("media",JSONObject().put("m1",JSONObject().put("path","m1")))))
 }
 @Test fun hundredMixedPagesAndCapacity(){
    val pages=List(100){JSONObject().put("bytes",4000000).put("index",it).put("ext",if(it%2==0)"jpg" else "mp4").put("sha256",it.toString().syncDigest())}
    verifyPages(pages)
    assertThrows(IllegalArgumentException::class.java){verifyPages(pages+pages[0])}
    pages[0].put("bytes",49*1024*1024)
    assertThrows(IllegalArgumentException::class.java){verifyPages(pages)}
    pages[0].put("bytes",4000000)
    pages[1].put("bytes",WORK)
    assertThrows(IllegalArgumentException::class.java){verifyPages(pages)}
 }
}
