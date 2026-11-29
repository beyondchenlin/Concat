// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.api

import org.json.JSONArray
import org.json.JSONObject

data class TemplateSlot(val mediaId: String, val name: String, val kind: String, val seconds: Double)
data class ProjectTemplate(
    val path: String, val name: String, val width: Int, val height: Int,
    val slots: List<TemplateSlot>,
) {
    companion object {
        fun from(json: JSONObject): ProjectTemplate {
            val slots = json.getJSONArray("slots")
            return ProjectTemplate(
                json.getString("path"), json.getString("name"),
                json.getInt("width"), json.getInt("height"),
                (0 until slots.length()).map { index ->
                    val slot = slots.getJSONObject(index)
                    TemplateSlot(slot.getString("mediaId"), slot.getString("name"),
                        slot.getString("kind"), slot.getDouble("seconds"))
                },
            )
        }
    }
}

/** Uses the same native template library as the desktop. No second project writer. */
class TemplateLibrary(private val api: ConcatApi) {
    suspend fun list(): List<ProjectTemplate> {
        val result = api.request(JSONObject().put("method", "template.list")) as JSONArray
        return (0 until result.length()).map { ProjectTemplate.from(result.getJSONObject(it)) }
    }

    suspend fun save(path: String, name: String, slots: Set<String>): ProjectTemplate {
        val request = JSONObject().put("method", "template.save")
            .put("path", path).put("name", name).put("slots", JSONArray(slots.toList()))
        return ProjectTemplate.from(api.request(request) as JSONObject)
    }

    suspend fun create(template: ProjectTemplate, location: String, name: String, fills: Map<String, String>) {
        require(fills.keys == template.slots.map { it.mediaId }.toSet())
        api.request(JSONObject().put("method", "template.instantiate")
            .put("template", template.path).put("location", location).put("name", name)
            .put("fills", JSONArray(template.slots.map { slot ->
                JSONObject().put("mediaId", slot.mediaId).put("file", fills.getValue(slot.mediaId))
            })))
    }
}
