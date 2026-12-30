// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor

import org.junit.Assert.*
import org.junit.Test

class WorkbenchStorageTest {
    private val control = "bkcut-workbench-format"
    private val index = "bkcut-material-index"
    private val sample = mapOf(
        index to mapOf("queue:DY-1" to "held", "cleanup" to setOf("protected"), "item:DY-1" to """{"album":["1.jpg","2.jpg"]}"""),
        "bkcut-material-study" to mapOf("DY-1" to "校对"),
        "bkcut-material-favorites" to mapOf("DY-1" to true),
        "quick-projects" to mapOf("list" to """[{"path":"project","pin":true}]"""),
        "bkcut-copy-library" to mapOf("last_width" to 1080, "last_beat_sync" to true),
        "bkcut-bgm-library" to mapOf("tracks" to "[]"),
    )
    private val db = sample.toMutableMap<String, Map<String, *>>()
    private fun migrate(failAt: Int = -1) {
        var writes = 0
        WorkbenchStorage.prepare({ db[it].orEmpty() }) { name, data ->
            check(++writes != failAt)
            db[name] = data
        }
    }

    @Test fun interruptedCutoverResumesWithoutOverwritingBackups() {
        for (step in 1..14) {
            db.clear()
            db.putAll(sample)
            assertThrows(IllegalStateException::class.java) { migrate(step) }
            assertNotEquals("ready", db[control]?.get("state"))
            migrate()
            assertEquals("ready", db[control]?.get("state"))
            for ((name, values) in sample) {
                assertEquals(values, db[name])
                assertEquals(values, db["bkcut-v1-$name"]!! - "__bkcut_workbench_format__")
                assertEquals(values, db["bkcut-snapshot-v0-$name"]!! - "__bkcut_workbench_format__")
            }
        }
    }

    @Test fun oldWriterCannotReplaceLiveOrSnapshot() {
        migrate()
        db[index] = emptyMap<String, Any>()
        db["bkcut-v1-$index"] = db.getValue("bkcut-v1-$index") + ("new" to "keep")
        val after = db.toMap()
        migrate(failAt = 1)
        assertEquals(after, db)
    }

    @Test fun incompatibleOrIncompleteActivationBlocksAllWrites() {
        migrate()
        val valid = db.toMap()
        for (name in listOf(control, "bkcut-v1-$index")) {
            for (bad in listOf(emptyMap<String, Any>(), mapOf("schema" to 2), mapOf("__bkcut_workbench_format__" to 2))) {
                db[name] = bad
                val before = db.toMap()
                assertThrows(IllegalStateException::class.java) { migrate() }
                assertEquals(before, db)
                db.putAll(valid)
            }
        }
    }

    @Test fun unreadableTasksAndQuickProjectsAreNeverActivated() {
        for ((name, values) in listOf(
            index to mapOf("materialTaskEvents.v2" to "[]"),
            index to mapOf("materialTaskEvents.v1" to "{"),
            index to mapOf("download:broken" to "{}"),
            "quick-projects" to mapOf("list" to "[{}]"),
        )) {
            db.clear()
            db.putAll(sample)
            db[name] = values
            val before = db.toMap()
            assertThrows(Exception::class.java) { migrate() }
            assertEquals(before, db)
        }
    }

    @Test fun malformedFinalGroupCanBeRepairedBeforeAnySnapshotIsTaken() {
        db["bkcut-bgm-library"] = mapOf("tracks" to "[{}]")
        val before = db.toMap()
        assertThrows(Exception::class.java) { migrate() }
        assertEquals(before, db)
        db["bkcut-bgm-library"] = sample.getValue("bkcut-bgm-library")
        db[index] = mapOf("queue:DY-2" to "held")
        migrate()
        assertEquals("held", db["bkcut-snapshot-v0-$index"]!!["queue:DY-2"])
    }

    @Test fun legacyMutationBeforeActivationDoesNotPublishMixedData() {
        assertThrows(IllegalStateException::class.java) {
            WorkbenchStorage.prepare({ db[it].orEmpty() }) { name, data ->
                db[name] = data
                if (name == "bkcut-v1-bkcut-bgm-library") db[index] = mapOf("new" to true)
            }
        }
        assertEquals("copying", db[control]?.get("state"))
        val before = db.toMap()
        assertThrows(IllegalStateException::class.java) { migrate() }
        assertEquals(before, db)
    }

    @Test fun changedLegacyDuringRetryRequiresRecovery() {
        assertThrows(IllegalStateException::class.java) { migrate(3) }
        db[index] = mapOf("changed" to true)
        val before = db.toMap()
        assertThrows(IllegalStateException::class.java) { migrate() }
        assertEquals(before, db)
    }
}
