// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IntakeTest {
    @Test fun sameSourceAndExportBoundary() {
        val parsed=MaterialWorkTable.parseCsvText("平台,作品编号,来源批次,命中关键词,recommended,score\n"+
            "抖音,7340000000000000001,spring,travel,true,98\n"+
            "抖音,7340000000000000001,winter,food,false,50\n"+
            "抖音,7340000000000000002,bad,invalid,false,105")
        assertEquals(1,parsed.items.size)
        assertEquals(1,parsed.rejected)
        assertEquals(1,parsed.duplicates)
        val p=JSONObject()
        for(s in parsed.origins.values.single()) Origins.attach(p,s)
        assertEquals(2,Origins.read(p).size)
        assertTrue(Origins.accepts(p,listOf("批次=spring","关键词=travel","推荐=是")))
        assertFalse(Origins.accepts(p,listOf("关键词=food","推荐=是")))
        assertFalse(parsed.items.values.single().toString().contains("spring"))
    }
    @Test fun batchWithoutNetwork() {
        val b=Intake()
        val link="https://www.douyin.com/video/7340000000000000001"
        b.collect("$link $link https://v.douyin.com/Test_Ab1234/","春季","美食","hot")
        assertEquals(2,b.links.size)
        assertEquals("春季",b.origin.getString("batch"))
    }
    @Test fun sourceFileIdentity() {
        val p=JSONObject()
        val s=Origins.manual("a","b").put("file","first")
        repeat(2){Origins.attach(p,s)}
        Origins.attach(p,s.put("file","other"))
        assertEquals(2,Origins.read(p).size)
    }
}
