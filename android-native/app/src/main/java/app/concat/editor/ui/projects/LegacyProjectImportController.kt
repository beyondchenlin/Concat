// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 BK CUT contributors
package app.concat.editor.ui.projects

import android.app.Activity
import android.content.Intent
import android.os.Looper
import java.util.UUID
import app.concat.editor.ConcatApplication
import app.concat.editor.engine.LegacyImportBinding
import app.concat.editor.engine.LegacyImportCancellation
import app.concat.editor.engine.LegacyImportCancellationState
import app.concat.editor.engine.LegacyImportDisposition
import app.concat.editor.engine.LegacyImportErrorCode
import app.concat.editor.engine.LegacyImportFailure
import app.concat.editor.engine.LegacyImportInspection
import app.concat.editor.engine.LegacyImportJob
import app.concat.editor.engine.LegacyImportKind
import app.concat.editor.engine.LegacyImportOutcome
import app.concat.editor.engine.LegacyImportPhase
import app.concat.editor.engine.LegacyImportRequest
import app.concat.editor.engine.LegacyProjectImportAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LegacyImportPickerRequest(val token: String, val reference: String?)

/**
 * One owner per application process. Rotation preserves this owner and active
 * provider streams. A new process only lists durable native jobs; checking one
 * is an explicit user action and never restores a source grant.
 *
 * Mutable fields belong to the main looper. Blocking calls belong to IO.
 * Coroutine cancellation is never used to discard a native publication result.
 */
internal class LegacyProjectImportController(private val app: ConcatApplication) {
    private val access: LegacyProjectImportAccess
        get() = app.api.engine as? LegacyProjectImportAccess
            ?: throw LegacyImportFailure(LegacyImportErrorCode.UNAVAILABLE)
    private val _ui = MutableStateFlow<LegacyImportUi?>(null)
    val ui: StateFlow<LegacyImportUi?> = _ui
    private val _pending = MutableStateFlow<List<LegacyImportJob>>(emptyList())
    val pending: StateFlow<List<LegacyImportJob>> = _pending
    private val _picker = MutableStateFlow<LegacyImportPickerRequest?>(null)
    val picker: StateFlow<LegacyImportPickerRequest?> = _picker
    private var launchedPicker: LegacyImportPickerRequest? = null
    private var launchedPickerDiscarded = false
    private var operation: Job? = null
    private var cancellationOperation: Job? = null
    private var stopping = false
    private var publicationInFlight = false
    private var publicationAttempted = false
    private var current: LegacyImportJob? = null
    private var documents: LegacyProjectDocuments? = null
    private var documentCancellation: LegacyDocumentCancellation? = null
    private var manifest: LegacyStagedManifest? = null
    private var inspection: LegacyImportInspection? = null
    private val selections = linkedMapOf<String, LegacyReferenceResolution>()
    private var completed: LegacyImportOutcome? = null

