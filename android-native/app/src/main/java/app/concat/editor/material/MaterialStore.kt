// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class MaterialLibraryUi(
    val allWorks: List<MaterialItem> = emptyList(),
    val downloadedWorks: List<MaterialItem> = emptyList(),
    val extractedAudios: List<MaterialItem> = emptyList(),
    val favorites: List<MaterialItem> = emptyList(),
    val pendingQueueKeys: List<String> = emptyList(),
    val busy: Boolean = false,
    val backfillRunning: Boolean = false,
    val backfillPausing: Boolean = false,
    val progressPercent: Int = -1,
    val statusText: String = "",
    val lastResult: String = "",
    val overlayActive: Boolean = false,
    val pendingProfileUrl: String? = null,
    val totalBytes: Long = 0L,
)

/**
 * Process-wide reactive repository for BK CUT's native Material Library.
 * Keeps large downloaded media outside ProfileTransferActivity's 8 GiB archive directory,
 * while persisting 40-column metadata, favorites, private study drafts and backfill queue cleanly.
 */
class MaterialStore(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_INDEX, Context.MODE_PRIVATE)
    private val studyPrefs: SharedPreferences = context.getSharedPreferences(PREFS_STUDY, Context.MODE_PRIVATE)
    private val favPrefs: SharedPreferences = context.getSharedPreferences(PREFS_FAV, Context.MODE_PRIVATE)

    val mediaRoot: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "bkcut-materials")
            .apply { mkdirs() }

    val audioMirrorDir: File
        get() = File(mediaRoot, "audio").apply { mkdirs() }

    private val _state = MutableStateFlow(MaterialLibraryUi())
    val state: StateFlow<MaterialLibraryUi> = _state

    init {
        MaterialDiagnostics.init(context)
        reload()
    }

    fun reload() {
        val dir = mediaRoot
        val allEntries = prefs.all
        val keys = LinkedHashSet<String>()
        for (k in allEntries.keys) {
            if (k.startsWith(PREFIX_WORK)) keys.add(k.removePrefix(PREFIX_WORK))
            else if (k.startsWith(PREFIX_ITEM)) keys.add(k.removePrefix(PREFIX_ITEM))
        }
        val items = ArrayList<MaterialItem>()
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
                val v = itemJson.opt(ik)
                if (v != null && v != JSONObject.NULL && v.toString().isNotEmpty()) merged.put(ik, v)
            }
            merged.put("site", site.labelZh)
            merged.put("id", workId)

            val videoFile = itemJson.optString("file").takeIf { it.isNotEmpty() }?.let { File(dir, it) }
                ?.takeIf { it.isFile && it.length() > 0L }
            val albumArr = itemJson.optJSONArray("album")
            val albumFiles = ArrayList<File>()
            if (albumArr != null) {
                for (i in 0 until albumArr.length()) {
                    val fn = albumArr.optJSONObject(i)?.optString("file") ?: albumArr.optString(i)
                    if (fn.isNotEmpty()) {
                        val f = File(dir, fn)
                        if (f.isFile && f.length() > 0L) albumFiles.add(f)
                    }
                }
            }
            val downloaded = videoFile != null || (albumArr != null && albumArr.length() > 0 && albumFiles.size == albumArr.length())
            merged.put("state", if (downloaded) "已下载" else "仅清单")
            val thumb = File(dir, "$key.thumb").takeIf { it.isFile }
            val cover = File(dir, "$key.cover").takeIf { it.isFile }
            val avatar = File(dir, "$key.avatar").takeIf { it.isFile }
            val fav = favPrefs.getBoolean(key, false)
            val draft = studyPrefs.getString(key, "").orEmpty()
            if (videoFile != null) bytesSum += videoFile.length()
            albumFiles.forEach { bytesSum += it.length() }

            items.add(
                MaterialItem(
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
                downloadedWorks = downloaded,
                extractedAudios = audios,
                favorites = favs,
                pendingQueueKeys = pending,
                totalBytes = bytesSum,
            )
        }
    }

    fun itemByKey(key: String): MaterialItem? = _state.value.allWorks.firstOrNull { it.key == key }

    fun toggleFavorite(key: String) {
        val next = !favPrefs.getBoolean(key, false)
        if (next) favPrefs.edit().putBoolean(key, true).apply()
        else favPrefs.edit().remove(key).apply()
        reload()
    }

    fun saveStudyDraft(key: String, text: String) {
        val clean = text.take(20_000)
        if (clean.isBlank()) studyPrefs.edit().remove(key).apply()
        else studyPrefs.edit().putString(key, clean).apply()
        reload()
    }

    fun allStudyDrafts(): List<Pair<MaterialItem, String>> =
        _state.value.allWorks.filter { it.studyDraft.isNotBlank() }.map { it to it.studyDraft }

    fun creatorWorks(creatorKey: String, sortByLikes: Boolean): List<MaterialItem> {
        val list = _state.value.downloadedWorks.filter { it.creatorKey == creatorKey }
        return if (sortByLikes) list.sortedByDescending { it.likes } else list.sortedByDescending { it.savedAt }
    }

    fun likeRankForCreator(item: MaterialItem): String {
        if (!item.hasKnownCreator || item.likes < 0L) return "—"
        val peers = _state.value.downloadedWorks.filter { it.creatorKey == item.creatorKey && it.likes >= 0L }
        if (peers.size < 2) return "—"
        val higher = peers.count { it.likes > item.likes }
        return "第 ${higher + 1} / ${peers.size}"
    }

    fun deleteWork(key: String) {
        val item = itemByKey(key)
        item?.localFile?.delete()
        item?.albumFiles?.forEach { it.delete() }
        item?.thumbFile?.delete()
        item?.coverFile?.delete()
        item?.avatarFile?.delete()
        if (!item?.audioLocalPath.isNullOrEmpty()) File(item!!.audioLocalPath).delete()
        prefs.edit().remove(PREFIX_ITEM + key).remove(PREFIX_WORK + key).remove(PREFIX_QUEUE + key).apply()
        favPrefs.edit().remove(key).apply()
        studyPrefs.edit().remove(key).apply()
        reload()
    }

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
        prefs.edit().putString(PREFIX_WORK + key, existing.toString()).apply()
    }

    fun recordDownloadedItem(key: String, data: JSONObject) {
        val existing = runCatching { JSONObject(prefs.getString(PREFIX_ITEM + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        // A work can change between video and album; do not retain the old media reference.
        if (data.has("album")) existing.remove("file")
        if (data.has("file")) existing.remove("album")
        val keys = data.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = data.opt(k)
            if (v != null && v != JSONObject.NULL) existing.put(k, v)
        }
        val saved = prefs.edit()
            .putString(PREFIX_ITEM + key, existing.toString())
            .remove(PREFIX_QUEUE + key)
            .commit()
        check(saved) { "无法保存素材索引" }
        recordWork(key, existing, "已下载")
        reload()
    }

    fun recordAudio(key: String, publicUri: String, localPath: String) {
        val existing = runCatching { JSONObject(prefs.getString(PREFIX_ITEM + key, "{}") ?: "{}") }.getOrDefault(JSONObject())
        existing.put("audio", publicUri).put("audioPath", localPath)
        prefs.edit().putString(PREFIX_ITEM + key, existing.toString()).apply()
        recordWork(key, JSONObject().put("audio", publicUri), "已下载")
        reload()
    }

    data class ImportPreview(
        val parsed: MaterialWorkTable.ParsedWorkList,
        val added: Int,
        val updated: Int,
        val alreadyLocal: Int,
        val missingCount: Int,
    )

    fun previewImport(parsed: MaterialWorkTable.ParsedWorkList): ImportPreview {
        val byKey = _state.value.allWorks.associateBy { it.key }
        var added = 0
        var updated = 0
        var alreadyLocal = 0
        var missing = 0
        for ((key, _) in parsed.items) {
            val cur = byKey[key]
            if (cur == null) {
                added++
                missing++
            } else {
                updated++
                if (cur.downloaded) alreadyLocal++ else missing++
            }
        }
        return ImportPreview(parsed, added, updated, alreadyLocal, missing)
    }

    fun commitImport(parsed: MaterialWorkTable.ParsedWorkList, queueMissing: Boolean): List<String> {
        val byKey = _state.value.allWorks.associateBy { it.key }
        val queued = ArrayList<String>()
        val editor = prefs.edit()
        for ((key, incoming) in parsed.items) {
            val cur = byKey[key]
            val merged = JSONObject(cur?.row?.toString() ?: "{}")
            merged.put("sourceSnapshot", incoming)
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
            if (queueMissing && !downloaded) {
                val url = MaterialWorkTable.cleanWorkUrl(incoming)
                if (url.isNotEmpty()) {
                    editor.putString(PREFIX_QUEUE + key, url)
                    queued.add(key)
                }
            }
        }
        editor.apply()
        reload()
        return queued
    }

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
        prefs.all.keys.filter { it.startsWith(PREFIX_QUEUE) }.map { it.removePrefix(PREFIX_QUEUE) }

    fun pendingUrlForKey(key: String): String = prefs.getString(PREFIX_QUEUE + key, "").orEmpty()

    fun dequeueKey(key: String) {
        prefs.edit().remove(PREFIX_QUEUE + key).apply()
        reload()
    }

    fun updateTransferStatus(busy: Boolean, text: String, progress: Int = -1, result: String? = null) {
        _state.update {
            it.copy(
                busy = busy,
                statusText = text,
                progressPercent = progress,
                lastResult = result ?: it.lastResult,
            )
        }
    }

    fun updateBackfillState(running: Boolean, pausing: Boolean) {
        _state.update { it.copy(backfillRunning = running, backfillPausing = running && pausing) }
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
        private const val PREFIX_QUEUE = "queue:"
    }
}
