// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import java.security.MessageDigest

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Environment
import androidx.core.content.FileProvider
import app.concat.editor.MainActivity
import app.concat.editor.concat
import app.concat.editor.export.ExportState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class MaterialLibraryUi(
    val trash: List<MaterialItem> = emptyList(),
    val allWorks: List<MaterialItem> = emptyList(),
    val downloadedWorks: List<MaterialItem> = emptyList(),
    val extractedAudios: List<MaterialItem> = emptyList(),
    val favorites: List<MaterialItem> = emptyList(),
    val pendingQueueKeys: List<String> = emptyList(),
    val pendingLinks: Set<String> = emptySet(),
    val busy: Boolean = false,
    val progressPercent: Int = -1,
    val statusText: String = "",
    val lastResult: String = "",
    val browserRetry: String? = null,
    val overlayActive: Boolean = false,
    val pendingProfileUrl: String? = null,
    val totalBytes: Long = 0L,
)

/**
 * Process-wide reactive repository for BK CUT's native Material Library.
 * Keeps large downloaded media outside ProfileTransferActivity's 8 GiB archive directory,
 * while persisting metadata, favorites, private study drafts and backfill queue cleanly.
 */
class MaterialStore(internal val context: Context) {
    internal val syncState by lazy { SyncState(context) }
    internal val imports = ImportGuard()

    internal fun commitImported(editor: SharedPreferences.Editor) {
        imports.commit(editor::commit, { ImportJournal.finish(prefs, studyPrefs, favPrefs) }, ::reload)
    }

    internal fun restoreOriginalFlags(key: String, flags: JSONObject) {
        if (flags.remove("archivedLocal") != null) syncState.resetPrivateBase(key)
        flags.remove("noMedia")
        flags.remove("offline")
        if (flags.optString("review") == "1") flags.remove("review")
    }

    internal fun commitRestoredOriginal(key: String, writer: SharedPreferences.Editor) {
        check(Thread.holdsLock(downloads) && Thread.holdsLock(this))
        downloads.restoreOriginal(key) { edit ->
            val next = ledger.value.edited(downloads.jobs.value, edit)
            edit.remove.forEach { writer.remove(PREFIX_DOWNLOAD + it) }
            writer.remove(PREFIX_QUEUE + key)
            if (next !== ledger.value) writer.putString(TaskLedger.KEY, next.encode())
            commitImported(writer)
            ledger.value = next
        }
    }

    internal val prefs: SharedPreferences = context.concat.requireWorkbench().getValue(PREFS_INDEX)
    internal val studyPrefs: SharedPreferences = context.concat.requireWorkbench().getValue(PREFS_STUDY)
    internal val favPrefs: SharedPreferences = context.concat.requireWorkbench().getValue(PREFS_FAV)