    private fun mainThread() = check(Looper.myLooper() == Looper.getMainLooper())
    private fun idle() = operation?.isActive != true && cancellationOperation?.isActive != true
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun perform(block: suspend () -> Unit) {
        mainThread()
        if (!idle()) return
        val task = app.scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (cancel: CancellationException) {
                if (!stopping) showFailure(cancel)
                throw cancel
            } catch (error: Exception) {
                if (!stopping && !reconcileMissingJob(error)) showFailure(error)
            } finally {
                operation = null
            }
        }
        operation = task
        task.start()
    }

    /** Passive discovery does not select, resume, publish or open any project. */
    fun discoverPending() {
        mainThread()
        if (_ui.value != null || launchedPicker != null || _picker.value != null) return
        perform { _pending.value = io { access.recoverLegacyImports() } }
    }

    fun requestProjectPicker() {
        mainThread()
        if (!idle() || launchedPicker != null || _picker.value != null) return
        val state = _ui.value
        if (state != null && (!state.canRetry || state.requiresReadback)) return
        val chooseSeparateProject = state?.phase == LegacyImportUiPhase.RecoveryChoice
        perform {
            if (current != null) {
                io { documentCancellation?.cancelAndAwait() }
                val cancellation = io { access.cancelLegacyImport(requireNotNull(current).jobId) }
                if (cancellation.state != LegacyImportCancellationState.CANCELLED) {
                    acceptCancellation(cancellation)
                    return@perform
                }
                clearCurrent()
            }
            val jobs = io { access.recoverLegacyImports() }
            _pending.value = jobs
            if (jobs.isNotEmpty() && !chooseSeparateProject) {
                showRecoveryChoice(jobs)
            } else {
                _ui.value = null
                completed = null
                _picker.value = LegacyImportPickerRequest(UUID.randomUUID().toString(), null)
            }
        }
    }

    fun requestFilePicker(reference: String) {
        mainThread()
        if (!idle() || _ui.value?.phase != LegacyImportUiPhase.Review ||
            launchedPicker != null || _picker.value != null ||
            inspection?.references?.none { it.reference == reference } != false) return
        _picker.value = LegacyImportPickerRequest(UUID.randomUUID().toString(), reference)
    }

    fun takePickerRequest(request: LegacyImportPickerRequest): Boolean {
        mainThread()
        if (_picker.value != request || launchedPicker != null) return false
        _picker.value = null
        launchedPicker = request
        launchedPickerDiscarded = false
        return true
    }

    fun pickerUnavailable(token: String) {
        mainThread()
        if (launchedPicker?.token != token) return
        val discarded = launchedPickerDiscarded
        launchedPicker = null
        launchedPickerDiscarded = false
        if (!discarded) showFailure(LegacyImportFailure(LegacyImportErrorCode.UNAVAILABLE))
    }

    fun treeSelected(token: String?, resultCode: Int, data: Intent?) {
        mainThread()
        val request = launchedPicker ?: return
        if (token == null || request.token != token || request.reference != null) return
        val discarded = launchedPickerDiscarded
        launchedPicker = null
        launchedPickerDiscarded = false
        if (discarded || resultCode != Activity.RESULT_OK) return
        val uri = data?.data
        if (uri == null || uri.scheme != "content" ||
            (data?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
            showFailure(LegacyImportFailure(LegacyImportErrorCode.UNSAFE_PATH))
            return
        }
        perform {
            _ui.value = LegacyImportUi(LegacyImportUiPhase.Inspecting)
            stopping = false
            publicationAttempted = false
            val job = io { access.beginLegacyImport() }
            current = job
            if (stopping) return@perform
            val cancellation = LegacyDocumentCancellation()
            documentCancellation = cancellation
            val reader = LegacyProjectDocuments(app, job.stagingPath, cancellation)
            documents = reader
            val staged = io { reader.stageManifest(uri) }
            manifest = staged
            if (stopping) return@perform
            val inspected = io { access.inspectLegacyImport(job.jobId) }
            check(inspected.sourceSha256 == staged.sha256 && inspected.manifestName == staged.manifestName)
            inspection = inspected
            if (stopping) return@perform
            selections.clear()
            for (reference in inspected.references) {
                if (stopping) return@perform
                selections[reference.reference] = io {
                    reader.resolveReference(reference.reference, reference.sourcePath)
                }
            }
            if (!stopping) showReview()
        }
    }

    fun fileSelected(token: String?, resultCode: Int, data: Intent?) {
        mainThread()
        val request = launchedPicker ?: return
        if (token == null || request.token != token) return
        val referenceId = request.reference ?: return
        val discarded = launchedPickerDiscarded
        launchedPicker = null
        launchedPickerDiscarded = false
        if (discarded || resultCode != Activity.RESULT_OK) return
        val reference = inspection?.references?.singleOrNull { it.reference == referenceId } ?: return
        val reader = documents ?: return
        perform {
            _ui.value = _ui.value?.copy(phase = LegacyImportUiPhase.Inspecting)
            val resolution = io {
                reader.acceptPickedFile(reference.reference, reference.sourcePath, resultCode, data)
            }
            if (!stopping) {
                selections[reference.reference] = resolution
                showReview()
            }
        }
    }

    private fun showReview() {
        val inspected = requireNotNull(inspection)
        val choices = inspected.references.map { reference ->
            val selected = selections[reference.reference] as? LegacyReferenceResolution.Selected
            LegacyImportSelectionUi(
                reference.reference, reference.sourcePath,
                selected?.let { it.metadata.displayName?.takeIf(String::isNotBlank) ?: reference.sourcePath },
            )
        }
        var total: Long? = 0L
        for (reference in inspected.references) {
            val bytes = (selections[reference.reference] as? LegacyReferenceResolution.Selected)?.metadata?.sizeBytes
            total = if (total != null && bytes != null && bytes >= 0) {
                try { Math.addExact(total, bytes) } catch (_: ArithmeticException) { null }
            } else null
        }
        _ui.value = LegacyImportUi(
            phase = LegacyImportUiPhase.Review, name = inspected.name,
            mediaCount = inspected.references.count { it.kind == LegacyImportKind.MEDIA },
            fontCount = inspected.references.count { it.kind == LegacyImportKind.FONT },
            coverCount = inspected.references.count { it.kind == LegacyImportKind.PICTURE_COVER },
            selections = choices, estimatedBytes = total,
        )
    }

    fun publish() {
        mainThread()
        if (!idle() || _ui.value?.phase != LegacyImportUiPhase.Review || launchedPicker != null) return
        val job = current ?: return
        val reader = documents ?: return
        val source = manifest ?: return
        val references = inspection?.references ?: return
        val selected = references.map {
            selections[it.reference] as? LegacyReferenceResolution.Selected ?: return
        }
        perform {
            _ui.value = _ui.value?.copy(phase = LegacyImportUiPhase.Copying,
                copiedFiles = 0, totalFiles = selected.size)
            val staged = mutableListOf<LegacyStagedAsset>()
            for (file in selected) {
                if (stopping) return@perform
                staged += io { reader.stageAsset(file) }
                if (!stopping) _ui.value = _ui.value?.copy(copiedFiles = staged.size)
            }
            if (stopping) return@perform
            _ui.value = _ui.value?.copy(phase = LegacyImportUiPhase.Verifying)
            val verified = io { reader.verifyForPublication(source, staged) }
            if (stopping) return@perform
            val request = LegacyImportRequest(
                verified.sourceSha256,
                verified.bindings.map { LegacyImportBinding(it.reference, it.stagedPath, it.bytes, it.sha256) },
            )
            _ui.value = _ui.value?.copy(phase = LegacyImportUiPhase.Publishing)
            publicationAttempted = true
            publicationInFlight = true
            val outcome = try {
                io { access.publishLegacyImport(job.jobId, request) }
            } finally {
                publicationInFlight = false
            }
            if (!stopping) complete(outcome)
        }
    }

    /**
     * First close and await provider IO. Publication receives its cooperative
     * native cancellation flag while its worker is still alive. Only after
     * that worker returns may native cancellation remove owned staging.
     */
    fun cancel() {
        mainThread()
        val state = _ui.value ?: return
        if (!state.canCancel || cancellationOperation?.isActive == true) return
        stopping = true
        if (launchedPicker != null) launchedPickerDiscarded = true
        documentCancellation?.requestCancellation()
        _picker.value = null
        _ui.value = state.copy(phase = LegacyImportUiPhase.Cancelling, canCancel = false)
        val running = operation
        cancellationOperation = app.scope.launch(Dispatchers.Main.immediate) {
            try {
                io { documentCancellation?.cancelAndAwait() }
                val first = if (publicationInFlight && current != null) {
                    io { access.cancelLegacyImport(requireNotNull(current).jobId) }
                } else null
                running?.join()
                val job = current
                if (job == null) {
                    clearCurrent()
                    _ui.value = null
                } else {
                    val result = if (first != null && first.state != LegacyImportCancellationState.REQUESTED) {
                        first
                    } else io { access.cancelLegacyImport(job.jobId) }
                    acceptCancellation(result)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (!reconcileMissingJob(error)) showFailure(error, forceReadback = current != null)
            } finally {
                stopping = false
                cancellationOperation = null
            }
        }
    }

    private suspend fun acceptCancellation(result: LegacyImportCancellation) {
        when (result.state) {
            LegacyImportCancellationState.CANCELLED -> {
                clearCurrent()
                _ui.value = null
                _pending.value = io { access.recoverLegacyImports() }
            }
            LegacyImportCancellationState.PUBLISHED -> complete(requireNotNull(result.outcome))
            LegacyImportCancellationState.REQUESTED -> showFailure(
                LegacyImportFailure(LegacyImportErrorCode.RECOVERY_REQUIRED), forceReadback = true,
            )
        }
    }

    fun showPending() {
        mainThread()
        if (!idle() || _ui.value != null) return
        perform {
            val jobs = io { access.recoverLegacyImports() }
            _pending.value = jobs
            if (jobs.isNotEmpty()) showRecoveryChoice(jobs)
        }
    }

    private fun showRecoveryChoice(jobs: List<LegacyImportJob>) {
        _ui.value = LegacyImportUi(
            LegacyImportUiPhase.RecoveryChoice, canCancel = false, canRetry = true,
            recoveryJobs = jobs.map { LegacyImportRecoveryUi(it.jobId, null) },
        )
    }

    fun checkCurrent() {
        mainThread()
        current?.let { checkRecovery(it.jobId) }
    }

    fun checkRecovery(jobId: String) {
        mainThread()
        if (!idle()) return
        if (current?.jobId != jobId && _pending.value.none { it.jobId == jobId }) return
        perform {
            _ui.value = LegacyImportUi(LegacyImportUiPhase.Recovering, canCancel = false)
            // Refresh the durable phase: finish may have moved the job to
            // cleanup-only before its previous caller received an error.
            val jobs = io { access.recoverLegacyImports() }
            _pending.value = jobs
            val refreshed = jobs.singleOrNull { it.jobId == jobId }
            if (refreshed == null) {
                showEndedJob()
                return@perform
            }
            current = refreshed
            if (requireNotNull(current).phase == LegacyImportPhase.CLEANUP_PENDING) {
                io { documentCancellation?.cancelAndAwait() }
                io { access.finishLegacyImport(jobId) }
                clearCurrent()
                _pending.value = jobs.filterNot { it.jobId == jobId }
                _ui.value = null
                return@perform
            }
            if (requireNotNull(current).phase == LegacyImportPhase.STAGING) {
                // No publication request has been persisted in this phase.
                // Stop any current reader, then ask the native owner to
                // confirm cancellation before offering a fresh selection.
                io { documentCancellation?.cancelAndAwait() }
                val cancellation = io { access.cancelLegacyImport(jobId) }
                if (cancellation.state == LegacyImportCancellationState.CANCELLED) {
                    clearCurrent()
                    _pending.value = jobs.filterNot { it.jobId == jobId }
                    _ui.value = LegacyImportUi(LegacyImportUiPhase.Failed,
                        error = LegacyImportUiError.Generic, canCancel = false, canRetry = true)
                } else acceptCancellation(cancellation)
                return@perform
            }
            publicationAttempted = true
            val recovery = io { access.readBackLegacyImport(jobId) }
            current = recovery.job
            if (recovery.outcome != null) {
                complete(recovery.outcome)
            } else if (recovery.canPublish) {
                // Original provider grants are never reconstructed from a
                // durable job. A fresh selection is required before retrying.
                io { documentCancellation?.cancelAndAwait() }
                val cancelled = io { access.cancelLegacyImport(jobId) }
                if (cancelled.state == LegacyImportCancellationState.CANCELLED) {
                    clearCurrent()
                    _pending.value = io { access.recoverLegacyImports() }
                    _ui.value = LegacyImportUi(LegacyImportUiPhase.Failed,
                        error = LegacyImportUiError.Generic, canCancel = false, canRetry = true)
                } else acceptCancellation(cancelled)
            } else {
                showFailure(LegacyImportFailure(LegacyImportErrorCode.RECOVERY_REQUIRED), forceReadback = true)
            }
        }
    }

    private suspend fun complete(outcome: LegacyImportOutcome) {
        val job = requireNotNull(current)
        _ui.value = (_ui.value ?: LegacyImportUi(LegacyImportUiPhase.Publishing)).copy(
            phase = LegacyImportUiPhase.Publishing, canCancel = false,
        )
        // Native finish rechecks the published manifest, assets and recents
        // before removing this job. Any failure keeps the recoverable state.
        io { documentCancellation?.cancelAndAwait() }
        io { access.finishLegacyImport(job.jobId) }
        clearCurrent()
        completed = outcome
        _pending.value = _pending.value.filterNot { it.jobId == job.jobId }
        _ui.value = LegacyImportUi(
            LegacyImportUiPhase.Complete, name = outcome.name, canCancel = false,
            alreadyImported = outcome.disposition == LegacyImportDisposition.ALREADY_IMPORTED,
        )
    }

    /** A missing ledger proves neither cancellation nor successful publication. */
    private fun showEndedJob() {
        clearCurrent()
        _ui.value = LegacyImportUi(LegacyImportUiPhase.Failed,
            error = LegacyImportUiError.Pending, canCancel = false, canRetry = false)
    }

    private suspend fun reconcileMissingJob(error: Exception): Boolean {
        val job = current ?: return false
        val code = (error as? LegacyImportFailure)?.code
        if (code != LegacyImportErrorCode.JOB_STATE_CHANGED && code != LegacyImportErrorCode.INVALID_JOB) return false
        val jobs = try {
            io { access.recoverLegacyImports() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return false
        }
        _pending.value = jobs
        if (jobs.any { it.jobId == job.jobId }) return false
        showEndedJob()
        return true
    }

    private fun showFailure(error: Exception, forceReadback: Boolean = false) {
        val code = (error as? LegacyImportFailure)?.code
        val documentProblem = (error as? LegacyDocumentException)?.problem
        val pending = forceReadback || publicationAttempted || code in setOf(
            LegacyImportErrorCode.PUBLICATION_UNCERTAIN, LegacyImportErrorCode.REGISTRATION_FAILED,
            LegacyImportErrorCode.RECOVERY_REQUIRED, LegacyImportErrorCode.JOB_STATE_CHANGED,
        )
        val displayError = when {
            pending -> LegacyImportUiError.Pending
            documentProblem in setOf(LegacyDocumentProblem.SOURCE_CHANGED, LegacyDocumentProblem.COPY_MISMATCH,
                LegacyDocumentProblem.STAGING_CHANGED) ||
            code in setOf(LegacyImportErrorCode.SOURCE_CHANGED, LegacyImportErrorCode.CHECKSUM_MISMATCH) ->
                LegacyImportUiError.Changed
            code in setOf(LegacyImportErrorCode.DESTINATION_CONFLICT, LegacyImportErrorCode.IDENTITY_CONFLICT,
                LegacyImportErrorCode.RECEIPT_MISMATCH) -> LegacyImportUiError.Conflict
            documentProblem in setOf(LegacyDocumentProblem.NO_MANIFEST, LegacyDocumentProblem.AMBIGUOUS_MANIFEST,
                LegacyDocumentProblem.INVALID_TREE, LegacyDocumentProblem.MANIFEST_LIMIT,
                LegacyDocumentProblem.UNSUPPORTED_SOURCE) ||
            code in setOf(LegacyImportErrorCode.MISSING_MANIFEST, LegacyImportErrorCode.AMBIGUOUS_MANIFEST,
                LegacyImportErrorCode.MALFORMED_MANIFEST, LegacyImportErrorCode.UNSUPPORTED_DOCUMENT,
                LegacyImportErrorCode.INVALID_IDENTITY) -> LegacyImportUiError.Unsupported
            else -> LegacyImportUiError.Generic
        }
        _ui.value = (_ui.value ?: LegacyImportUi(LegacyImportUiPhase.Failed)).copy(
            phase = LegacyImportUiPhase.Failed, error = displayError, canCancel = false,
            canRetry = !pending, requiresReadback = pending && current != null,
        )
    }

    private fun clearCurrent() {
        current = null
        documents = null
        documentCancellation = null
        manifest = null
        inspection = null
        selections.clear()
        publicationAttempted = false
        publicationInFlight = false
        // Keep an already launched activity request until its own callback
        // is consumed. Starting a replacement before that callback returns
        // could bind the old selection to a different job/reference.
        if (launchedPicker != null) launchedPickerDiscarded = true
        _picker.value = null
    }

    fun back() {
        mainThread()
        if (!idle()) return
        current?.let { job ->
            _pending.value = (_pending.value.filterNot { it.jobId == job.jobId } + job)
        }
        clearCurrent()
        completed = null
        _ui.value = null
    }

    fun takeCompletedPath(): String? {
        mainThread()
        if (!idle() || _ui.value?.phase != LegacyImportUiPhase.Complete) return null
        val path = completed?.path ?: return null
        back()
        return path
    }
}
