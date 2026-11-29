// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.RemoteException
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

internal data class LegacyDocumentMetadata(val displayName: String?, val sizeBytes: Long?, val mimeType: String?)
internal enum class LegacyGrantKind { TREE, EXPLICIT_FILE }
/** Evidence of the original user selection, retained only by the native UI. */
internal data class LegacyDocumentGrant(val kind: LegacyGrantKind, val uri: Uri)
internal enum class LegacySelectionReason {
    ABSOLUTE_PATH, DRIVE_PATH, URI_REFERENCE, PARENT_PATH, INVALID_PATH,
    MISSING, AMBIGUOUS, NOT_A_FILE, UNAVAILABLE, PERMISSION_REVOKED, UNSUPPORTED_SOURCE, PICKER_CANCELLED,
}
internal enum class LegacyDocumentProblem {
    INVALID_TREE, NO_MANIFEST, AMBIGUOUS_MANIFEST, INVALID_METADATA, NOT_A_FILE,
    INCOMPLETE_QUERY, DIRECTORY_LIMIT, MANIFEST_LIMIT, SOURCE_CHANGED,
    STAGING_INVALID, STAGING_CHANGED, COPY_MISMATCH, INVALID_REFERENCE,
    WRONG_OWNER, CONCURRENT_OPERATION, INVALID_PICKER_RESULT, PERMISSION_REVOKED, UNSUPPORTED_SOURCE, IO_FAILURE,
}
internal class LegacyDocumentException(val problem: LegacyDocumentProblem, cause: Throwable? = null) :
    IOException(problem.name, cause)

internal sealed interface LegacyReferenceResolution {
    val reference: String
    val sourcePath: String
    val metadata: LegacyDocumentMetadata?
    val grant: LegacyDocumentGrant
    class Selected internal constructor(internal val source: LegacyDocumentSource) : LegacyReferenceResolution {
        override val reference: String get() = source.reference
        override val sourcePath: String get() = source.sourcePath
        override val metadata: LegacyDocumentMetadata get() = source.metadata
        override val grant: LegacyDocumentGrant get() = source.grant
    }
    data class NeedsSelection(
        override val reference: String,
        override val sourcePath: String,
        override val metadata: LegacyDocumentMetadata?,
        override val grant: LegacyDocumentGrant,
        val reason: LegacySelectionReason,
        val candidates: List<LegacyDocumentMetadata> = emptyList(),
    ) : LegacyReferenceResolution
}
internal data class LegacyAssetBinding(val reference: String, val stagedPath: String, val bytes: Long, val sha256: String)
internal class LegacyStagedManifest internal constructor(internal val copy: LegacyDocumentCopy) {
    val manifestName: String get() = copy.relativeName
    val bytes: Long get() = copy.bytes
    val sha256: String get() = copy.sha256
    val metadata: LegacyDocumentMetadata get() = copy.source.metadata
    val grant: LegacyDocumentGrant get() = copy.source.grant
}
internal class LegacyStagedAsset internal constructor(
    val binding: LegacyAssetBinding,
    val selected: LegacyReferenceResolution.Selected,
    internal val copy: LegacyDocumentCopy,
)
internal data class LegacyVerifiedInputs(val sourceSha256: String, val bindings: List<LegacyAssetBinding>)
internal class LegacyDocumentSource(
    val owner: Any,
    val reference: String,
    val sourcePath: String,
    val uri: Uri,
    val metadata: LegacyDocumentMetadata,
    val documentId: String?,
    val grant: LegacyDocumentGrant,
    val treeSegments: List<String>?,
    val manifest: Boolean = false,
)
internal class LegacyDocumentCopy(
    val owner: Any, val source: LegacyDocumentSource, val relativeName: String,
    val bytes: Long, val sha256: String, val fileKey: Any?, val maximum: Long,
)

/**
 * The UI may requestCancellation immediately, then dispatch cancelAndAwait on
 * another background worker. Native cancel/cleanup must wait for successful
 * return. A provider still holding an operation never grants cleanup permission.
 */
