// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.concat.editor.concat
import app.concat.editor.material.*
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import kotlinx.coroutines.*

@Composable
internal fun CatalogScreen(initial: String, back: () -> Unit, feed: (String) -> Unit) {
    val context = LocalContext.current
    val downloadPrompt = rememberDownloadPrompt()
    val store = context.concat.materials
    val data by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf("全部") }
    var query by remember { mutableStateOf("") }
    var site by remember { mutableIntStateOf(0) }
    var sort by remember { mutableIntStateOf(0) }
    var ascending by remember { mutableStateOf(false) }
    var author by remember { mutableStateOf("") }
    var checked by remember { mutableStateOf(if (initial.isEmpty()) emptySet() else setOf(initial)) }
    var modal by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf<PersonalPackage.Batch?>(null) }
    var preview by remember { mutableStateOf<CatalogPlan?>(null) }
    var outgoing by remember { mutableStateOf<List<MaterialItem>>(emptyList()) }
    var draft by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val sites = listOf("全部平台") + MaterialSite.entries.map { it.labelZh }
    val trash = tab=="回收站"
    val source = if (trash) data.trash else data.allWorks
    val shown = remember(source, query, site, tab, author, sort, ascending) {
        source.filter { m ->
            (site==0 || m.site.labelZh==sites[site]) && (author.isBlank() || m.creatorKey==author) && m.matchesCatalog(tab,query)
        }.sortedWith(compareBy<MaterialItem> { if (tab=="博主") it.creatorKey.ifBlank { it.key } else "" }
            .thenBy { it.number(catalogSort[sort])<0 }.thenBy { it.number(catalogSort[sort]) * if(ascending) 1 else -1 })
    }
    val chosen = shown.filter { it.key in checked }
    fun clear() { checked=emptySet();notice="" }
    fun dismiss() { modal="";preview=null;batch?.close();batch=null }
    BackHandler { if(!busy) { if (modal.isNotEmpty()) dismiss() else back() } }
    DisposableEffect(Unit) { onDispose { batch?.close() } }
    fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy=true
        scope.launch {
            try { block() }
            catch(e:Exception) { notice=e.message ?: "处理失败";dismiss() }
            finally { busy=false }
        }
    }
    fun plan(action: String) {
        if (chosen.isEmpty()) { notice="请先选择作品";return }
        modal=""
        runTask {
            val p=store.prepare(action,chosen)
            if(p.rows.isEmpty()) notice=p.summary else {preview=p;modal="确认操作"}
        }
    }
    LaunchedEffect(initial) { if(initial.isNotBlank()) plan("移入回收站") }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) runTask {
            // If the screen closes while the file picker result is being read, discard staged files.
            var pending: PersonalPackage.Batch? = null
            try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取文件")
                    pending = PersonalPackage.read(store, stream)
                }
                val loaded = requireNotNull(pending)
                if (loaded.rows.isEmpty()) {
                    notice = "全部记录已存在，未覆盖本机资料"
                } else {
                    batch = loaded
                    pending = null
                    modal = "导入个人包"
                }
            } finally {
                pending?.close()
            }
        }
    }
    fun saveFile(csv:Boolean,uri:android.net.Uri) = runTask {
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri,"wt")?.use { stream ->
                if(csv) MaterialWorkTable.writeCsv(outgoing.map { it.row },stream)
                else PersonalPackage.write(outgoing,stream)
            } ?: error("无法创建文件")
        }
        notice="已导出 "+outgoing.size+" 条"+if(csv)"公开清单" else " · 个人包包含私人学习稿，请妥善保管"
        outgoing=emptyList()
    }
    val savePackage = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { it?.let { saveFile(false,it) } }
    val saveTable = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { it?.let { saveFile(true,it) } }
    fun edit(m:MaterialItem?) {
        label=m?.personal?.optString("label").orEmpty()
        category=m?.personal?.optString("category").orEmpty()
        note=m?.personal?.optString("note").orEmpty()
        draft=m?.studyDraft.orEmpty()
        modal="分类与标签"
    }
    val disk=remember(shown){shown.sumOf { it.space() }}
    val recycled=remember(data.trash){data.trash.sumOf { it.space() }}
    Column(Modifier.fillMaxSize().background(ConcatColors.page).padding(horizontal=14.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            GhostButton("返回",back,enabled=!busy,height=36.dp)
            Text("素材管理",style=ConcatType.body,color=ConcatColors.fg,modifier=Modifier.weight(1f))
            GhostButton("迁移", {modal="个人迁移"},enabled=!busy,height=36.dp)
        }
        Text("匹配 "+shown.size+" 条 · "+sizeText(disk)+" · 回收站 "+data.trash.size+" 条 / "+sizeText(recycled),style=ConcatType.caption,color=ConcatColors.fgMuted)
        if (author.isNotEmpty()) {
            val name = source.firstOrNull { it.creatorKey == author }?.author.orEmpty()
            val saved = shown.count { it.downloaded }
            val waiting = shown.count { it.matchesCatalog("待下载", "") }
            Text("$name · 已下载 $saved · 待下载 $waiting", style=ConcatType.caption, color=ConcatColors.fg)
        }
        IntakePanel(store,shown,chosen,!busy,filter={query=it;clear()},done={clear();notice=it})
        OutlinedTextField(query,{query=it;clear()},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth(),
            placeholder={Text("例：旅行 -广告 点赞>=100 时长<60",style=ConcatType.caption)},
            colors=OutlinedTextFieldDefaults.colors(focusedTextColor=ConcatColors.fg,unfocusedTextColor=ConcatColors.fg))
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            listOf("全部","有视频","图集","有封面","仅信息","待下载","已清理","收藏","学习稿","博主","待核对","回收站","已删除").forEach { title ->
                ChoiceChip(title,tab==title,{tab=title;author="";clear()},enabled=!busy)
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            ChoiceChip(sites[site],site!=0,{site=(site+1)%sites.size;author="";clear()},enabled=!busy)
            ChoiceChip(catalogSort[sort],sort!=0,{sort=(sort+1)%catalogSort.size},enabled=!busy)
            ChoiceChip(if(ascending)"升序" else "降序",false,{ascending=!ascending},enabled=!busy)
            ChoiceChip("重置",false,{author="";site=0;sort=0;ascending=false;tab="全部";query="";clear()},enabled=!busy)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            ChoiceChip("全选 · "+chosen.size,chosen.isNotEmpty(),{
                checked=if(chosen.size==shown.size) emptySet() else shown.map { it.key }.toSet()
            },enabled=!busy)
            if (trash) {
                ChoiceChip("恢复",false,{plan("恢复")},enabled=!busy)
                ChoiceChip("删除并留档",false,{plan("删除并留档")},enabled=!busy)
                ChoiceChip("选满30天",false,{checked=shown.filter { it.age()>=30 }.map { it.key }.toSet()},enabled=!busy)
            } else {
                ChoiceChip(if(chosen.isNotEmpty() && chosen.all {it.favorite})"取消收藏" else "收藏",false,{
                    runTask {
                        withContext(Dispatchers.IO){store.organize(chosen,star=!chosen.all{it.favorite})}
                        notice="已更新收藏"
                    }
                },enabled=!busy && chosen.isNotEmpty())
                ChoiceChip("分类与标签",false,{edit(chosen.singleOrNull())},enabled=!busy && chosen.isNotEmpty())
                ChoiceChip("清理",false,{modal="清理空间"},enabled=!busy && chosen.isNotEmpty())
                ChoiceChip("回收",false,{plan("移入回收站")},enabled=!busy && chosen.isNotEmpty())
                ChoiceChip("下载所选",false,{
                    val keys=chosen.filter { !it.downloaded && it.site!=MaterialSite.LOCAL && MaterialWorkTable.cleanWorkUrl(it.row).isNotBlank() }.map { it.key }
                    if (keys.isNotEmpty()) downloadPrompt.request(keys.size) {
                        store.enqueueMissingKeys(keys)
                        MaterialTransferService.startBackfill(context, keys, it)
                        notice="已提交下载"
                    }
                    else notice="没有待下载的作品"
                },enabled=!busy && chosen.isNotEmpty())
            }
        }
        if (busy || notice.isNotEmpty()) Text(if (busy) "正在核对文件与工程…" else notice,color=ConcatColors.accent,style=ConcatType.caption)
        LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            items(shown,key={it.key}) { item ->
                Row(Modifier.fillMaxWidth().background(ConcatColors.launchRaised,androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .clickable(enabled=!busy){checked=if(item.key in checked) checked-item.key else checked+item.key}
                    .padding(9.dp),verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(item.key in checked,null)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text((if(item.favorite)"★ " else "")+item.title,style=ConcatType.body,color=ConcatColors.fg,maxLines=1,overflow=TextOverflow.Ellipsis)
                        val status=when { trash->"入站 "+item.age()+" 天";item.downloaded->"已下载";item.personal.has("noMedia")->"已清理";item.needsReview()->"待核对";else->"仅信息" }
                        Text(item.site.labelZh+" · "+status+" · "+sizeText(item.space())+" · "+item.author,style=ConcatType.caption,color=ConcatColors.fgMuted)
                        val tags=listOf(item.personal.optString("category"),item.personal.optString("label"),if(item.studyDraft.isNotBlank())"学习稿" else "",if(item.likes>=0)"赞 "+item.likes else "").filter { it.isNotBlank() }
                        if(tags.isNotEmpty()) Text(tags.joinToString(" · "),color=ConcatColors.fgMuted,style=ConcatType.caption,maxLines=1)
                        if(!trash) Row {
                            TextButton(enabled=!busy,onClick={checked=setOf(item.key);edit(item)}) {Text("学习稿")}
                            if(item.hasKnownCreator) TextButton(enabled=!busy,onClick={author=item.creatorKey;tab="博主";clear();notice="点击全部退出同博主筛选"}) { Text("同博主") }
                            if(item.downloaded) TextButton(enabled=!busy,onClick={
                                runTask {
                                    withContext(Dispatchers.IO) {
                                        store.organize(listOf(item),mapOf("viewed" to System.currentTimeMillis().toString()))
                                    }
                                    feed(item.key)
                                }
                            }) { Text("查看") }
                        }
                    }
                }
            }
        }
    }
    if(modal.isEmpty()) return
    AlertDialog(onDismissRequest={if(!busy)dismiss()}, title={Text(modal)}, text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            when(modal) {
                "分类与标签" -> {
                    if(chosen.size>1) Text("已选 "+chosen.size+" 条，留空保留原值")
                    OutlinedTextField(label,{label=it.take(2000)},label={Text("个人标签")})
                    OutlinedTextField(category,{category=it.take(2000)},label={Text("分类")})
                    if(chosen.size==1){
                        OutlinedTextField(note,{note=it.take(2000)},label={Text("私人笔记")})
                        OutlinedTextField(draft,{draft=it.take(20000)},label={Text("学习稿")},maxLines=6)
                    }
                }
                "个人迁移" -> {
                    Text("已选 "+chosen.size+" 条。个人包包含原件与私人学习稿，请勿公开分享。")
                    TextButton(onClick={dismiss();importFile.launch(arrayOf("*/*"))}){Text("导入个人包")}
                    TextButton(enabled=chosen.isNotEmpty()&&!trash,onClick={outgoing=chosen;dismiss();savePackage.launch("BK-CUT.bkmat")}){Text("导出所选个人包")}
                    TextButton(enabled=chosen.isNotEmpty()&&!trash,onClick={outgoing=chosen;dismiss();saveTable.launch("BK-CUT.csv")}){Text("导出公开清单")}
                }
                "导入个人包" -> Text("将离线导入 "+batch?.rows?.size+" 条，"+batch?.files?.size+" 个文件，已跳过重复作品。")
                "清理空间" -> {
                    Text("保留学习稿、外部文件与公共音频。可重建缩略图只清理有独立封面的作品。")
                    listOf("仅原片","仅封面","仅留资料","缩略图").forEach { action ->TextButton(onClick={plan(action)}){Text(action)} }
                }
                else -> preview?.let { p ->
                    Text(p.summary)
                    Text(when(p.action) {
                        "移入回收站" -> "保留原件和学习稿，可离线恢复。满 30 天可集中选择。"
                        "恢复" -> "恢复现有记录和文件，不自动联网。"
                        "删除并留档" -> "删除文件、收藏和学习稿。网络作品的链接、资料和可用缩略图将保存在「已删除」。本地导入文件无法恢复。"
                        else -> "所选文件将被永久清理，作品资料与学习稿仍保留。"
                    })
                }
            }
        }
    },confirmButton={
        if(modal!="清理空间" && modal!="个人迁移") TextButton(enabled=!busy,onClick={
            runTask {
                when(modal) {
                    "分类与标签" -> {
                        withContext(Dispatchers.IO) {
                            store.organize(chosen,mapOf("label" to label,"category" to category,"note" to note))
                            chosen.singleOrNull()?.let {
                                check(store.saveStudyDraft(it.key, draft)) { "学习稿未保存，请检查剩余空间并重启应用" }
                            }
                        }
                        notice="已保存"
                    }
                    "导入个人包" -> {
                        val pending = requireNotNull(batch)
                        // Only the committing coroutine owns these files from this point on.
                        batch = null
                        pending.use {
                            withContext(Dispatchers.IO) { it.commit(store) }
                            notice = "已离线导入 "+it.rows.size+" 条"
                        }
                    }
                    else -> notice=store.execute(requireNotNull(preview))
                }
                checked=emptySet()
                dismiss()
            }
        }) { Text(if(modal=="分类与标签") "保存" else "确认执行") }
    },dismissButton={TextButton(enabled=!busy,onClick={dismiss()}){Text("取消")}})
}
