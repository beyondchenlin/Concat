// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import app.concat.editor.generation.*
import app.concat.editor.quickcut.TextFace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun safeProject(v:Any?):Boolean=when(v){
    is JSONObject->v.keys().asSequence().all { it.lowercase() !in setOf("cookie","cookies","authorization","token","localpath") && safeProject(v.opt(it)) }
    is JSONArray->(0 until v.length()).all {safeProject(v.opt(it))}
    is String-> !privateText.containsMatchIn(v) && !v.startsWith('/')&&!v.startsWith('\\') && !v.contains("://")&&!v.contains(":\\")&&!v.contains("../")&&!v.contains("xsec_token=")
    else->true
}
internal class DesktopFontUnavailable(message: String) : Exception(message)

private val sharedFamilies = TextFace.entries.filter { it.file.isNotEmpty() }.map { it.family }.toSet()

// Old projects can have two local paths for one family, or just a title
// style. Validate all incoming references before resolving one file per family.
internal fun checkDesktopFonts(document: JSONObject, incoming: List<JSONObject>? = null): List<String> {
    val families = linkedSetOf<String>()
    val refs = mutableSetOf<String>()
    val descriptors = incoming?.groupBy { it.optString("refId") }
    fun invalid(): Nothing = throw DesktopFontUnavailable("工程字体信息不完整或不一致，请重新交接。")
    if (document.has("fonts")) {
        val rows = document.optJSONArray("fonts") ?: invalid()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: invalid()
            val family = row.opt("family") as? String ?: invalid()
            if (family !in sharedFamilies) {
                throw DesktopFontUnavailable("工程登记了两端未共用的字体「${family.take(64)}」。请更新两端版本，或检查工程中引用过的自定义字体。")
            }
            if (descriptors != null) {
                val ref = row.opt("path") as? String ?: invalid()
                val desc = descriptors[ref]?.singleOrNull() ?: invalid()
                if (ref.isBlank() || !refs.add(ref) || desc.opt("kind") != "font" ||
                    desc.opt("builtinFontFamily") != family) invalid()
            }
            families.add(family)
        }
    }
    if (incoming != null && incoming.count { it.opt("kind") == "font" } != refs.size) invalid()
    for ((table, field) in listOf("items" to "content", "lanes" to "captions")) {
        val rows = document.optJSONObject(table) ?: continue
        for (key in rows.keys()) {
            val family = rows.optJSONObject(key)?.optJSONObject(field)?.optJSONObject("title")
                ?.optString("font_family")?.trim()?.trim('"', '\'') ?: continue
            if (family in sharedFamilies) families.add(family)
        }
    }
    return families.toList()
}

