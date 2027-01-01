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
        val opened = groups.associateWith { prefs(live(it)) }
        app.concat.editor.material.ImportJournal.finish(
            opened.getValue("bkcut-material-index"),
            opened.getValue("bkcut-material-study"),
            opened.getValue("bkcut-material-favorites"),
        )
        return opened
    }

    // Check formats before repository constructors can silently skip damaged rows and save defaults.
    private fun validate(group: String, values: Map<String, *>) {
        fun rows(name: String, fields: String) {
            if (name !in values) return
            val allowed = fields.split(' ').toSet()
            val seen = HashSet<String>()
            val list = JSONArray(values[name] as String)
            repeat(list.length()) { i ->
                val row = list.getJSONObject(i)
                // These lists are rewritten as a whole. Never activate a row
                // whose contents the current writer would silently discard.
                row.keys().forEach { key ->
                    check(key in allowed)
                    val field = row.get(key)
                    check(when (key) {
                        "pin", "fav", "pinned", "favorite", "shadow", "plateEnabled", "beatSync" -> field is Boolean
                        "width", "height", "canvasWidth", "canvasHeight", "sortOrder" -> field is Int
                        "rateNum", "rateDen", "openedAt", "createdAt", "durationMs" -> field is Int || field is Long
                        "fontSize", "lineHeight", "letterSpacing", "strokeWidth", "offsetX", "offsetY",
                        "defaultVolume", "fadeOutSec" -> field is Number && field.toDouble().isFinite()
                        "lines" -> field is JSONArray && field.length() > 0 &&
                            (0 until field.length()).all { j -> (field.get(j) as? String)?.isNotBlank() == true }
                        "wrapMode" -> field is String && field in setOf("AUTO", "PUNCTUATION", "FIXED", "MANUAL")
                        else -> field is String
                    })
                }
                val key = if (name == "list") "path" else "id"
                val id = row.optString(key)
                check(id.isNotBlank() && seen.add(id))
                when (name) {
                    "packs" -> check(row.has("lines") && row.has("name"))
                    "qc_profiles" -> check(row.optString("name").isNotBlank())
                    "tracks" -> check(row.optString("path").isNotBlank())
                }
            }
        }

        fun fields(vararg types: Pair<String, Class<*>>) {
            for ((keys, type) in types) {
                for (key in keys.split(' ')) {
                    if (key in values) check(type.isInstance(values[key]))
                }
            }
        }
        when (group) {
            "bkcut-material-index" -> for ((key, value) in values) {
                when {
                    key == TaskLedger.KEY -> TaskLedger.decode(value as String)
                    key.startsWith("materialTaskEvents.") -> error("Unsupported task format")
                    key.startsWith("queue:") -> check(value is String)
                    key.startsWith("download:") -> check(key == "download:" + DownloadJob.decode(value as String).id)
                    key.startsWith("work:") || key.startsWith("item:") || key.startsWith("personal:") -> JSONObject(value as String)
                    key == "cleanup" -> check(value is Set<*> && value.all { it is String })
                }
            }
            "bkcut-material-study" -> check(values.all { (k, v) -> k == STAMP || v is String })
            "bkcut-material-favorites" -> check(values.all { (k, v) -> k == STAMP || v is Boolean })
            "quick-projects" -> {
                fields("pending pending-seven" to String::class.java,
                    "initialized initialized-seven short-names-v1" to Boolean::class.javaObjectType)
                rows("list", "path name width height rateNum rateDen openedAt pin fav sampleId")
            }
            "bkcut-copy-library" -> {
                fields("last_width last_height" to Int::class.javaObjectType,
                    "last_preset last_aspect last_bgm_path" to String::class.java,
                    "last_beat_sync" to Boolean::class.javaObjectType)
                if ("fav_presets" in values) {
                    val presets = values["fav_presets"]
                    check(presets is Set<*> && presets.all { it is String })
                }
                rows("packs", "id name createdAt pinned favorite sortOrder lines")
                rows("qc_profiles", "id name aspectLabel canvasWidth canvasHeight presetId fontSize lineHeight " +
                    "letterSpacing align strokeWidth shadow plateEnabled wrapMode offsetX offsetY bgmPath beatSync pinned createdAt")
            }
            "bkcut-bgm-library" -> rows("tracks",
                "id name path durationMs sourceLabel pinned favorite sortOrder createdAt defaultVolume fadeOutSec")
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
                check(values[STAMP] == VERSION ||
                    (group == "bkcut-material-index" && values[STAMP] == app.concat.editor.material.ImportJournal.PENDING))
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
