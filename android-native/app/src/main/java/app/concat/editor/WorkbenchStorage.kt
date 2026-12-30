// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor

import android.content.Context
import android.content.SharedPreferences
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.TaskLedger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Each group stays in app-private SharedPreferences. Never edit legacy or snapshot groups.
 * The single control record is published last, before any repository can start recovery.
 */
internal object WorkbenchStorage {
    private val groups = listOf(
        "bkcut-material-index", "bkcut-material-study", "bkcut-material-favorites",
        "quick-projects", "bkcut-copy-library", "bkcut-bgm-library",
    )
    private const val CONTROL = "bkcut-workbench-format"
    private const val STAMP = "__bkcut_workbench_format__"
    private const val VERSION = 1
    private val ready = mapOf("schema" to VERSION, "minimum_writer" to VERSION, "state" to "ready")
    private val copying = ready + ("state" to "copying")

    private fun live(name: String) = "bkcut-v1-$name"
    private fun backup(name: String) = "bkcut-snapshot-v0-$name"

    fun open(context: Context): Map<String, SharedPreferences> {
        fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        prepare({ prefs(it).all }) { name, values ->
            val editor = prefs(name).edit()
            for ((key, value) in values) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
                    else -> error("Unsupported preference type")
                }
            }
            check(editor.commit()) { "Workbench storage write failed" }
        }
        return groups.associateWith { prefs(live(it)) }
    }

    // Check formats before repository constructors can silently skip damaged rows and save defaults.
    private fun validate(group: String, values: Map<String, *>) {
        fun rows(name: String, required: String? = null) {
            if (name !in values) return
            val list = JSONArray(values[name] as String)
            repeat(list.length()) { i ->
                val row = list.getJSONObject(i)
                if (required != null) check(row.getString(required).isNotBlank())
            }
        }
        when (group) {
            "bkcut-material-index" -> for ((key, value) in values) {
                when {
                    key == TaskLedger.KEY -> TaskLedger.decode(value as String)
                    key.startsWith("materialTaskEvents.") -> error("Unsupported task format")
                    key.startsWith("download:") -> check(key == "download:" + DownloadJob.decode(value as String).id)
                    key.startsWith("work:") || key.startsWith("item:") || key.startsWith("personal:") -> JSONObject(value as String)
                    key == "cleanup" -> check(value is Set<*> && value.all { it is String })
                }
            }
            "bkcut-material-study" -> check(values.all { (k, v) -> k == STAMP || v is String })
            "bkcut-material-favorites" -> check(values.all { (k, v) -> k == STAMP || v is Boolean })
            "quick-projects" -> rows("list", "path")
            "bkcut-copy-library" -> {
                rows("packs")
                rows("qc_profiles")
            }
            "bkcut-bgm-library" -> rows("tracks", "path")
        }
    }

    internal fun prepare(
        read: (String) -> Map<String, *>,
        write: (String, Map<String, *>) -> Unit,
    ) {
        val control = read(CONTROL)
        if (control == ready) {
            // A missing group after activation must not silently resurrect an older copy.
            for (group in groups) {
                val values = read(live(group))
                check(values[STAMP] == VERSION)
                validate(group, values)
            }
            return
        }
        check(control.isEmpty() || control == copying)
        // Check the entire source and any interrupted copies before the first write.
        // A malformed last group must not freeze snapshots of the earlier groups.
        val source = groups.associateWith { group ->
            val legacy = read(group).toMap()
            check(STAMP !in legacy)
            validate(group, legacy)
            for (name in listOf(backup(group), live(group))) {
                val existing = read(name)
                check(existing.isEmpty() || (control == copying && existing == legacy + (STAMP to VERSION)))
            }
            legacy
        }
        if (control.isEmpty()) {
            write(CONTROL, copying)
            check(read(CONTROL) == copying)
        }
        for ((group, legacy) in source) {
            val expected = legacy + (STAMP to VERSION)
            for (name in listOf(backup(group), live(group))) {
                if (read(name).isEmpty()) write(name, expected)
                check(read(name) == expected)
            }
        }
        check(source.all { (group, legacy) -> read(group) == legacy })
        write(CONTROL, ready)
        check(read(CONTROL) == ready)
    }
}