internal class LegacyDocumentCancellation {
    private val monitor = Object()
    @Volatile private var requested = false
    private val threads = IdentityHashMap<Thread, Int>()
    private val resources = LinkedHashSet<Lease>()
    private val signals = LinkedHashSet<CancellationSignal>()
    private var operations = 0
    private var closeFailure: Throwable? = null
    val isCancellationRequested: Boolean get() = requested

    fun requestCancellation() {
        synchronized(monitor) { requested = true; monitor.notifyAll() }
    }
    fun cancelAndAwait() {
        checkBackgroundThread()
        val toClose: List<Lease>
        val toCancel: List<CancellationSignal>
        synchronized(monitor) {
            check(!threads.containsKey(Thread.currentThread())) { "The document worker cannot await itself" }
            requested = true
            toClose = resources.toList().asReversed()
            toCancel = signals.toList()
        }
        // Closing streams must not be delayed by a provider cancellation call.
        for (lease in toClose) try { lease.close() } catch (_: Exception) { /* remembered by lease */ }
        for (signal in toCancel) {
            try { signal.cancel() } catch (failure: Exception) { rememberCloseFailure(failure) }
        }
        synchronized(monitor) {
            while (operations != 0 || resources.isNotEmpty() || signals.isNotEmpty()) monitor.wait()
            closeFailure?.let { throw IOException("Document resources did not close cleanly", it) }
        }
    }
    internal fun checkCancelled() {
        if (requested) throw CancellationException("Legacy document reading cancelled")
    }
    internal fun <T> operation(block: () -> T): T {
        checkBackgroundThread()
        val thread = Thread.currentThread()
        synchronized(monitor) {
            checkCancelled()
            operations++
            threads[thread] = (threads[thread] ?: 0) + 1
        }
        try {
            checkCancelled()
            return block()
        } catch (failure: Throwable) {
            if (requested && failure !is CancellationException) {
                throw CancellationException("Legacy document reading cancelled").apply { initCause(failure) }
            }
            throw failure
        } finally {
            synchronized(monitor) {
                operations--
                val remaining = checkNotNull(threads[thread]) - 1
                if (remaining == 0) threads.remove(thread) else threads[thread] = remaining
                monitor.notifyAll()
            }
        }
    }
    internal fun <T> withSignal(block: (CancellationSignal) -> T): T {
        val signal = CancellationSignal()
        synchronized(monitor) { checkCancelled(); signals.add(signal) }
        try {
            checkCancelled()
            return block(signal)
        } finally {
            synchronized(monitor) { signals.remove(signal); monitor.notifyAll() }
        }
    }
    internal fun <T : Closeable, R> withResource(resource: T, block: (T) -> R): R {
        val lease = Lease(resource)
        val accepted = synchronized(monitor) {
            if (requested) false else { resources.add(lease); true }
        }
        if (!accepted) {
            try { lease.close() } finally { checkCancelled() }
        }
        return try {
            lease.use { checkCancelled(); block(resource) }
        } finally {
            // A competing cancellation thread may still be inside this resource's close().
            // Do not let a dependent owner release its connection before close has returned.
            lease.awaitClosed()
        }
    }
    internal fun closeAfterUse(resource: AutoCloseable) {
        try { resource.close() }
        catch (failure: Throwable) {
            val reported = IOException("Document provider client did not close cleanly", failure)
            rememberCloseFailure(reported)
            throw reported
        }
    }
    private fun rememberCloseFailure(failure: Throwable) {
        synchronized(monitor) {
            if (closeFailure == null) closeFailure = failure
            monitor.notifyAll()
        }
    }
    private inner class Lease(private val resource: Closeable) : Closeable {
        private val closed = AtomicBoolean(false)
        private val closeFinished = CountDownLatch(1)
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { resource.close() }
            catch (failure: Throwable) { rememberCloseFailure(failure); throw failure }
            finally {
                synchronized(monitor) { resources.remove(this); monitor.notifyAll() }
                closeFinished.countDown()
            }
        }
        fun awaitClosed() {
            var interrupted = false
            while (true) {
                try { closeFinished.await(); break }
                catch (_: InterruptedException) { interrupted = true }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
private fun checkBackgroundThread() {
    check(Looper.myLooper() != Looper.getMainLooper()) { "Document IO requires a background worker" }
}

/**
 * No provider URI, document ID or original source path becomes a filesystem path.
 * The sole filesystem root is the existing private input directory allocated by
 * beginLegacyImport. No publication, model route, grant expansion or whole-job
 * cleanup belongs to this reader.
 */
internal class LegacyProjectDocuments(
    context: Context,
    stagingPath: String,
    val cancellation: LegacyDocumentCancellation,
) {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val owner = Any()
    private val busy = AtomicBoolean(false)
    private val requestedRoot = java.io.File(stagingPath).toPath()
    private val root: Path by lazy { validateRoot() }
    private var rootKey: Any? = null
    private var tree: Tree? = null
    private data class Tree(val uri: Uri, val id: String)
    private data class Row(val id: String, val metadata: LegacyDocumentMetadata, val flags: Long)
    private data class Digest(val bytes: Long, val sha256: String)
    private data class Lookup(val row: Row?, val reason: LegacySelectionReason?, val candidates: List<LegacyDocumentMetadata>)
    private data class Relative(val parts: List<String>?, val reason: LegacySelectionReason?)

    fun stageManifest(treeUri: Uri): LegacyStagedManifest = operation {
        requireContentUri(treeUri)
        if (!DocumentsContract.isTreeUri(treeUri)) fail(LegacyDocumentProblem.INVALID_TREE)
        val selected = Tree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        if (selected.id.isEmpty() || selected.id.length > MAX_IDENTIFIER) fail(LegacyDocumentProblem.INVALID_TREE)
        tree?.let { if (it != selected) fail(LegacyDocumentProblem.WRONG_OWNER) }
        val rootDocument = queryTreeDocument(selected, selected.id)
        if (rootDocument.metadata.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) fail(LegacyDocumentProblem.INVALID_TREE)
        tree = selected
        val row = uniqueManifest(selected)
        ensureReadableFile(row)
        val name = checkNotNull(row.metadata.displayName)
        LegacyStagedManifest(copy(source(selected, row, "", name, listOf(name), manifest = true), name, MANIFEST_LIMIT))
    }

    fun resolveReference(reference: String, sourcePath: String): LegacyReferenceResolution = operation {
        validateReference(reference, sourcePath)
        val selected = selectedTree()
        val relative = relativePath(sourcePath)
        if (relative.parts == null) return@operation needs(reference, sourcePath, selected, checkNotNull(relative.reason))
        try {
            val found = walk(selected, relative.parts)
            if (found.row == null) {
                needs(reference, sourcePath, selected, checkNotNull(found.reason), found.candidates)
            } else {
                LegacyReferenceResolution.Selected(source(selected, found.row, reference, sourcePath, relative.parts))
            }
        } catch (_: SecurityException) {
            cancellation.checkCancelled()
            needs(reference, sourcePath, selected, LegacySelectionReason.PERMISSION_REVOKED)
        } catch (_: UnsupportedOperationException) {
            cancellation.checkCancelled()
            needs(reference, sourcePath, selected, LegacySelectionReason.UNSUPPORTED_SOURCE)
        } catch (_: LegacyDocumentException) {
            cancellation.checkCancelled()
            needs(reference, sourcePath, selected, LegacySelectionReason.UNAVAILABLE)
        }
    }

    /** Call only from this reference's ACTION_OPEN_DOCUMENT result callback. */
    fun acceptPickedFile(
        reference: String, sourcePath: String, resultCode: Int, data: Intent?,
    ): LegacyReferenceResolution = operation {
        validateReference(reference, sourcePath)
        val selected = selectedTree()
        if (resultCode != Activity.RESULT_OK) return@operation needs(reference, sourcePath, selected, LegacySelectionReason.PICKER_CANCELLED)
        val result = data ?: fail(LegacyDocumentProblem.INVALID_PICKER_RESULT)
        val uri = result.data ?: fail(LegacyDocumentProblem.INVALID_PICKER_RESULT)
        val clip = result.clipData
        if (clip != null && (clip.itemCount != 1 || clip.getItemAt(0).uri != uri)) fail(LegacyDocumentProblem.INVALID_PICKER_RESULT)
        requireContentUri(uri)
        // Query/open only this exact picker result, never a broader tree.
        val row = queryPickedDocument(uri)
        LegacyReferenceResolution.Selected(LegacyDocumentSource(owner, reference, sourcePath, uri, row.first, row.second,
            LegacyDocumentGrant(LegacyGrantKind.EXPLICIT_FILE, uri), null))
    }

    fun stageAsset(selected: LegacyReferenceResolution.Selected): LegacyStagedAsset = operation {
        val source = selected.source
        if (source.owner !== owner || source.manifest) fail(LegacyDocumentProblem.WRONG_OWNER)
        validateReference(source.reference, source.sourcePath)
        verifySourceIdentity(source)
        val copy = copy(source, "asset-" + UUID.randomUUID().toString() + ".bin", Long.MAX_VALUE)
        LegacyStagedAsset(LegacyAssetBinding(source.reference, copy.relativeName, copy.bytes, copy.sha256), selected, copy)
    }

    /** No publication bindings are returned before the entire source/copy pass succeeds. */
    fun verifyForPublication(
        manifest: LegacyStagedManifest, assets: List<LegacyStagedAsset>,
    ): LegacyVerifiedInputs = operation {
        if (manifest.copy.owner !== owner || !manifest.copy.source.manifest) fail(LegacyDocumentProblem.WRONG_OWNER)
        val references = HashSet<String>()
        val paths = HashSet<String>()
        for (asset in assets) {
            val proof = asset.copy
            if (proof.owner !== owner || proof.source.manifest || asset.selected.source !== proof.source ||
                asset.binding.reference != proof.source.reference || asset.binding.stagedPath != proof.relativeName ||
                asset.binding.bytes != proof.bytes || asset.binding.sha256 != proof.sha256 ||
                !references.add(asset.binding.reference) || !paths.add(asset.binding.stagedPath)) {
                fail(LegacyDocumentProblem.WRONG_OWNER)
            }
        }
        verifyCopy(manifest.copy)
        for (asset in assets) { cancellation.checkCancelled(); verifyCopy(asset.copy) }
        // Bind the manifest both before and after the complete dependency pass.
        verifyCopy(manifest.copy)
        cancellation.checkCancelled()
        LegacyVerifiedInputs(manifest.sha256, Collections.unmodifiableList(assets.map { it.binding.copy() }))
    }

    private fun <T> operation(block: () -> T): T = cancellation.operation {
        if (!busy.compareAndSet(false, true)) fail(LegacyDocumentProblem.CONCURRENT_OPERATION)
        try {
            checkRoot()
            block()
        } catch (failure: LegacyDocumentException) {
            throw failure
        } catch (failure: SecurityException) {
            throw LegacyDocumentException(LegacyDocumentProblem.PERMISSION_REVOKED, failure)
        } catch (failure: UnsupportedOperationException) {
            throw LegacyDocumentException(LegacyDocumentProblem.UNSUPPORTED_SOURCE, failure)
        } catch (failure: IOException) {
            throw LegacyDocumentException(LegacyDocumentProblem.IO_FAILURE, failure)
        } finally { busy.set(false) }
    }
    private fun validateRoot(): Path {
        if (!requestedRoot.isAbsolute) fail(LegacyDocumentProblem.STAGING_INVALID)
        val normalized = requestedRoot.normalize()
        if (normalized != requestedRoot || Files.isSymbolicLink(normalized) ||
            !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) fail(LegacyDocumentProblem.STAGING_INVALID)
        // Android may expose system-managed aliases in an app-private parent path.
        // Canonicalize the native-owned root once, then use/pin only that real directory.
        val real = normalized.toRealPath()
        rootKey = attributes(real).fileKey()
        return real
    }
    private fun checkRoot() {
        cancellation.checkCancelled()
        checkRootIdentity()
    }
    private fun checkRootIdentity() {
        val current = attributes(root)
        if (current.isSymbolicLink || !current.isDirectory || root.toRealPath() != root ||
            (rootKey != null && current.fileKey() != rootKey)) fail(LegacyDocumentProblem.STAGING_CHANGED)
    }
    private fun selectedTree(): Tree = tree ?: fail(LegacyDocumentProblem.INVALID_TREE)
    private fun requireContentUri(uri: Uri) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrEmpty()) fail(LegacyDocumentProblem.INVALID_TREE)
    }
    private fun validateReference(reference: String, sourcePath: String) {
        if (reference.isEmpty() || reference.length > MAX_IDENTIFIER || reference.indexOf('\u0000') >= 0 ||
            sourcePath.length > MAX_IDENTIFIER || sourcePath.indexOf('\u0000') >= 0) fail(LegacyDocumentProblem.INVALID_REFERENCE)
    }
    private fun relativePath(value: String): Relative {
        if (value.isEmpty()) return Relative(null, LegacySelectionReason.INVALID_PATH)
        if (value.startsWith("/") || value.startsWith("\\")) return Relative(null, LegacySelectionReason.ABSOLUTE_PATH)
        if (Regex("^[A-Za-z]:").containsMatchIn(value)) return Relative(null, LegacySelectionReason.DRIVE_PATH)
        if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(value)) return Relative(null, LegacySelectionReason.URI_REFERENCE)
        val parts = value.split('/', '\\')
        if (parts.any { it == ".." }) return Relative(null, LegacySelectionReason.PARENT_PATH)
        if (parts.any { it.isEmpty() } || parts.size > MAX_DEPTH) return Relative(null, LegacySelectionReason.INVALID_PATH)
        val meaningful = parts.filter { it != "." }
        if (meaningful.isEmpty()) return Relative(null, LegacySelectionReason.INVALID_PATH)
        return Relative(meaningful, null)
    }
    private fun needs(reference: String, sourcePath: String, selected: Tree, reason: LegacySelectionReason,
                      candidates: List<LegacyDocumentMetadata> = emptyList()) =
        LegacyReferenceResolution.NeedsSelection(reference, sourcePath, candidates.singleOrNull(),
            LegacyDocumentGrant(LegacyGrantKind.TREE, selected.uri), reason, candidates.take(2))
    private fun source(selected: Tree, row: Row, reference: String, sourcePath: String,
                       segments: List<String>, manifest: Boolean = false): LegacyDocumentSource =
        LegacyDocumentSource(owner, reference, sourcePath, DocumentsContract.buildDocumentUriUsingTree(selected.uri, row.id),
            row.metadata, row.id, LegacyDocumentGrant(LegacyGrantKind.TREE, selected.uri), segments.toList(), manifest)