internal class ProjectHandoff(private val client:MaterialSyncClient) {
    private val app=client.g.app
    suspend fun send(hash:String):String{
        val info=app.api.listProjects().single{it.path.syncDigest()==hash}
        val root=File(info.path)
        val mf=File(root,"concat.json")
        val doc=File(root,"project.concat")
        require(mf.length()+doc.length() in 1..6500000)
        val manifest=JSONObject(mf.readText())
        val native=JSONObject(doc.readText())
        val families = checkDesktopFonts(native)
        require(manifest.optInt("bkCutNativeDocument")==1 && manifest.getString("bkCatProjectId")==native.getString("bkCatProjectId"))
        val uploads=mutableMapOf<String,Pair<File,JSONObject>>()
        val assets=JSONArray()
        val media=native.optJSONObject("media")?:JSONObject()
        for(ref in media.keys()){
            val entry=media.getJSONObject(ref)
            val source=File(entry.getString("path"))
            val file=if(source.isAbsolute)source else File(root,source.path)
            require(file.isFile && file.length() in 1..WORK)
            if(!source.isAbsolute)require(file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
            val data=MaterialSync.describe(file).put("refId",ref)
            require(data.str("ext") in setOf("jpg","png","webp","mp4","webm","m4a","mp3","wav","aac","flac"))
            MaterialSync.validate(file,data.getString("role"))
            data.put("kind",data.getString("role"))
            assets.put(data)
            uploads[data.getString("sha256")]=file to data
            entry.put("path",ref)
        }
        if (families.isNotEmpty()) {
            val fonts = JSONArray()
            families.forEachIndexed { i, family ->
                val ref = "font$i"
                assets.put(JSONObject().put("refId", ref).put("kind", "font").put("builtinFontFamily", family))
                fonts.put(JSONObject().put("family", family).put("path", ref))
            }
            native.put("fonts", fonts)
        }
        val payload=JSONObject().put("manifest",manifest).put("nativeDoc",native).put("assets",assets)
        require(safeProject(payload))
        var response=client.call("projects/handoff",payload)
        val missing=response.getJSONArray("missing")
        if(missing.length()>0){
            val sent=mutableSetOf<String>()
            for(i in 0 until missing.length()){
                val sha=missing.getString(i)
                if(sent.add(sha)){
                    val (file,data)=uploads.getValue(sha)
                    client.upload(file,data)
                }
            }
            response=client.call("projects/handoff",payload)
        }
        check(response.getJSONArray("missing").length()==0 && response.getString("projectId")!=manifest.getString("bkCatProjectId"))
        return "已另存到电脑 · "+response.getString("name")
    }
    suspend fun receive(id:String):String{
        require(id.matches(Regex("bkcat-project:[0-9a-f]{32}")))
        val payload=client.call("projects/$id")
        require(safeProject(payload))
        val manifest=payload.getJSONObject("manifest")
        val native=payload.getJSONObject("nativeDoc")
        require(manifest.getString("bkCatProjectId")==id && native.getString("bkCatProjectId")==id &&
            manifest.optInt("bkCutNativeDocument")==1)
        val media=native.optJSONObject("media")?:JSONObject()
        val desc=payload.getJSONArray("assets").objects()
        val families = checkDesktopFonts(native, desc)
        if (families.isNotEmpty()) {
            val fonts = JSONArray()
            for (family in families) {
                val command = checkNotNull(app.quickProjects.fontCommand(family))
                fonts.put(JSONObject().put("family", family).put("path", command.getString("path")))
            }
            native.put("fonts", fonts)
        }
        val stage=File(app.materials.mediaRoot,".sync-stage").apply{mkdirs()}
        val destination=File(app.materials.mediaRoot,"project-assets").apply{mkdirs()}
        for(ref in media.keys()){
            val entry=media.getJSONObject(ref)
            require(entry.str("path")==ref)
            val info=desc.single{it.str("refId")==ref && it.str("kind")!="font"}
            val sha=info.getString("sha256")
            val ext=info.getString("ext")
            require(hashPattern.matches(sha) && ext in setOf("jpg","png","jpeg","webp","mp4","m4a","mp3","wav","webm","flac","aac"))
            val asset=File(destination,"$sha.$ext")
            if(!asset.exists()){
                val file=client.receive(stage,info)
                MaterialSync.validate(file,when(ext){
                    "jpg","jpeg","png","webp"->"image"
                    "mp4","webm"->"video"
                    else->"audio"
                })
                check(file.renameTo(asset))
            }
            require(asset.syncHash()==sha)
            entry.put("path",asset.absolutePath)
        }
        val source=File(app.projectsDir,".handoff-"+UUID.randomUUID())
        check(source.mkdir())
        try{
            File(source,"concat.json").writeText(manifest.toString())
            File(source,"project.concat").writeText(native.toString())
            val name=manifest.getString("name").take(100)+" (来自电脑) "+UUID.randomUUID().toString().take(6)
            val project=app.api.duplicateProject(source.path,name)
            return "已另存到手机 · "+project.name
        }finally{source.deleteRecursively()}
    }
}
