// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import app.concat.editor.ConcatNative
import app.concat.editor.concat
import app.concat.editor.profile.ProfileStartupResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

/** The fixture supplies an invitation via run-as, never a production credential. */
class SyncInstrumentation: Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }
    override fun onStart() {
        var step="startup"
        try {
            runBlocking {
                val app=targetContext.concat
                app.prepareNative()
                check(app.prepareProfileStartup() is ProfileStartupResult.Ready)
                step="invitation"
                val file=File(app.filesDir,"sync-fixture.json")
                val invite=CloudInvite.parse(file.readText())
                file.delete()
                check(invite.origin=="https://10.0.2.2:17423")
                CloudLogin.switch(app,true)
                check(CloudLogin.load(app,true)==null)
                step="claim"
                val login=CloudLogin.claim(app,invite)
                check(CloudLogin.load(app)==null)
                val saved=checkNotNull(CloudLogin.load(app,true))
                check(saved.certificate.isNotEmpty() && saved.check==login.check)
                check(runCatching { CloudLogin.claim(app,invite) }.isFailure)
                check(CloudLogin.load(app,true)?.token==saved.token)
                sendStatus(1,Bundle().apply{putString("matchCode",saved.check)})
                kotlinx.coroutines.delay(3500)
                step="tls-index"
                fun request(key:String, confirm:String="", inventory:JSONObject=JSONObject("""{"b":[],"c":[],"m":[]}""")):JSONObject {
                    val q=JSONObject().put("url",saved.origin).put("token",saved.token)
                        .put("lanCert",saved.certificate).put("faces",JSONObject()).put("key",key)
                        .put("inventory",inventory).put("confirm",confirm)
                    return JSONObject(ConcatNative.cloudSyncChecked(q.toString(),WifiGuard(app,true)))
                }
                check(request("").getBoolean("explicitDirection"))
                CloudLogin(saved.origin,saved.token,certificate=saved.certificate).save(app)
                step="preview"
                val key="full:pcbmo:download"
                val plan=request(key)
                check(plan.has("confirm"))
                step="confirm"
                val result=request(key,plan.getString("confirm"))
                val items=result.getJSONArray("imports")
                check(items.length()==3)
                step="workbench"
                val info=app.importAdditions(items)
                check(info.contains("已新增 3 项"))
                check(app.inboxRows().any { it.getString("text")=="sync-probe" })
                check(app.bgmLibrary.tracks.value.isNotEmpty())
                check(app.materials.itemByKey("LOCAL-probe")!=null)
                step="repeat-import"
                check(app.importAdditions(items).contains("已新增 0 项"))
                check(app.bgmLibrary.tracks.value.count { it.name=="probe" }==1)
                check(app.inboxRows().count { it.getString("text")=="sync-probe" }==1)
                step="unicode-upload"
                val local = JSONObject("""{"c":[{"text":"🎬𠮷","group":"","episode":0}]}""")
                val send = "full:c:upload"
                val proof = request(send, inventory=local).getString("confirm")
                check(!request(send, proof, local).has("error"))
                check(!request(send, inventory=local).has("confirm"))
                step="first-project"
                val first=app.api.listProjects().single { it.name=="LAN 1" }
                val original=JSONObject(File(first.path,"concat.json").readText()).getString("bkCatProjectId")
                sendStatus(2,Bundle().apply{putString("receivedV1","yes")})
                kotlinx.coroutines.delay(1800)
                step="original-project"
                val second="download:"+"b".repeat(32)
                val refreshed=request(second,request(second).getString("confirm"))
                check(!refreshed.has("error") && !refreshed.has("confirm"))
                val updated=app.api.listProjects().single { it.name=="LAN 2" }
                check(first.path==updated.path)
                check(JSONObject(File(updated.path,"concat.json").readText()).getString("bkCatProjectId")==original)
                check(app.api.listProjects().none { it.name=="LAN 1" })
                step="repeat"
                check(CloudLogin.load(app)?.token==login.token)
            }
            finish(Activity.RESULT_OK,Bundle().apply { putString("sync","PASS") })
        } catch (e:Throwable) {
            finish(Activity.RESULT_CANCELED,Bundle().apply { putString("failure","$step ${e.javaClass.simpleName}") })
        }
    }
}
