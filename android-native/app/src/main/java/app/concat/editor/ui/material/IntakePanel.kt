// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.concat.editor.material.*
import app.concat.editor.ui.components.ChoiceChip
import kotlinx.coroutines.*

@Composable
internal fun IntakePanel(store:MaterialStore,shown:List<MaterialItem>,chosen:List<MaterialItem>,enabled:Boolean,
                         filter:(String)->Unit,done:(String)->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var mode by remember { mutableStateOf("") }
    var batch by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var order by remember { mutableStateOf("") }
    var links by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Intake?>(null) }
    var audit by remember { mutableStateOf<IntakeAudit?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun close(){mode="";error="";pending=null;audit=null}
    fun runIO(block:suspend ()->Unit){
        if(busy)return
        busy=true
        error=""
        scope.launch{
            try { block() }
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=e.message?.take(180) ?: "无法处理所选文件"}
            finally{busy=false}
        }
    }
    val downloadPrompt = rememberDownloadPrompt()
    fun commit(download:Boolean){
        val current=pending ?: return
        fun submit(options: app.concat.editor.material.DownloadOptions?) {
            runIO {
                val summary=withContext(Dispatchers.IO){current.commit(store)}
                if(options != null) MaterialTransferService.submitCollected(context,current,options)
                links=""
                close()
                done(summary+if(download)" · 已提交队列" else " · 未联网")
            }
        }
        if (download) downloadPrompt.request(current.links.size) { submit(it) } else submit(null)
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()){ uris ->
        if(uris.isNotEmpty())runIO {
            pending=withContext(Dispatchers.IO){Intake().also { it.load(context,uris) }}
            mode="确认收录"
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)){
        for(label in listOf("批量采集","来源管理","清单与旧库","存储恢复")){
            ChoiceChip(label,false,{
                mode=label
                if(label=="存储恢复")runIO{ audit=withContext(Dispatchers.IO){store.audit()} }
            },enabled=enabled && !busy)
        }
    }
    if(mode.isEmpty())return
    val source=Origins.manual(batch,keyword,order)
    AlertDialog(onDismissRequest={if(!busy)close()},title={Text(mode)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)){
            when(mode){
                "批量采集","来源管理"->{
                    if(mode=="批量采集"){
                        Text("最多收录前 50 个不同作品。短链接需确认联网解析，主页请在平台窗口批选。")
                        OutlinedTextField(links,{links=it.take(65536)},label={Text("多个作品链接或分享文字")},minLines=2,maxLines=4)
                    }else{
                        Text("筛选同一条来源，或给已选 "+chosen.size+" 条追加来源。搜索栏也支持 批次=春季 推荐=是")
                    }
                    OutlinedTextField(batch,{batch=it.take(256)},singleLine=true,label={Text("批次")})
                    OutlinedTextField(keyword,{keyword=it.take(256)},singleLine=true,label={Text("关键词")})
                    OutlinedTextField(order,{order=it.take(256)},singleLine=true,label={Text("来源排序")})
                    if(mode=="来源管理"){
                        TextButton(enabled=!busy && chosen.isNotEmpty(),onClick={
                            runIO{
                                withContext(Dispatchers.IO){store.addOrigin(chosen,source)}
                                close()
                                done("已为 "+chosen.size+" 条作品更新来源")
                            }
                        }){Text("标记所选")}
                        val list=remember(shown,chosen){
                            chosen.ifEmpty { shown }.flatMap { Origins.read(it.personal) }
                                .sortedBy { it.optString("batch").length==64 }.groupBy { Origins.describe(it,true) }
                        }
                        Text("当前来源 "+list.size+" 组")
                        for((name,group) in list.entries.take(30)) TextButton(onClick={
                            val src=group.first()
                            batch=src.optString("batch")
                            keyword=src.optString("keyword")
                            order=src.optString("order")
                            filter(listOf("批次" to "batch","关键词" to "keyword","排序" to "order","文件" to "file").mapNotNull { (label,k)->
                                src.optString(k).takeIf { it.isNotEmpty() }?.let { "$label=$it" }
                            }.joinToString(" "))
                            close()
                        }) { Text(name+" · "+group.size,style=MaterialTheme.typography.bodySmall) }
                    }
                }
                "清单与旧库"->Text("可多选 CSV、清单 ZIP、materials.db 副本、library.xml、study_drafts.xml 或 workbench.json。可同时选择视频或完整图集。按文件名、大小和已有摘要核对后复制，不读取未选路径，不启动旧任务。")
                "确认收录"->{
                    val current=pending ?: return@Column
                    Text(current.preview(store))
                    Text("已有作品合并来源，回收站记录跳过。未匹配的原件需重新核对。")
                    if(current.links.isNotEmpty()) TextButton(enabled=!busy,onClick={commit(true)}) {Text("收录并联网下载（含短链接）")}
                }
                "存储恢复"->{
                    Text(audit?.summary.orEmpty())
                    Text("仅重试清理日志中的文件。重新检查工程和共享引用，无法撤销。")
                }
            }
            if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
            if(busy)LinearProgressIndicator()
        }
    },confirmButton={
        when(mode){
            "批量采集"->TextButton(enabled=!busy && links.isNotBlank(),onClick={
                runIO {
                    pending=withContext(Dispatchers.IO){Intake().also { it.collect(links,batch,keyword,order) }}
                    mode="确认收录"
                }
            }){Text("预览采集")}
            "来源管理"->TextButton(enabled=!busy,onClick={
                filter(Origins.describe(Origins.clean(source)))
                close()
            }){Text("筛选")}
            "清单与旧库"->TextButton(enabled=!busy,onClick={picker.launch(arrayOf("*/*"))}){Text("选择文件")}
            "确认收录"->TextButton(enabled=!busy && pending?.links?.keys?.any { it.startsWith("https://") }!=true,onClick={commit(false)}){Text("离线收录")}
            "存储恢复"->TextButton(enabled=!busy && audit?.let { it.gone.isNotEmpty() || it.retry.isNotEmpty() }==true,onClick={
                val checked=audit ?: return@TextButton
                runIO {
                    val result=withContext(Dispatchers.IO){store.recover(checked)}
                    close()
                    done(result)
                }
            }){Text("确认重试")}
        }
    },dismissButton={TextButton(enabled=!busy,onClick={close()}){Text("关闭")}})
}
