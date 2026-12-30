// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskLedgerTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun scopedPauseRestartAndRetryKeepTheOriginalOrder() {
        lateinit var queue: MaterialDownloads
        var log = TaskLedger()
        fun create() = MaterialDownloads({ temp.root }) { edit ->
            log = log.edited(queue.jobs.value,edit)
        }
        queue = create()
        val inputs = listOf("https://www.douyin.com/video/7312345678901234567",
            "https://www.instagram.com/p/BkcutDemo1/").mapIndexed { i,url ->
            DownloadRequest(MaterialSourceParser(url),position = 8+i)
        }
        val (first,other) = queue.admit(DownloadKind.PROFILE,inputs)
        queue.pause(setOf(first.group), ids = setOf(other.id))
        assertNull(queue.begin(other.id))
        assertNotNull(queue.begin(first.id))
        val saved = queue.jobs.value.values.map { DownloadJob.decode(it.encode()) }
        queue = create()
        queue.restore(saved)
        assertEquals(DownloadPhase.INTERRUPTED,queue.jobs.value[first.id]?.phase)
        fun retry(job:DownloadJob) = queue.admit(DownloadKind.PROFILE,listOf(
            DownloadRequest(MaterialSourceParser(job.link),previousId=job.id)))
        val second = retry(first).single()
        assertTrue(retry(first).isEmpty())
        queue.begin(second.id)
        queue.failed(second.id,"无法连接 https://example.invalid?cookie=PRIVATE")
        val third = retry(second).single()
        assertNotEquals(first.group,third.group)
        assertEquals(first.batch,third.batch)
        assertEquals(first.trace,third.trace)
        assertEquals(8,third.position)
        queue.begin(third.id)
        queue.complete(third.id,third.key)
        assertEquals(DownloadPhase.PAUSED,queue.jobs.value[other.id]?.phase)
        val restored = TaskLedger.decode(log.encode())
        assertEquals(TaskEvent.DONE,restored.receipts.first().event)
        assertEquals(3,restored.receipts.first().attempt)
        assertTrue(restored.export().contains("网络异常"))
        assertFalse(Regex("cookie|PRIVATE|https|7312345678").containsMatchIn(restored.export()))
    }
    @Test fun importSummaryAndScanReasonsSurviveRestart() {
        val counts = ImportCounts(0,2,1,0,0)
        val scan = TaskRecord("batch","scan","DY",50,0,TaskEvent.PROBE,taskReason("本批已收录 50 条候选"))
        val log = TaskLedger().append(listOf(scan,scan.copy(event=TaskEvent.CAPTURE,reason="离线导入",counts=counts)))
        val restored = TaskLedger.decode(log.encode())
        assertEquals(counts,restored.receipts.first().counts)
        assertEquals("达到上限",restored.receipts.last().reason)
    }

    @Test fun retainedReceiptsAreIndependentFromProgressAndRecentEvents() {
        val row = TaskRecord("=PRIVATE","PRIVATE","DY",10,2,TaskEvent.CAPTURE,"PRIVATE")
        val log = TaskLedger().append(List(65) { row }).append(List(1010) { row.copy(event=TaskEvent.QUEUED) })
        val copy = TaskLedger.decode(log.encode())
        assertEquals(50,copy.receipts.size)
        assertEquals(1000,copy.events.size)
        assertFalse(copy.export().contains("PRIVATE"))
    }
}