    val mediaRoot: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "bkcut-materials")
            .apply { mkdirs() }

    val audioMirrorDir: File
        get() = File(mediaRoot, "audio").apply { mkdirs() }

    private val _state = MutableStateFlow(MaterialLibraryUi())
    val state: StateFlow<MaterialLibraryUi> = _state

    private val ledger = MutableStateFlow(TaskLedger.decode(prefs.getString(TaskLedger.KEY,null)))
    internal val taskLog: StateFlow<TaskLedger> = ledger

    @Synchronized
    internal fun captureEvent(event: TaskEvent, site: String, count: Int, reason: String,
                              batch: String = java.util.UUID.randomUUID().toString(), counts: ImportCounts? = null) {
        val next = ledger.value.append(listOf(TaskRecord(batch,batch,site,count,0,event,taskReason(reason),counts=counts)))
        prefs.edit().putString(TaskLedger.KEY,next.encode()).apply()
        ledger.value = next
    }

    internal val downloads = MaterialDownloads({ mediaRoot }, ::commitDownloadEdit)

    init {
        MaterialDiagnostics.init(context)
        val previous = prefs.all.mapNotNull { (name, value) ->
            if (!name.startsWith(PREFIX_DOWNLOAD) || value !is String) return@mapNotNull null
            runCatching { DownloadJob.decode(value) }.getOrNull()?.takeIf { name == PREFIX_DOWNLOAD + it.id }
        }
        downloads.restore(previous)
        val oldLinks = previous.filter { it.key.isEmpty() }.mapNotNull { MaterialWorkTable.shortPath(it.link) }
        if (oldLinks.isNotEmpty()) savePendingLinks(prefs.edit(), oldLinks).apply()
        reload()
    }

    internal fun savePendingLinks(editor: SharedPreferences.Editor, links: Collection<String>): SharedPreferences.Editor {
        if (links.isNotEmpty()) {
            require(links.all { MaterialWorkTable.shortPath(it) != null })
            editor.putStringSet("pendingShortLinks", prefs.getStringSet("pendingShortLinks", emptySet()).orEmpty() + links)
        }
        return editor
    }

    internal fun dismissPendingLink(link: String) = synchronized(downloads) {
        synchronized(this) {
            // A stale sheet must not remove a link that is now owned by a new job.
            if (downloads.jobs.value.values.none { it.link == link }) {
                val pending = prefs.getStringSet("pendingShortLinks", emptySet()).orEmpty()
                if (link in pending) {
                    check(prefs.edit().putStringSet("pendingShortLinks", pending - link).commit())
                    reload()
                }
            }
        }
    }

    @Synchronized
    fun reload() {
        val dir = mediaRoot
        val allEntries = prefs.all
        val keys = LinkedHashSet<String>()
        for (k in allEntries.keys) {
            if (k.startsWith(PREFIX_WORK)) keys.add(k.removePrefix(PREFIX_WORK))
            else if (k.startsWith(PREFIX_ITEM)) keys.add(k.removePrefix(PREFIX_ITEM))
        }
        val items = ArrayList<MaterialItem>()
        val trash = ArrayList<MaterialItem>()
        var bytesSum = 0L
        for (key in keys) {
            val site = MaterialSite.fromCode(key.substringBefore('-')) ?: continue
            val workId = key.substringAfter('-', "")
            if (workId.isEmpty()) continue
            val workJson = runCatching { JSONObject(prefs.getString(PREFIX_WORK + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
            val itemJson = runCatching { JSONObject(prefs.getString(PREFIX_ITEM + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
            val merged = JSONObject(workJson.toString())
            val itKeys = itemJson.keys()
            while (itKeys.hasNext()) {
                val ik = itKeys.next()
                if (ik == "shareLink" && MaterialWorkTable.shortPath(workJson.optString(ik), site) != null) continue
                val v = itemJson.opt(ik)
                if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty()) merged.put(ik, v)
            }
            merged.put("site", site.labelZh)
            merged.put("id", workId)

            val videoFile = itemJson.optString("file").takeIf { it.isNotEmpty() }?.let { File(dir, it) }
                ?.takeIf { it.completeOriginal(itemJson.optLong("bytes")) }
            val albumArr = itemJson.optJSONArray("album")
            val albumFiles = ArrayList<File>()
            if (albumArr != null) {
                for (i in 0 until albumArr.length()) {
                    val fn = albumArr.optJSONObject(i)?.optString("file") ?: albumArr.optString(i)
                    if (fn.isNotEmpty()) {
                        val f = File(dir, fn)
                        if (f.completeOriginal(albumArr.optJSONObject(i)?.optLong("bytes") ?: 0L)) albumFiles.add(f)
                    }
                }
            }
            val downloaded = videoFile != null || (albumArr != null && albumArr.length() > 0 && albumFiles.size == albumArr.length())
            val thumb = PersonalPackage.image(dir, key, merged, "thumb")
            val cover = PersonalPackage.image(dir, key, merged, "cover")
            val avatar = PersonalPackage.image(dir, key, merged, "avatar")
            val fav = favPrefs.getBoolean(key, false)
            val draft = studyPrefs.getString(key, "").orEmpty()
            val personal = runCatching { JSONObject(prefs.getString("personal:$key", "{}")!!) }.getOrDefault(JSONObject())
            merged.put("state", when {
                personal.has("trashed") -> "回收站"
                downloaded -> "已下载"
                personal.has("noMedia") -> "已删除"
                else -> "仅清单"
            })
            val bucket = if (personal.has("trashed")) trash else items
            if (bucket === items) {
                if (videoFile != null) bytesSum += videoFile.length()
                albumFiles.forEach { bytesSum += it.length() }
            }
            bucket.add(
                MaterialItem(
                    personal = personal,
                    key = key,
                    site = site,
                    workId = workId,
                    row = merged,
                    localFile = videoFile,
                    albumFiles = albumFiles,
                    thumbFile = thumb,
                    coverFile = cover,
                    avatarFile = avatar,
                    downloaded = downloaded,
                    favorite = fav,
                    studyDraft = draft,
                ),
            )
        }
        items.sortByDescending { it.savedAt }
        val downloaded = items.filter { it.downloaded }
        val audios = downloaded.filter { it.audioLocalPath.isNotEmpty() && File(it.audioLocalPath).isFile }
        val favs = items.filter { it.favorite }
        val pending = pendingQueueKeys()

        _state.update {
            it.copy(
                allWorks = items,
                trash = trash,
                downloadedWorks = downloaded,
                extractedAudios = audios,
                favorites = favs,
                pendingQueueKeys = pending,
                pendingLinks = prefs.getStringSet("pendingShortLinks", emptySet()).orEmpty()
                    .mapNotNullTo(linkedSetOf()) { link -> MaterialWorkTable.shortPath(link) },
                totalBytes = bytesSum,
            )
        }
    }

    fun itemByKey(key: String): MaterialItem? = _state.value.allWorks.firstOrNull { it.key == key }

    private fun privateEditsAllowed(): Boolean {
        if (imports.ready) return true
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context, "本次修改未保存。导入未完成，请检查剩余空间并重启应用", android.widget.Toast.LENGTH_LONG).show()
        }
        return false
    }

    private fun patchSingleItemInState(key: String, transform: (MaterialItem) -> MaterialItem) {
        _state.update { cur ->
            val idx = cur.allWorks.indexOfFirst { it.key == key }
            if (idx < 0) return@update cur
            val updated = transform(cur.allWorks[idx])
            val nextAll = cur.allWorks.toMutableList().apply { set(idx, updated) }
            val nextDownloaded = cur.downloadedWorks.map { if (it.key == key) updated else it }
            val nextAudios = cur.extractedAudios.map { if (it.key == key) updated else it }
            val nextFavs = nextAll.filter { it.favorite }
            cur.copy(
                allWorks = nextAll,
                downloadedWorks = nextDownloaded,
                extractedAudios = nextAudios,
                favorites = nextFavs,
            )
        }
    }

    @Synchronized
    fun toggleFavorite(key: String) {
        if (!privateEditsAllowed()) return
        if (itemByKey(key) == null) return
        val next = !favPrefs.getBoolean(key, false)
        if (!(if(next) favPrefs.edit().putBoolean(key,true) else favPrefs.edit().remove(key)).commit()) return
        syncState.touch(listOf(key),"privateRev")
        patchSingleItemInState(key) { it.copy(favorite = next) }
    }

    @Synchronized
    fun saveStudyDraft(key: String, text: String): Boolean {
        if (!privateEditsAllowed()) return false
        if (itemByKey(key) == null) return false
        val clean = text.limitUnits()
        if (!(if(clean.isBlank()) studyPrefs.edit().remove(key) else studyPrefs.edit().putString(key,clean)).commit()) return false
        syncState.touch(listOf(key),"draftRev")
        patchSingleItemInState(key) { it.copy(studyDraft = clean) }
        return true
    }

    fun allStudyDrafts(): List<Pair<MaterialItem, String>> =
        _state.value.allWorks.filter { it.studyDraft.isNotBlank() }.map { it to it.studyDraft }

    fun creatorWorks(creatorKey: String, sortByLikes: Boolean): List<MaterialItem> {
        val list = _state.value.downloadedWorks.filter { it.creatorKey == creatorKey }
        return if (sortByLikes) list.sortedByDescending { it.likes } else list.sortedByDescending { it.savedAt }
    }

    fun creatorAllWorks(creatorKey: String, sortByLikes: Boolean): List<MaterialItem> {
        val list = _state.value.allWorks.filter { it.creatorKey == creatorKey }
        return if (sortByLikes) list.sortedByDescending { it.likes } else list.sortedByDescending { it.savedAt }
    }

    @Synchronized
    fun recordViewed(key: String) {
        if (!imports.ready) return
        val item = itemByKey(key) ?: return
        val now = System.currentTimeMillis()
        val prev = item.personal.optLong("viewed", 0L)
        if (now - prev < 10_000L) return
        val flags = JSONObject(item.personal.toString())
        flags.put("viewed", now)
        prefs.edit().putString("personal:$key", flags.toString()).apply()
        patchSingleItemInState(key) { it.copy(personal = flags) }
    }

    fun buildDiagnosticsText(): String = buildString {
        appendLine("BK CUT Material Diagnostics")
        appendLine("本文件包含作品链接和分镜记录，分享前请确认接收方。")
        appendLine("App: ${context.packageName} ${app.concat.editor.BuildConfig.VERSION_NAME} (${app.concat.editor.BuildConfig.VERSION_CODE})")
        appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} SDK=${android.os.Build.VERSION.SDK_INT} ABI=${android.os.Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("Exported: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(java.util.Date())}")
        appendLine("Works: ${_state.value.allWorks.size} (downloaded=${_state.value.downloadedWorks.size}, trash=${_state.value.trash.size})")
        appendLine("Active jobs: ${downloads.jobs.value.size}")
        appendLine()
        appendLine("=== TASK LEDGER ===")
        appendLine(ledger.value.export())
        appendLine("=== PENDING JOBS ===")
        for (job in downloads.jobs.value.values) {
            appendLine("task=${traceId(job.trace)} attempt=${job.attempt} state=${job.phase} work=${job.key} url=${job.link}")
        }
        appendLine("=== SOURCE LINKS ===")
        for (work in _state.value.allWorks) {
            val url = MaterialWorkTable.cleanWorkUrl(work.row)
            if (url.isNotEmpty()) appendLine("work=${work.key} url=$url downloaded=${work.downloaded}")
        }
        val recent = MaterialDiagnostics.readRecent()
        if (recent.isNotBlank()) {
            appendLine()
            appendLine("=== EVENT LOG ===")
            append(recent)
        }
    }

    fun buildDiagnosticsShareIntent(chooserTitle: String = "分享诊断日志"): Intent {
        val dir = File(context.cacheDir, "shared-logs").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 86_400_000L
        dir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }
        val file = File(dir, "BK-CUT-material-log-${MaterialDiagnostics.token()}.txt")
        file.writeText(buildDiagnosticsText())
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri(file.name, uri) }
        return Intent.createChooser(send, chooserTitle).apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Refresh or complete online metadata and cover/avatar for selected items without overwriting private notes/drafts. */
    fun refreshMetadata(items: List<MaterialItem>, forceRefresh: Boolean, restoreCover: Boolean): String {
        if (!imports.ready) return "导入未完成，请稍后再试"
        var updated = 0
        var skipped = 0
        var failed = 0
        val protectedItemKeys = setOf("file", "album", "bytes", "sha256", "audio", "audioPath", "duration", "width", "height")
        fun validateImageFile(file: File) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth !in 2..16384 || opts.outHeight !in 2..16384) {
                throw MaterialInvalidMediaException("图片尺寸无效")
            }
        }
        for (item in items) {
            if (item.site == MaterialSite.LOCAL || item.archivedLocally) {
                skipped++
                continue
            }
            val url = MaterialWorkTable.cleanWorkUrl(item.row)
            if (url.isBlank()) {
                skipped++
                continue
            }
            if (!forceRefresh && !restoreCover && item.hasPreview && item.originalCaption.isNotBlank() && item.hasKnownCreator) {
                skipped++
                continue
            }
            try {
                val parser = MaterialSourceParser(url)
                if (parser.site == MaterialSite.XHS && parser.workKey == item.key)
                    MaterialWorkTable.shareLink(item.row)?.let(parser::restoreXhsShare)
                parser.resolve()
                if (parser.isProfile || (parser.workKey.isNotBlank() && parser.workKey != item.key)) {
                    failed++
                    continue
                }
                val info = JSONObject(parser.facts.toString())
                if (parser.title.isNotBlank()) info.put("title", parser.title)
                if (parser.author.isNotBlank()) info.put("author", parser.author)
                info.put("site", parser.site.labelZh)
                info.put("id", item.workId)
                if (parser.coverUrl.isNotEmpty() && (restoreCover || forceRefresh || !item.hasPreview)) {
                    runCatching {
                        PersonalPackage.replaceImage(mediaRoot, item.key, info, "cover") { f ->
                            parser.downloadSmallImage(parser.coverUrl, f, portrait = false)
                            validateImageFile(f)
                        }
                        info.put("cover", "${item.key}.cover")
                    }
                }
                if (parser.avatarUrl.isNotEmpty()) {
                    runCatching {
                        PersonalPackage.replaceImage(mediaRoot, item.key, info, "avatar") { f ->
                            parser.downloadSmallImage(parser.avatarUrl, f, portrait = true)
                            validateImageFile(f)
                        }
                    }
                }
                val committed = synchronized(this) {
                    if (!imports.ready) return@synchronized false
                    val hasWork = prefs.contains(PREFIX_WORK + item.key)
                    val hasItem = prefs.contains(PREFIX_ITEM + item.key)
                    val personal = runCatching { JSONObject(prefs.getString("personal:${item.key}", "{}") ?: "{}") }.getOrDefault(JSONObject())
                    // Never resurrect a purged or trashed work after concurrent deletion.
                    if ((!hasWork && !hasItem) || personal.has("trashed") || personal.optBoolean("archivedLocal")) return@synchronized false
                    if (restoreCover) personal.remove("noCover")
                    personal.remove("previewStatus")
                    personal.remove("previewReason")
                    val liveDownloaded = itemByKey(item.key)?.downloaded == true
                    val stateLabel = if (liveDownloaded) "已下载" else "仅清单"
                    val editor = prefs.edit()
                    editor.putString("personal:${item.key}", personal.toString())
                    // Update work:<key>
                    val workObj = runCatching { JSONObject(prefs.getString(PREFIX_WORK + item.key, "{}") ?: "{}") }.getOrDefault(JSONObject())
                    mergeRefreshedFields(workObj, info, protectedItemKeys, stateLabel)
                    editor.putString(PREFIX_WORK + item.key, workObj.toString())
                    // Also update item:<key> when present so reload() does not shadow refreshed fields or covers.
                    if (hasItem) {
                        val itemObj = runCatching { JSONObject(prefs.getString(PREFIX_ITEM + item.key, "{}") ?: "{}") }.getOrDefault(JSONObject())
                        mergeRefreshedFields(itemObj, info, protectedItemKeys, stateLabel)
                        editor.putString(PREFIX_ITEM + item.key, itemObj.toString())
                    }
                    editor.commit()
                }
                if (committed) updated++ else skipped++
            } catch (e: Exception) {
                MaterialDiagnostics.failure("metadata.refresh", e)
                synchronized(this) {
                    if (!imports.ready) return@synchronized
                    if (!prefs.contains(PREFIX_WORK + item.key) && !prefs.contains(PREFIX_ITEM + item.key)) return@synchronized
                    val personal = runCatching { JSONObject(prefs.getString("personal:${item.key}", "{}") ?: "{}") }.getOrDefault(JSONObject())
                    if (personal.has("trashed") || personal.optBoolean("archivedLocal")) return@synchronized
                    personal.put("previewStatus", "失败")
                    personal.put("previewReason", (e.message ?: e.javaClass.simpleName).take(120))
                    prefs.edit().putString("personal:${item.key}", personal.toString()).apply()
                }
                failed++
            }
        }
        reload()
        return "资料已更新 $updated 条" +
            (if (skipped > 0) " · 跳过 $skipped 条" else "") +
            (if (failed > 0) " · 失败 $failed 条" else "")
    }

    private fun mergeRefreshedFields(target: JSONObject, incoming: JSONObject, protectedKeys: Set<String>, stateLabel: String) {
        val keys = incoming.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k in protectedKeys) continue
            if (k == "author" && target.has(k) && incoming.optString(k) == "未识别博主") continue
            val v = incoming.opt(k)
            if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty()) {
                target.put(k, v)
            }
        }
        // Clear stale importImage.* override if we refreshed to canonical cover/avatar file
        if (incoming.has("cover")) target.remove("importImage.cover")
        target.put("observed", System.currentTimeMillis())
        target.put("state", stateLabel)
    }

    fun likeRankForCreator(item: MaterialItem): String {
        if (!item.hasKnownCreator || item.likes < 0L) return "—"
        val peers = _state.value.allWorks.filter { it.creatorKey == item.creatorKey && it.likes >= 0L }
        if (peers.size < 2) return "—"
        val higher = peers.count { it.likes > item.likes }
        return "第 ${higher + 1} / ${peers.size}"
    }

    @Synchronized
    fun recordWork(key: String, data: JSONObject, stateLabel: String) {
        val existing = runCatching { JSONObject(prefs.getString(PREFIX_WORK + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        val keys = data.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "author" && existing.has(k) && data.optString(k) == "未识别博主") continue
            val v = data.opt(k)
            if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty()) existing.put(k, v)
        }
        existing.put("observed", System.currentTimeMillis())
        existing.put("state", stateLabel)
        check(prefs.edit().putString(PREFIX_WORK + key, existing.toString()).commit())
        syncState.touch(listOf(key),"publicRev")
    }

    internal fun activeTransfer(key:String)=downloads.jobs.value.values.any {
        it.key==key && (it.phase==DownloadPhase.RUNNING || it.phase==DownloadPhase.PUBLISHING)
    }
    internal fun publishDownload(id:String,key:String,info:JSONObject)=synchronized(downloads) {
        synchronized(this) {
            imports.requireReady()
            if(itemByKey(key)?.hasCompleteOriginal()==true || state.value.trash.any{it.key==key}) {
                DownloadFiles(mediaRoot,id).discardStage()
                downloads.complete(id,key)
            } else downloads.publish(id,key,info)
        }
    }

    // Final media references, work metadata and removal of both queue records commit together.
    @Synchronized
    private fun commitDownloadEdit(edit: DownloadEdit) {
        val writer = prefs.edit()
        for (job in edit.put) {
            check(!_state.value.trash.any { it.key == job.key }) { "请先从回收站恢复这条作品" }
        }
        var refresh = false
        val pending = prefs.getStringSet("pendingShortLinks", emptySet()).orEmpty().toMutableSet()
        for (id in edit.remove) {
            writer.remove(PREFIX_DOWNLOAD + id)
            // Dismissal, duplicate resolution and profile completion retire the
            // anonymous link too. A replacement retry re-adds it below.
            val previous = downloads.jobs.value[id]
            if (previous != null && previous.key.isEmpty() && pending.remove(previous.link)) refresh = true
        }
        for (job in edit.put) {
            writer.putString(PREFIX_DOWNLOAD + job.id, job.encode())
            val previous = downloads.jobs.value[job.id]
            if (job.key.isEmpty() && previous == null && MaterialWorkTable.shortPath(job.link) != null) {
                if (pending.add(job.link)) refresh = true
            }
            if(job.key.isNotEmpty() && job.origin.isNotEmpty() && downloads.jobs.value[job.id]?.key != job.key) {
                val flags=JSONObject(prefs.getString("personal:"+job.key,"{}")!!)
                Origins.attach(flags,JSONObject(job.origin))
                writer.putString("personal:"+job.key,flags.toString())
                refresh=true
            }
            val name = PREFIX_WORK + job.key
            if (job.key.isBlank() || previous?.key == job.key) continue
            val short = job.xhsShare ?: previous?.takeIf { it.key.isEmpty() }?.link
                ?.let { MaterialWorkTable.shortPath(it, MaterialSite.fromCode(job.platform)) }
            if (short != null || (!prefs.contains(name) && !prefs.contains(PREFIX_ITEM + job.key))) {
                val row = JSONObject(prefs.getString(name, "{}")!!)
                if (!row.has("url")) row.put("url", job.link)
                if (!row.has("observed")) row.put("observed", System.currentTimeMillis())
                if (short != null) {
                    pending.remove(short)
                    row.put("shareLink", short)
                }
                if (job.link.contains("/note/")) row.put("mediaType", "图集")
                writer.putString(name, row.toString())
                refresh = true
            }
        }
        if (pending != prefs.getStringSet("pendingShortLinks", emptySet())) writer.putStringSet("pendingShortLinks", pending)
        val key = edit.clearPending
        if (key.isNotBlank()) {
            writer.remove(PREFIX_QUEUE + key)
            refresh = true
        }
        edit.publish?.let { data ->
            require(key.isNotBlank())
            check(Thread.holdsLock(downloads) && state.value.trash.none {it.key==key})
            val current = itemByKey(key)
            check(current?.hasCompleteOriginal()!=true || current.row.optString("file")==data.optString("file") && current.row.optJSONArray("album")?.toString()==data.optJSONArray("album")?.toString())
            val personal = JSONObject(prefs.getString("personal:$key", "{}")!!)
            restoreOriginalFlags(key, personal)
            if (data.optString("cover").isNotEmpty()) personal.remove("noCover")
            writer.putString("personal:$key", personal.toString())
            val work = JSONObject(prefs.getString(PREFIX_WORK + key, "{}") ?: "{}")
            val item = JSONObject(prefs.getString(PREFIX_ITEM + key, "{}") ?: "{}")
            for (row in listOf(work, item)) {
                for (field in listOf("file", "album", "sha256", "duration", "width", "height")) row.remove(field)
                for (field in data.keys()) {
                    if (field == "author" && row.has(field) && data.optString(field) == "未识别博主") continue
                    row.put(field, data.get(field))
                }
                row.put("state", "已下载")
            }
            writer.putString(PREFIX_ITEM + key, item.toString())
            writer.putString(PREFIX_WORK + key, work.put("observed", System.currentTimeMillis()).toString())
        }
        val next = ledger.value.edited(downloads.jobs.value,edit)
        if (next !== ledger.value) writer.putString(TaskLedger.KEY,next.encode())
        if (!writer.commit()) throw MaterialReasonException("无法保存下载记录，请检查存储空间")
        ledger.value = next
        if (refresh) reload()
    }

    @Synchronized
    fun recordAudio(key: String, publicUri: String, localPath: String) {
        val existing = runCatching { JSONObject(prefs.getString(PREFIX_ITEM + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        existing.put("audio", publicUri).put("audioPath", localPath)
        val work=JSONObject(prefs.getString(PREFIX_WORK+key,"{}")!!).put("audio",publicUri).put("state","已下载").put("observed",System.currentTimeMillis())
        check(prefs.edit().putString(PREFIX_ITEM+key,existing.toString()).putString(PREFIX_WORK+key,work.toString()).commit())
        syncState.touch(listOf(key),"publicRev")
        reload()
    }

    data class ImportPreview(
        val parsed: MaterialWorkTable.ParsedWorkList,
        val added: Int,
        val updated: Int,
        val alreadyLocal: Int,
        val missingCount: Int,
        val inTrash: Int,
    )

    fun previewImport(parsed: MaterialWorkTable.ParsedWorkList): ImportPreview {
        val snapshot = _state.value
        val byKey = snapshot.allWorks.associateBy { it.key }
        val blocked = snapshot.trash.mapTo(hashSetOf()) { it.key }
        var inTrash = 0
        var added = 0
        var updated = 0
        var alreadyLocal = 0
        var missing = 0
        for ((key, _) in parsed.items) {
            if (key in blocked) {
                inTrash++
                continue
            }
            val cur = byKey[key]
            if (cur == null) {
                added++
                missing++
            } else {
                updated++
                if (cur.downloaded) alreadyLocal++ else missing++
            }
        }
        return ImportPreview(parsed, added, updated, alreadyLocal, missing + parsed.pendingLinks.size, inTrash)
    }

    @Synchronized
    fun commitImport(parsed: MaterialWorkTable.ParsedWorkList, queueMissing: Boolean): List<String> {
        imports.requireReady()
        val byKey = _state.value.allWorks.associateBy { it.key }
        val queued = ArrayList<String>()
        val editor = prefs.edit()
        if (parsed.pendingLinks.isNotEmpty()) {
            savePendingLinks(editor, parsed.pendingLinks)
            if (queueMissing) queued.addAll(parsed.pendingLinks)
        }
        val file=MessageDigest.getInstance("SHA-256").apply {
            for ((key,record) in parsed.items) {
                update(key.toByteArray());update(record.toString().toByteArray())
                update(parsed.origins[key].toString().toByteArray())
            }
        }.digest().joinToString("") { "%02x".format(it) }
        for ((key, incoming) in parsed.items) {
            if (_state.value.trash.any { it.key == key }) continue
            val cur = byKey[key]
            val personal=JSONObject(cur?.personal?.toString() ?: "{}")
            for(src in parsed.origins[key].orEmpty().ifEmpty { listOf(JSONObject()) }){
                val source=Origins.clean(src).put("file",file)
                if (!source.has("batch")) source.put("batch",file)
                Origins.attach(personal,source)
            }
            editor.putString("personal:$key",personal.toString())
            val merged = JSONObject(cur?.row?.toString() ?: "{}")
            merged.put("sourceSnapshot", incoming)
            val importUrl = MaterialWorkTable.importLink(cur?.row, incoming)
            if (importUrl.isNotBlank()) merged.put("url", importUrl)
            MaterialWorkTable.shareLink(incoming)?.let { merged.put("shareLink", it) }
            val keys = incoming.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k == "state") continue
                val v = incoming.opt(k)
                if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty() && !merged.has(k)) {
                    merged.put(k, v)
                }
            }
            val downloaded = cur?.downloaded == true
            merged.put("state", if (downloaded) "已下载" else "仅清单")
            merged.put("observed", System.currentTimeMillis())
            editor.putString(PREFIX_WORK + key, merged.toString())
            if (key.startsWith("KS-") && importUrl.startsWith("https://v.m.chenzhongtech.com/fw/")) {
                prefs.getString(PREFIX_ITEM + key, null)?.let { raw ->
                    editor.putString(PREFIX_ITEM + key, JSONObject(raw).put("url", importUrl).toString())
                }
                if (!downloaded && prefs.contains(PREFIX_QUEUE + key)) editor.putString(PREFIX_QUEUE + key, importUrl)
            }
            if (queueMissing && !downloaded) {
                val url = importUrl
                if (url.isNotEmpty()) {
                    editor.putString(PREFIX_QUEUE + key, url)
                    queued.add(key)
                }
            }
        }
        commitImported(editor)
        return queued
    }

    @Synchronized
    fun enqueueMissingKeys(keys: List<String>) {
        val editor = prefs.edit()
        for (k in keys) {
            val item = itemByKey(k) ?: continue
            if (item.downloaded) continue
            val url = MaterialWorkTable.cleanWorkUrl(item.row)
            if (url.isNotEmpty()) editor.putString(PREFIX_QUEUE + k, url)
        }
        editor.apply()
        reload()
    }

    fun pendingQueueKeys(): List<String> =
        prefs.all.keys.filter { it.startsWith(PREFIX_QUEUE) }.map { it.removePrefix(PREFIX_QUEUE) }.filter {
            val flags = prefs.getString("personal:$it", null) ?: return@filter true
            val personal = JSONObject(flags)
            !personal.has("trashed") && !personal.has("noMedia") && !personal.has("offline")
        }

    fun pendingUrlForKey(key: String): String = prefs.getString(PREFIX_QUEUE + key, "").orEmpty()

    fun dequeueKey(key: String) {
        prefs.edit().remove(PREFIX_QUEUE + key).apply()
        reload()
    }

    fun updateTransferStatus(busy: Boolean, text: String, progress: Int = -1, result: String? = null, browserRetry: String? = null) {
        _state.update {
            it.copy(
                busy = busy,
                statusText = text,
                progressPercent = progress,
                lastResult = result ?: it.lastResult,
                browserRetry = browserRetry,
            )
        }
    }

    fun setOverlayActive(active: Boolean) {
        _state.update { it.copy(overlayActive = active) }
    }

    fun setPendingProfile(url: String?) {
        _state.update { it.copy(pendingProfileUrl = url) }
    }

    /** Builds a temporary share file under cache/shared-lists, cleans stale (>24h) files, and returns a share chooser Intent. */
    fun buildShareChooserIntent(rows: List<JSONObject>, asZip: Boolean, chooserTitle: String): Intent {
        val dir = File(context.cacheDir, "shared-lists").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 86_400_000L
        dir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }
        val name = "BK-CUT-${if (asZip) "清单" else "作品表"}-${rows.size}条-${MaterialDiagnostics.token()}.${if (asZip) "zip" else "csv"}"
        val file = File(dir, name)
        MaterialWorkTable.writeSharePackage(rows, file, asZip)
        val mime = if (asZip) "application/zip" else "text/csv"
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri(file.name, uri) }
        return Intent.createChooser(send, chooserTitle).apply {
            // Exclude BK CUT's own MainActivity to prevent self-import loop
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun readClipboardText(): String {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0).text?.toString().orEmpty()
    }

    fun writeThumbnailFromVideo(videoFile: File, target: File) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val bmp = retriever.getFrameAtTime(500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.frameAtTime
                ?: return
            saveScaledJpeg(bmp, target, 480)
            bmp.recycle()
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun writeThumbnailFromImage(imageFile: File, target: File) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(imageFile.absolutePath, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight).coerceAtLeast(1)
            val sample = (maxDim / 480).coerceAtLeast(1)
            val bmp = BitmapFactory.decodeFile(imageFile.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return
            saveScaledJpeg(bmp, target, 480)
            bmp.recycle()
        }
    }

    private fun saveScaledJpeg(bmp: Bitmap, target: File, maxEdge: Int) {
        val scale = maxEdge.toFloat() / maxOf(bmp.width, bmp.height).coerceAtLeast(1)
        val outBmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        } else bmp
        FileOutputStream(target).use { outBmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        if (outBmp !== bmp) outBmp.recycle()
    }

    /** Local rule-based study draft extraction (no network or transcription required). */
    fun generateLocalStudyDraft(source: String): String {
        val clean = source.replace(Regex("https?://\\S+|#[^#\\s]+"), " ").trim().ifEmpty { source }
        val lines = clean.split(Regex("(?<=[。！？!?])\\s*|\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val first = lines.firstOrNull() ?: clean
        val last = if (lines.size > 1) lines.last() else ""
        val hook = when {
            first.endsWith("？") || first.endsWith("?") -> "提问"
            first.any { it.isDigit() } -> "数字"
            else -> "陈述"
        }
        val sb = StringBuilder()
        sb.append("开场 · ").append(hook).append("\n「").append(first).append("」\n\n")
        if (lines.size > 2) {
            sb.append("展开\n").append(lines.subList(1, lines.size - 1).joinToString("\n")).append("\n\n")
        }
        if (last.isNotEmpty()) {
            sb.append("收尾\n「").append(last).append("」\n\n")
        }
        val topicRaw = first.replaceFirst(Regex("[。！？!?，,；;]+$"), "").trim()
        val topic = if (topicRaw.length > 48) topicRaw.take(48) + "…" else topicRaw
        sb.append("换个角度讲\n")
        sb.append(
            when (hook) {
                "提问" -> "如果换成你，你会怎么回答「$topic」？先别急着下结论，把条件换一换，看看答案会不会变。"
                "数字" -> "「$topic」，这个数字是怎么算出来的？把前提和过程拆开，看看换个条件还成不成立。"
                else -> "「$topic」，放到你身上也成立吗？从一个具体场景说起，看看什么情况下值得试，什么情况下要换办法。"
            },
        )
        return sb.toString()
    }

    companion object {
        private const val PREFS_INDEX = "bkcut-material-index"
        private const val PREFS_STUDY = "bkcut-material-study"
        private const val PREFS_FAV = "bkcut-material-favorites"
        private const val PREFIX_WORK = "work:"
        private const val PREFIX_ITEM = "item:"
        private const val PREFIX_DOWNLOAD = "download:"
        private const val PREFIX_QUEUE = "queue:"
    }
}

// Serialized by the store. After commit(false) SharedPreferences may still
// expose unflushed changes. Only a fresh process can trust disk state again.
internal class ImportGuard {
    var ready = true
        private set

    fun requireReady() = check(ready) { "上次导入未完成，请检查剩余空间并重启应用后再试" }

    fun commit(index: () -> Boolean, finish: () -> Unit, refresh: () -> Unit) {
        requireReady()
        ready = false
        try {
            check(index()) { "索引未写入，请检查剩余空间并重启应用" }
            finish()
        } finally {
            refresh()
        }
        ready = true
    }
}

// The index and pending private edits share one SharedPreferences transaction.
// A process death after either secondary commit leaves a replayable receipt.
// Private edits are suspended after failures until startup finishes replay.
internal object ImportJournal {
    // Older v1 builds reject this temporary group stamp. Clear it only in
    // the same durable edit that acknowledges the last private fields.
    const val STAMP = "__bkcut_workbench_format__"
    const val PENDING = -101
    const val DRAFT = "importDraft.v1:"
    const val STAR = "importStar.v1:"

    fun replay(
        entries: Map<String, *>,
        writeDrafts: (Map<String, String>) -> Boolean,
        writeStars: (Map<String, Boolean>) -> Boolean,
        acknowledge: (Set<String>) -> Boolean,
    ) {
        val drafts = mutableMapOf<String, String>()
        val stars = mutableMapOf<String, Boolean>()
        val receipt = mutableSetOf<String>()
        for ((name, value) in entries) {
            if (!name.startsWith(DRAFT) && !name.startsWith(STAR)) continue
            val key = name.substringAfter(':')
            check(key.isNotBlank() && key != "__bkcut_workbench_format__")
            check("work:$key" in entries || "item:$key" in entries)
            if (name.startsWith(DRAFT)) drafts[key] = value as String
            else stars[key] = value as Boolean
            receipt.add(name)
        }
        if (receipt.isEmpty() && entries[STAMP] != PENDING) return
        check((drafts.isEmpty() || writeDrafts(drafts)) &&
            (stars.isEmpty() || writeStars(stars)) && acknowledge(receipt)) {
            "私人信息保存未完成，请检查剩余空间并重启以恢复"
        }
    }

    fun finish(index: SharedPreferences, study: SharedPreferences, favorites: SharedPreferences) {
        replay(index.all,
            { rows -> study.edit().apply { rows.forEach { (key, value) -> putString(key, value) } }.commit() },
            { rows -> favorites.edit().apply { rows.forEach { (key, value) -> putBoolean(key, value) } }.commit() },
            { names -> index.edit().putInt(STAMP, 1).apply { names.forEach { remove(it) } }.commit() },
        )
    }
}