    private fun uniqueManifest(selected: Tree): Row {
        var found: Row? = null
        visitChildren(selected, selected.id) { row ->
            if (row.metadata.displayName in MANIFEST_NAMES) {
                if (found != null) fail(LegacyDocumentProblem.AMBIGUOUS_MANIFEST)
                found = row
            }
            true
        }
        return found ?: fail(LegacyDocumentProblem.NO_MANIFEST)
    }
    private fun walk(selected: Tree, segments: List<String>): Lookup {
        var parent = selected.id
        val ancestors = HashSet<String>()
        ancestors.add(parent)
        for ((index, name) in segments.withIndex()) {
            var found: Row? = null
            val candidates = ArrayList<LegacyDocumentMetadata>(2)
            visitChildren(selected, parent) { row ->
                if (row.metadata.displayName == name) { candidates.add(row.metadata); if (found == null) found = row }
                candidates.size < 2
            }
            if (candidates.size > 1) return Lookup(null, LegacySelectionReason.AMBIGUOUS, candidates)
            val row = found ?: return Lookup(null, LegacySelectionReason.MISSING, emptyList())
            if (!ancestors.add(row.id)) return Lookup(null, LegacySelectionReason.AMBIGUOUS, listOf(row.metadata))
            if (index < segments.lastIndex) {
                if (row.metadata.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) {
                    return Lookup(null, LegacySelectionReason.NOT_A_FILE, listOf(row.metadata))
                }
                parent = row.id
            } else {
                if (!readableFile(row)) return Lookup(null, LegacySelectionReason.NOT_A_FILE, listOf(row.metadata))
                return Lookup(row, null, listOf(row.metadata))
            }
        }
        return Lookup(null, LegacySelectionReason.INVALID_PATH, emptyList())
    }
    private fun readableFile(row: Row): Boolean =
        row.metadata.mimeType != DocumentsContract.Document.MIME_TYPE_DIR &&
            (row.flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT.toLong()) == 0L
    private fun ensureReadableFile(row: Row) {
        if (!readableFile(row)) fail(LegacyDocumentProblem.NOT_A_FILE)
    }
    private fun checkCursor(cursor: Cursor) {
        cancellation.checkCancelled()
        if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false) ||
            !cursor.extras.getString(DocumentsContract.EXTRA_ERROR).isNullOrEmpty()) fail(LegacyDocumentProblem.INCOMPLETE_QUERY)
    }
    private fun <T> query(uri: Uri, projection: Array<String>, block: (Cursor) -> T): T =
        cancellation.withSignal { signal ->
            val cursor = resolver.query(uri, projection, null, null, null, signal) ?: fail(LegacyDocumentProblem.INCOMPLETE_QUERY)
            cancellation.withResource(cursor) { checkCursor(it); val result = block(it); checkCursor(it); result }
        }
    private fun visitChildren(selected: Tree, parent: String, visit: (Row) -> Boolean) {
        query(DocumentsContract.buildChildDocumentsUriUsingTree(selected.uri, parent), DOCUMENT_PROJECTION) { cursor ->
            var rows = 0
            while (true) {
                cancellation.checkCancelled()
                if (!cursor.moveToNext()) break
                if (++rows > MAX_DIRECTORY_ROWS) fail(LegacyDocumentProblem.DIRECTORY_LIMIT)
                cancellation.checkCancelled()
                if (!visit(documentRow(cursor))) break
            }
        }
    }
    private fun queryTreeDocument(selected: Tree, id: String): Row =
        query(DocumentsContract.buildDocumentUriUsingTree(selected.uri, id), DOCUMENT_PROJECTION) { cursor ->
            if (!cursor.moveToFirst()) fail(LegacyDocumentProblem.INVALID_METADATA)
            val row = documentRow(cursor)
            if (row.id != id || cursor.moveToNext()) fail(LegacyDocumentProblem.INVALID_METADATA)
            row
        }
    private fun documentRow(cursor: Cursor): Row {
        val id = requiredString(cursor, DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val name = requiredString(cursor, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mime = requiredString(cursor, DocumentsContract.Document.COLUMN_MIME_TYPE)
        val flags = optionalLong(cursor, DocumentsContract.Document.COLUMN_FLAGS) ?: 0L
        return Row(id, LegacyDocumentMetadata(name, optionalLong(cursor, DocumentsContract.Document.COLUMN_SIZE), mime), flags)
    }
    private fun queryPickedDocument(uri: Uri): Pair<LegacyDocumentMetadata, String?> {
        if (DocumentsContract.isDocumentUri(app, uri)) {
            val expected = DocumentsContract.getDocumentId(uri)
            return query(uri, DOCUMENT_PROJECTION) { cursor ->
                if (!cursor.moveToFirst()) fail(LegacyDocumentProblem.INVALID_METADATA)
                val row = documentRow(cursor)
                if (row.id != expected || cursor.moveToNext()) fail(LegacyDocumentProblem.INVALID_METADATA)
                ensureReadableFile(row)
                row.metadata to row.id
            }
        }
        return query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)) { cursor ->
            if (!cursor.moveToFirst()) fail(LegacyDocumentProblem.INVALID_METADATA)
            val name = optionalString(cursor, OpenableColumns.DISPLAY_NAME)
            val size = optionalLong(cursor, OpenableColumns.SIZE)
            if (cursor.moveToNext()) fail(LegacyDocumentProblem.INVALID_METADATA)
            LegacyDocumentMetadata(name, size, null) to null
        }
    }
    private fun optionalString(cursor: Cursor, name: String): String? {
        val column = cursor.getColumnIndex(name)
        if (column < 0 || cursor.isNull(column)) return null
        val value = cursor.getString(column) ?: return null
        if (value.length > MAX_IDENTIFIER || value.indexOf('\u0000') >= 0) fail(LegacyDocumentProblem.INVALID_METADATA)
        return value
    }
    private fun requiredString(cursor: Cursor, name: String): String =
        optionalString(cursor, name)?.takeIf { it.isNotEmpty() } ?: fail(LegacyDocumentProblem.INVALID_METADATA)
    private fun optionalLong(cursor: Cursor, name: String): Long? {
        val column = cursor.getColumnIndex(name)
        return if (column < 0 || cursor.isNull(column)) null else cursor.getLong(column).takeIf { it >= 0 }
    }
    private fun <T> input(source: LegacyDocumentSource, block: (InputStream) -> T): T =
        cancellation.withSignal { signal ->
            requireContentUri(source.uri)
            if (source.documentId == null) {
                inputDescriptor(resolver.openAssetFileDescriptor(source.uri, "r", signal), block)
            } else {
                // ContentResolver's read-only typed fallback loses the signal in DocumentsProvider.
                // A validated non-virtual document needs the direct, still read-only asset call.
                val client = resolver.acquireUnstableContentProviderClient(source.uri)
                    ?: fail(LegacyDocumentProblem.IO_FAILURE)
                try {
                    inputDescriptor(client.openAssetFile(source.uri, "r", signal), block)
                } catch (failure: RemoteException) {
                    throw LegacyDocumentException(LegacyDocumentProblem.IO_FAILURE, failure)
                } finally {
                    // Keep the provider reference until the input stream and descriptor have closed.
                    cancellation.closeAfterUse(client)
                }
            }
        }
    private fun <T> inputDescriptor(descriptor: AssetFileDescriptor?, block: (InputStream) -> T): T =
        cancellation.withResource(descriptor ?: fail(LegacyDocumentProblem.IO_FAILURE)) {
            cancellation.checkCancelled()
            cancellation.withResource(it.createInputStream(), block)
        }
    private fun digest(stream: InputStream, maximum: Long, sink: FileChannel? = null): Digest {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            cancellation.checkCancelled()
            val count = stream.read(buffer)
            cancellation.checkCancelled()
            if (count < 0) break
            if (count == 0) fail(LegacyDocumentProblem.IO_FAILURE)
            if (total > maximum - count.toLong()) fail(LegacyDocumentProblem.MANIFEST_LIMIT)
            if (sink != null) {
                val bytes = ByteBuffer.wrap(buffer, 0, count)
                while (bytes.hasRemaining()) {
                    cancellation.checkCancelled()
                    if (sink.write(bytes) <= 0) fail(LegacyDocumentProblem.IO_FAILURE)
                }
            }
            hash.update(buffer, 0, count)
            total += count.toLong()
        }
        val hex = "0123456789abcdef"
        val result = buildString(64) {
            for (value in hash.digest()) {
                val unsigned = value.toInt() and 255
                append(hex[unsigned ushr 4]); append(hex[unsigned and 15])
            }
        }
        return Digest(total, result)
    }
    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    private fun localDigest(path: Path, key: Any?, maximum: Long): Digest {
        checkOwnedFile(path, key)
        val value = cancellation.withResource(Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            digest(it, maximum)
        }
        checkOwnedFile(path, key)
        return value
    }
    private fun checkOwnedFile(path: Path, key: Any?) {
        checkRoot()
        val value = attributes(path)
        if (!value.isRegularFile || value.isSymbolicLink || (key != null && value.fileKey() != key)) {
            fail(LegacyDocumentProblem.STAGING_CHANGED)
        }
    }
    private fun copy(source: LegacyDocumentSource, name: String, maximum: Long): LegacyDocumentCopy {
        if (source.owner !== owner || name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            fail(LegacyDocumentProblem.WRONG_OWNER)
        }
        source.metadata.sizeBytes?.let { if (it > maximum) fail(LegacyDocumentProblem.MANIFEST_LIMIT) }
        checkRoot()
        val destination = root.resolve(name)
        var created = false
        var key: Any? = null
        var complete = false
        try {
            // Only successful exclusive creation grants ownership of an incomplete file.
            val channel = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            created = true
            val first = cancellation.withResource(channel) { output ->
                val initial = attributes(destination)
                if (!initial.isRegularFile || initial.isSymbolicLink) fail(LegacyDocumentProblem.STAGING_CHANGED)
                key = initial.fileKey()
                val value = input(source) { digest(it, maximum, output) }
                cancellation.checkCancelled()
                output.force(true)
                if (output.size() != value.bytes) fail(LegacyDocumentProblem.COPY_MISMATCH)
                value
            }
            source.metadata.sizeBytes?.let { if (it != first.bytes) fail(LegacyDocumentProblem.SOURCE_CHANGED) }
            val staged = localDigest(destination, key, maximum)
            if (staged != first) fail(LegacyDocumentProblem.COPY_MISMATCH)
            verifySourceIdentity(source)
            val reread = input(source) { digest(it, maximum) }
            verifySourceIdentity(source)
            if (reread != first) fail(LegacyDocumentProblem.SOURCE_CHANGED)
            cancellation.checkCancelled()
            complete = true
            return LegacyDocumentCopy(owner, source, name, first.bytes, first.sha256, key, maximum)
        } catch (failure: Throwable) {
            if (created && !complete) {
                try {
                    checkRootIdentity()
                    val current = attributes(destination)
                    // A missing file key is not permission to delete an unidentifiable replacement.
                    if (key == null || !current.isRegularFile || current.isSymbolicLink || current.fileKey() != key) {
                        failure.addSuppressed(IOException("Incomplete staging identity unavailable; retained for job owner"))
                    } else Files.delete(destination)
                } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }
    private fun verifySourceIdentity(source: LegacyDocumentSource) {
        cancellation.checkCancelled()
        if (source.owner !== owner) fail(LegacyDocumentProblem.WRONG_OWNER)
        val current: LegacyDocumentMetadata
        val currentId: String?
        if (source.grant.kind == LegacyGrantKind.TREE) {
            val selected = selectedTree()
            if (selected.uri != source.grant.uri) fail(LegacyDocumentProblem.WRONG_OWNER)
            val row = if (source.manifest) uniqueManifest(selected) else {
                walk(selected, checkNotNull(source.treeSegments)).row ?: fail(LegacyDocumentProblem.SOURCE_CHANGED)
            }
            ensureReadableFile(row)
            current = row.metadata
            currentId = row.id
        } else {
            val row = queryPickedDocument(source.uri)
            current = row.first
            currentId = row.second
        }
        if (currentId != source.documentId || current.displayName != source.metadata.displayName ||
            current.mimeType != source.metadata.mimeType ||
            (current.sizeBytes != null && source.metadata.sizeBytes != null && current.sizeBytes != source.metadata.sizeBytes)) {
            fail(LegacyDocumentProblem.SOURCE_CHANGED)
        }
    }
    private fun verifyCopy(copy: LegacyDocumentCopy) {
        if (copy.owner !== owner || copy.source.owner !== owner ||
            !validStagedName(copy.relativeName, copy.source.manifest)) fail(LegacyDocumentProblem.WRONG_OWNER)
        val expected = Digest(copy.bytes, copy.sha256)
        if (localDigest(root.resolve(copy.relativeName), copy.fileKey, copy.maximum) != expected) fail(LegacyDocumentProblem.COPY_MISMATCH)
        verifySourceIdentity(copy.source)
        val current = input(copy.source) { digest(it, copy.maximum) }
        verifySourceIdentity(copy.source)
        if (current != expected) fail(LegacyDocumentProblem.SOURCE_CHANGED)
    }
    private fun validStagedName(name: String, manifest: Boolean): Boolean =
        if (manifest) name in MANIFEST_NAMES else Regex("^asset-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.bin$").matches(name)
    private fun fail(problem: LegacyDocumentProblem): Nothing = throw LegacyDocumentException(problem)
    companion object {
        private const val MANIFEST_LIMIT = 64L * 1024L * 1024L
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_IDENTIFIER = 64 * 1024
        private const val MAX_DEPTH = 256
        private const val MAX_DIRECTORY_ROWS = 100_000
        private val MANIFEST_NAMES = setOf("concat.json", "wolfcut.json")
        private val DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_FLAGS,
        )
    }
}
