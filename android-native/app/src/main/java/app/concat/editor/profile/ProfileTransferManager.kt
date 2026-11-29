// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

sealed class ProfileStartupResult {
    data class Ready(val config: File, val data: File) : ProfileStartupResult()
    data class RecoveryRequired(val code: String, val canCancel: Boolean, val reviewRequired: Boolean) : ProfileStartupResult()
}

/** No operation can touch a database after a Ready result in this process. */
class ProfileTransferManager(private val context: Context) {
    private val app = context.applicationContext
    private val gate = Any()
    private val process = ProfileProcessGate<ProfileStartupResult>()
    private var lastFailure: ProfileStartupResult.RecoveryRequired? = null
    private val files get() = app.filesDir.canonicalFile.toPath()
    private val root get() = ProfileArchive.childDirectory(files, "bkcut-profile-transfer-v1")
    private val registry get() = ProfileArchive.childDirectory(root, "profiles")
    private val jobs get() = ProfileArchive.childDirectory(root, "jobs")
    private val profiles get() = ProfileArchive.childDirectory(files, "bkcut-profiles-v1")
    private val prefs get() = app.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)
    private val languages by lazy {
        val document = app.assets.open("bkcut-locales/index.json").bufferedReader().use { JSONObject(it.readText()) }
        document.keys().asSequence().toSet()
    }
    private val languageStore = object : ProfileLedger.Languages {
        override fun read(): String = (prefs.getString("language", "zh-Hans") ?: "zh-Hans")
            .also { if (it !in languages) throw Failure("InvalidLanguage") }
        override fun write(language: String) {
            if (language !in languages || !prefs.edit().putString("language", language).commit()) {
                throw Failure("LanguageWriteFailed")
            }
        }
    }
    private class Failure(val code: String) : IOException(code)
    fun failureCode(error: Throwable): String = when (error) {
        is Failure -> error.code
        is ProfilePublication.Failure -> error.code
        is UnsatisfiedLinkError -> "NativeUpgradeRequired"
        is SecurityException -> "DocumentPermissionRequired"
        else -> "TransferIoFailed"
    }
    private fun logFailure(operation: String, stage: String, code: String) {
        // All emitted values are from closed sets. Never log a Throwable,
        // request, provider URI, path, profile identity, or source contents.
        val safeOperation = when (operation) {
            "startup", "backup", "protocol", "snapshot", "verify_backup", "verify_snapshot",
            "import", "verify_import", "check_selection", "verify_selection", "install" -> operation
            else -> "unknown"
        }
        val safeStage = when (stage) {
            "native", "control", "protocol", "read_control", "pending", "selection", "install",
            "workspace", "snapshot", "verify_snapshot", "archive", "persist", "publish" -> stage
            else -> "unknown"
        }
        val safeCode = when (code) {
            "InvalidPlan", "SourceBusy", "SourceChanged", "InvalidSettings", "InvalidConnections",
            "InvalidSession", "InconsistentReferences", "UnsupportedSchema", "DestinationExists",
            "LinkedOrUnsupported", "Cancelled", "Io", "PlatformUnsupported", "InvalidRequest",
            "UnsupportedProtocol", "PrivateRootUnavailable", "UnsafePath", "ProfileReceiptChanged",
            "UnsupportedSnapshot", "RestartRequired", "InternalFailure", "NativeUpgradeRequired",
            "DocumentPermissionRequired", "DocumentReadFailed", "DocumentReadbackFailed",
            "DocumentWriteFailed", "BackupDestinationChanged", "LocalArchiveChanged",
            "InvalidControlRecord", "UnsafeControlPath", "TransferBusy", "TransferIoFailed",
            "InvalidLanguage", "LanguageWriteFailed" -> code
            else -> "UnclassifiedFailure"
        }
        // Diagnostics must not replace the original failure or recovery path.
        try { Log.w("BKCutProfileTransfer", "operation=$safeOperation stage=$safeStage code=$safeCode") }
        catch (_: Throwable) { }
    }

    private fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) throw Failure("UnsafeControlPath")
            Os.fsync(descriptor)
        } finally { Os.close(descriptor) }
    }
    private fun atomicFile(parent: java.nio.file.Path, name: String): AtomicFile {
        ProfileArchive.safeDirectory(parent)
        val path = parent.resolve(name)
        for (suffix in listOf("", ".bak", ".new")) {
            val candidate = parent.resolve(name + suffix)
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                val attr = Files.readAttributes(candidate, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attr.isRegularFile || attr.isSymbolicLink) throw Failure("UnsafeControlPath")
            }
        }
        return AtomicFile(path.toFile())
    }
    private fun readState(): ProfileLedger.State {
        val file = atomicFile(root, "state.bin")
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
            return ProfileLedger.State.initial(languageStore.read())
        }
        file.openRead().use { input ->
            val bytes = input.readBytesBounded(131072)
            return ProfileLedger.decode(bytes)
        }
    }
    private fun writeState(state: ProfileLedger.State) {
        val file = atomicFile(root, "state.bin")
        val stream = file.startWrite()
        try {
            stream.write(ProfileLedger.encode(state)); stream.fd.sync(); file.finishWrite(stream)
            syncDirectory(root.toFile())
        } catch (error: Throwable) { file.failWrite(stream); throw error }
    }
    private val store = object : ProfileLedger.Store {
        override fun read() = readState()
        override fun write(state: ProfileLedger.State) = writeState(state)
    }
    private fun <T> controlled(block: () -> T): T = synchronized(gate) {
        // Acquire the in-process lock before opening ANY descriptor for this control lock.
        // Closing a competing same-process descriptor must not drop a POSIX record lock.
        val path = root.resolve("control.lock")
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createFile(path) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val lock = channel.tryLock() ?: throw Failure("TransferBusy")
            try { block() } finally { lock.release() }
        }
    }
    private fun native(command: String, fields: JSONObject = JSONObject()): JSONObject {
        try {
            fields.put("command", command).put("version", 1)
            val result = JSONObject(ProfileNativeBridge.transact(fields.toString()))
            if (!result.optBoolean("ok")) throw Failure(result.optString("code", "NativeFailure"))
            return result
        } catch (error: Throwable) {
            logFailure(command, "native", failureCode(error))
            throw error
        }
    }
    private fun selectionJson(selection: ProfileLedger.Selection) = JSONObject()
        .put("id", selection.id).put("namespace", selection.namespace).put("receipt", selection.receipt)
    private fun checkSelection(selection: ProfileLedger.Selection) {
        if (selection.language !in languages) throw Failure("InvalidLanguage")
        native(if (selection.id != "base" && !wasUsed(selection)) "verify_selection" else "check_selection",
            JSONObject().put("selection", selectionJson(selection)))
    }
    private fun jobDirectory(job: ProfileLedger.Job) = ProfileArchive.childDirectory(jobs, job.id)
    private fun uuid() = UUID.randomUUID().toString().replace("-", "")

    /** Called AFTER ConcatNative.init and BEFORE locale lazy loading or engine creation. */
    suspend fun prepareStartup(): ProfileStartupResult = withContext(Dispatchers.IO) {
        process.ready()?.let { return@withContext it }
        var stage = "control"
        try {
            process.prepare({ controlled {
                stage = "protocol"
                native("protocol")
                stage = "read_control"
                var state = readState()
                val job = state.pending
                if (job != null) {
                    stage = "pending"
                    when (job.phase) {
                        ProfileLedger.Phase.CANCELLING -> ProfileLedger.cancel(store, languageStore)
                        ProfileLedger.Phase.APPLYING -> ProfileLedger.finishApply(store, languageStore, ::checkSelection)
                        ProfileLedger.Phase.REVIEW -> return@controlled recovery("ReviewRequired", true, true)
                        ProfileLedger.Phase.BACKUP_READY -> publishBackup(job)
                        ProfileLedger.Phase.PUBLISHING -> recoverBackupPublication(job)
                        ProfileLedger.Phase.QUEUED -> when (job.kind) {
                            ProfileLedger.Kind.BACKUP -> performBackup(job)
                            ProfileLedger.Kind.IMPORT -> {
                                performImport(job)
                                return@controlled recovery("ReviewRequired", true, true)
                            }
                            ProfileLedger.Kind.ACTIVATE, ProfileLedger.Kind.ROLLBACK -> {
                                ProfileLedger.beginApply(store, languageStore, ::checkSelection)
                                ProfileLedger.finishApply(store, languageStore, ::checkSelection)
                            }
                        }
                    }
                    releaseOwnedGrants(job)
                }
                state = readState()
                stage = "selection"
                checkSelection(state.active)
                markUsed(state.active)
                stage = "install"
                val installed = native("install", JSONObject().put("selection", selectionJson(state.active)))
                val selected = ProfileStartupResult.Ready(File(installed.getString("config")), File(installed.getString("data")))
                lastFailure = null
                selected
            } }, { it is ProfileStartupResult.Ready })
        } catch (error: Throwable) {
            logFailure("startup", stage, failureCode(error))
            // No engine access and no automatic deletion. A malformed control record has
            // no safe implicit cancel operation; the independent recovery screen remains available.
            val canCancel = try { controlled { readState().pending != null } } catch (_: Throwable) { false }
            recovery(failureCode(error), canCancel, false)
        }
    }
    private fun recovery(code: String, canCancel: Boolean, review: Boolean) =
        ProfileStartupResult.RecoveryRequired(code, canCancel, review).also { lastFailure = it }

    fun selectedForEngine(): ProfileStartupResult.Ready = synchronized(gate) {
        process.ready() as? ProfileStartupResult.Ready ?: throw IllegalStateException("Profile startup must complete before creating the engine")
    }
    fun hasStarted(): Boolean = process.ready() is ProfileStartupResult.Ready
    fun startupAttempted(): Boolean = process.ready() != null || lastFailure != null

    data class Status(val pending: Boolean, val review: Boolean, val canCancel: Boolean,
        val backupPending: Boolean, val previous: Boolean, val result: String, val error: String?, val activeId: String,
        val candidates: List<ProfileLedger.Selection>, val files: Int, val bytes: Long,
        val connections: Int, val externalProjects: Int)

    suspend fun status(): Status = withContext(Dispatchers.IO) {
        controlled {
            val s = readState()
            val target = s.pending?.target
            val summary = target?.takeIf { s.pending.phase == ProfileLedger.Phase.REVIEW }?.let { receipt(it.id) }
            Status(s.pending != null, s.pending?.phase == ProfileLedger.Phase.REVIEW, s.pending != null,
                s.pending?.kind == ProfileLedger.Kind.BACKUP, s.previous != null, s.lastResult, lastFailure?.code, s.active.id, candidates(),
                summary?.getJSONArray("files")?.length() ?: 0,
                summary?.getJSONArray("files")?.let { a -> (0 until a.length()).sumOf { a.getJSONObject(it).getLong("bytes") } } ?: 0,
                summary?.getJSONArray("credentials")?.length() ?: 0,
                summary?.getJSONArray("project_paths")?.length() ?: 0)
        }
    }
    private fun receipt(id: String): JSONObject = JSONObject(String(ProfileArchive.boundedRead(
        profiles.resolve(id).resolve(ProfileArchive.RECEIPT), 8 * 1024 * 1024), Charsets.UTF_8))
    private fun writeRegistration(name: String, bytes: ByteArray) {
        val file = atomicFile(registry, name)
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            val prior = file.openRead().use { it.readBytesBounded(131072) }
            if (!prior.contentEquals(bytes)) throw Failure("ProfileIdentityConflict")
            return
        }
        val out = file.startWrite()
        try { out.write(bytes); out.fd.sync(); file.finishWrite(out); syncDirectory(registry.toFile()) }
        catch (error: Throwable) { file.failWrite(out); throw error }
    }
    private fun remember(selection: ProfileLedger.Selection) = writeRegistration(selection.id + ".bin",
        ProfileLedger.encode(ProfileLedger.State(selection, null, null, "", "")))
    private fun usedBytes(selection: ProfileLedger.Selection) =
        (selection.id + "\n" + selection.namespace + "\n" + selection.receipt + "\n").toByteArray(Charsets.US_ASCII)
    private fun wasUsed(selection: ProfileLedger.Selection): Boolean {
        if (selection.id == "base") return true
        val file = atomicFile(registry, selection.id + ".used")
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return false
        if (!file.openRead().use { it.readBytesBounded(1024) }.contentEquals(usedBytes(selection))) throw Failure("ProfileIdentityConflict")
        return true
    }
    private fun markUsed(selection: ProfileLedger.Selection) {
        if (selection.id != "base" && !wasUsed(selection)) writeRegistration(selection.id + ".used", usedBytes(selection))
    }
    private fun candidates(): List<ProfileLedger.Selection> {
        val found = mutableListOf<ProfileLedger.Selection>()
        Files.newDirectoryStream(registry).use { entries ->
            for (entry in entries) {
                if (found.size >= 10000) throw Failure("TooManyProfiles")
                val name = entry.fileName.toString()
                if (name.matches(Regex("[a-f0-9]{32}\\.(used|bin)(\\.(bak|new))?"))) {
                    if (!name.endsWith(".bin")) continue
                } else throw Failure("UnsafeControlPath")
                val file = atomicFile(registry, name)
                val s = ProfileLedger.decode(file.openRead().use { it.readBytesBounded(131072) })
                if (s.pending != null || s.previous != null || entry.fileName.toString() != s.active.id + ".bin") throw Failure("ProfileIdentityConflict")
                found += s.active
            }
        }
        return found
    }

    /** Scheduling touches only the small control journal and explicit document permission. */
    suspend fun scheduleDocument(kind: ProfileLedger.Kind, uri: Uri, flags: Int,
        includeModels: Boolean, includeHistory: Boolean) = withContext(Dispatchers.IO) {
        controlled {
            if (kind != ProfileLedger.Kind.BACKUP && kind != ProfileLedger.Kind.IMPORT) throw Failure("InvalidRequest")
            val state = readState()
            val replacement = state.pending?.takeIf { it.kind == ProfileLedger.Kind.BACKUP && kind == ProfileLedger.Kind.BACKUP &&
                it.phase in listOf(ProfileLedger.Phase.QUEUED, ProfileLedger.Phase.BACKUP_READY, ProfileLedger.Phase.PUBLISHING) }
            if (state.pending != null && replacement == null) throw Failure("PendingTransferExists")
            if (replacement?.uri == uri.toString()) throw Failure("ChooseNewDocument")
            if (uri.scheme != "content") throw Failure("DocumentPermissionRequired")
            val requested = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (kind == ProfileLedger.Kind.BACKUP) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            if (flags and requested != requested || flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) {
                throw Failure("PersistablePermissionRequired")
            }
            val old = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            val ownedRead = old?.isReadPermission != true
            val ownedWrite = kind == ProfileLedger.Kind.BACKUP && old?.isWritePermission != true
            app.contentResolver.takePersistableUriPermission(uri, requested)
            val source = state.active.language(languageStore.read())
            val job = replacement?.newBackupDestination(uri.toString(), ownedRead, ownedWrite)
                ?: ProfileLedger.Job(uuid(), uuid(), kind, ProfileLedger.Phase.QUEUED, source,
                    state.previous, null, uri.toString(), includeModels, includeHistory, ownedRead, ownedWrite, 0, "", "")
            // If persistence fails after a durable write, do not revoke a grant owned by that job.
            try {
                if (replacement == null) ProfileLedger.queue(store, job) else writeState(state.job(job))
                if (replacement != null) releaseOwnedGrants(replacement)
            }
            catch (error: Throwable) {
                val durable = runCatching { readState().pending?.let { it.id == job.id && it.uri == job.uri } == true }.getOrDefault(true)
                if (!durable) releaseOwnedGrants(job)
                throw error
            }
        }
    }
    suspend fun scheduleActivation(id: String) = withContext(Dispatchers.IO) {
        controlled {
            val state = readState(); if (state.pending != null) throw Failure("PendingTransferExists")
            val target = candidates().singleOrNull { it.id == id } ?: throw Failure("ProfileMissing")
            if (target.sameProfile(state.active)) throw Failure("AlreadyActive")
            ProfileLedger.queue(store, ProfileLedger.Job(uuid(), uuid(), ProfileLedger.Kind.ACTIVATE,
                ProfileLedger.Phase.QUEUED, state.active.language(languageStore.read()), state.previous,
                target, "", false, true, false, false, 0, "", ""))
        }
    }
    suspend fun scheduleRollback() = withContext(Dispatchers.IO) {
        controlled {
            val state = readState(); val target = state.previous ?: throw Failure("NoPreviousProfile")
            ProfileLedger.queue(store, ProfileLedger.Job(uuid(), uuid(), ProfileLedger.Kind.ROLLBACK,
                ProfileLedger.Phase.QUEUED, state.active.language(languageStore.read()), state.previous,
                target, "", false, true, false, false, 0, "", ""))
        }
    }
    suspend fun confirmReview(): ProfileStartupResult {
        withContext(Dispatchers.IO) {
            controlled {
                if (process.ready() != null) throw Failure("RestartRequired")
                val state = readState();if (state.pending?.phase != ProfileLedger.Phase.REVIEW) throw Failure("ReviewRequired")
                // Published, never-used import: check the complete manifest again before activation.
                native("verify_import", JSONObject().put("job", state.pending.id)
                    .put("origin", state.pending.snapshotReceipt))
                ProfileLedger.beginApply(store, languageStore, ::checkSelection)
            }
        }
        return prepareStartup()
    }
    suspend fun cancelPending(): ProfileStartupResult? {
        withContext(Dispatchers.IO) {
            controlled {
                val job = readState().pending ?: return@controlled
                ProfileLedger.cancel(store, languageStore)
                releaseOwnedGrants(job)
            }
        }
        return if (hasStarted()) null else prepareStartup()
    }

    private fun performImport(first: ProfileLedger.Job) {
        var job = first
        if (job.snapshotReceipt.isEmpty()) {
            job = job.inputAttempt(); writeState(readState().job(job))
            val destination = jobDirectory(job).resolve(job.staged)
            app.contentResolver.openInputStream(Uri.parse(job.uri))?.use { input ->
                ProfileArchive.extract(input, destination, AtomicBoolean(false))
            } ?: throw Failure("DocumentReadFailed")
            val verified = native("verify_snapshot", JSONObject().put("job", job.id).put("staged", job.staged))
            job = job.inputReady(verified.getString("receipt"));writeState(readState().job(job))
        }
        profiles // Create only the app-owned destination parent; the core exclusively publishes a new child.
        val result = native("import", JSONObject().put("job", job.id).put("staged", job.staged).put("origin", job.snapshotReceipt))
        val selection = ProfileLedger.Selection(job.id, job.namespace, result.getString("receipt"), result.getString("language"))
        remember(selection)
        writeState(readState().job(job.reviewed(selection)))
    }
    private fun performBackup(job: ProfileLedger.Job) {
        var stage = "workspace"
        try {
            val workspace = jobDirectory(job)
            val snapshot = workspace.resolve("snapshot")
            stage = "snapshot"
            if (!Files.exists(snapshot, LinkOption.NOFOLLOW_LINKS)) {
                native("snapshot", JSONObject().put("job", job.id).put("selection", selectionJson(job.source))
                    .put("language", languageStore.read()).put("models", job.includeModels).put("history", job.includeHistory))
            }
            stage = "verify_snapshot"
            native("verify_backup", JSONObject().put("job", job.id))
            stage = "archive"
            val doc = JSONObject(String(ProfileArchive.boundedRead(snapshot.resolve(ProfileArchive.RECEIPT), 8 * 1024 * 1024), Charsets.UTF_8))
            val list = doc.getJSONArray("files")
            val entries = (0 until list.length()).map { i -> list.getJSONObject(i).let {
                ProfileArchive.Entry(it.getString("path"), it.getLong("bytes"), it.getString("sha256"))
            } }.toMutableList()
            val manifest = snapshot.resolve(ProfileArchive.RECEIPT)
            entries += ProfileArchive.Entry(ProfileArchive.RECEIPT, Files.size(manifest), ProfileArchive.sha256(manifest))
            val dirs = doc.getJSONArray("directories").let { a -> (0 until a.length()).map(a::getString) }
            // A failed ZIP is retained under its unique attempt; it is never mistaken for a completed one.
            val archive = workspace.resolve("archive-" + uuid() + ".zip")
            ProfileArchive.create(snapshot, archive, entries, dirs, AtomicBoolean(false))
            stage = "verify_snapshot"
            native("verify_backup", JSONObject().put("job", job.id))
            stage = "persist"
            val prepared = job.archiveReady(archive.fileName.toString(), ProfileArchive.sha256(archive), Files.size(archive))
            writeState(readState().job(prepared))
            stage = "publish"
            publishBackup(prepared)
        } catch (error: Throwable) {
            logFailure("backup", stage, failureCode(error))
            throw error
        }
    }
    private fun readPublished(job: ProfileLedger.Job): ProfileArchive.Digest =
        app.contentResolver.openInputStream(Uri.parse(job.uri))?.use {
            ProfileArchive.copy(it, null, ProfileArchive.MAX_BYTES, AtomicBoolean(false))
        } ?: throw Failure("DocumentReadbackFailed")
    private val publicationDocument = object : ProfilePublication.Document {
        override fun validateLocal(job: ProfileLedger.Job) {
            val archive = jobDirectory(job).resolve(job.staged)
            if (Files.size(archive) != job.expectedBytes || ProfileArchive.sha256(archive) != job.snapshotReceipt) {
                throw Failure("LocalArchiveChanged")
            }
        }
        override fun read(job: ProfileLedger.Job) = readPublished(job)
        override fun write(job: ProfileLedger.Job) {
            val archive = jobDirectory(job).resolve(job.staged)
            app.contentResolver.openFileDescriptor(Uri.parse(job.uri), "rwt")?.use { descriptor ->
                FileInputStream(archive.toFile()).use { input ->
                    FileOutputStream(descriptor.fileDescriptor).use { output ->
                        ProfileArchive.copy(input, output, ProfileArchive.MAX_BYTES, AtomicBoolean(false))
                        output.flush()
                        try { output.fd.sync() } catch (_: java.io.SyncFailedException) { }
                    }
                }
            } ?: throw Failure("DocumentWriteFailed")
        }
    }
    private fun recoverBackupPublication(job: ProfileLedger.Job) {
        if (readState().pending?.id != job.id) throw Failure("InvalidControlRecord")
        ProfilePublication.recover(store, publicationDocument)
    }
    private fun publishBackup(prepared: ProfileLedger.Job) {
        if (readState().pending?.id != prepared.id) throw Failure("InvalidControlRecord")
        ProfilePublication.publish(store, publicationDocument)
    }
    private fun releaseOwnedGrants(job: ProfileLedger.Job) {
        if (job.uri.isEmpty()) return
        val flags = (if (job.ownedReadGrant) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (job.ownedWriteGrant) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        if (flags != 0) try { app.contentResolver.releasePersistableUriPermission(Uri.parse(job.uri), flags) }
        catch (_: SecurityException) { /* Already revoked; committed data and selection remain valid. */ }
    }
    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream();val buffer = ByteArray(32768)
        while (true) { val n = read(buffer);if (n < 0) break;if (out.size() + n > limit) throw Failure("InvalidControlRecord");out.write(buffer, 0, n) }
        return out.toByteArray()
    }
}
