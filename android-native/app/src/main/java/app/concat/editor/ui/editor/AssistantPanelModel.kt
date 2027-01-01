// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.concat.editor.engine.AssistantBridge
import app.concat.editor.settings.MobileLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray?.assistantObjects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject?.assistantString(key: String): String =
    if (this == null || isNull(key)) "" else optString(key)

private val knownError = Regex("""(?:agent|permission|script|runtime|modelSettings|catalogue)\.[A-Za-z0-9]+""")
internal fun assistantError(value: String): String =
    knownError.find(value)?.value ?: "agent.errorUnexpected"

internal data class SendIntent(
    val text: String,
    val edit: Boolean,
    val writing: Boolean,
    val rewrite: Boolean,
    val modelId: String,
    val version: ULong,
    val label: String,
    val model: String,
    val references: List<String>,
    val draftEpoch: Long,
    val sessionId: String,
    val connectionEpoch: Long,
    val posterSource: String? = null,
)

internal data class WritingInspection(val title: String, val text: String, val version: ULong?, val candidate: String?)

internal class AssistantPanelModel(
    private val bridge: AssistantBridge,
    private val path: String,
    private val locale: MobileLocale,
    private val scope: CoroutineScope,
    private val onNativeEdit: () -> Unit,
) {
    private val actions = Mutex()
    private val refreshes = Mutex()
    var runtime by mutableStateOf(JSONObject().put("phase", "disconnected").put("closed", true))
        private set
    var models by mutableStateOf(JSONObject())
        private set
    // An empty placeholder is not a completed read of the model catalogue.
    var modelCatalogReady by mutableStateOf(false)
        private set
    private var connectionRequested by mutableStateOf(false)
    private var openingConnection by mutableStateOf(false)
    val startupPending: Boolean get() = AssistantConnectionPresentation.startupPending(connectionRequested, openingConnection)
    val statusKey: String get() = AssistantConnectionPresentation.statusKey(
        connectionRequested, openingConnection, phase, recoveryPresentation, running, runtime.assistantString("taskTitle"))
    val missingModelConfirmed: Boolean get() = AssistantConnectionPresentation.missingModelConfirmed(
        connectionRequested, openingConnection, modelCatalogReady, selectedModel != null)
    private val nativeFailed: Boolean get() = error.isNotBlank() || runtime.assistantString("error").isNotBlank()
    private val approvalPending: Boolean get() = runtime.optJSONObject("permission").assistantString("pendingId").isNotEmpty()
    val showStartupSpinner: Boolean get() = AssistantConnectionPresentation.showSpinner(
        connectionRequested, openingConnection, phase, recoveryPresentation, runtime.optBoolean("loaded"),
        modelCatalogReady, running, approvalPending, nativeFailed)
    val showEmptyGuide: Boolean get() {
        val p = runtime.optJSONObject("presentation")
        return AssistantConnectionPresentation.showEmptyGuide(showStartupSpinner,
            p?.optJSONArray("messages") != null, ready, running, approvalPending,
            nativeFailed, p?.optJSONArray("messages")?.length() == 0 &&
                p.assistantString("partialText").isBlank())
    }
    val showMissingModel: Boolean get() = !showStartupSpinner && missingModelConfirmed && !nativeFailed && ready
    private val recoveryPresentation: String get() = runtime.assistantString("recoveryPresentation")
    val recoverySnapshotId: String get() = runtime.optJSONObject("recovery").assistantString("snapshotId")
    val showRecoveryReview: Boolean get() = AssistantConnectionPresentation.showRecoveryReview(phase, recoveryPresentation)
        && !runtime.optBoolean("closed") && !runtime.optBoolean("released") &&
        recoverySnapshotId.isNotBlank() && runtime.optJSONObject("recovery").assistantString("projectPath") == path
    fun isCurrentRecovery(id: String): Boolean = showRecoveryReview && id.isNotBlank() && id == recoverySnapshotId

    // Reopening the already verified live session is a presentation action,
    // not a new connection. Explicit settings/retry actions still refresh.
    fun openPresentation() {
        if (AssistantConnectionPresentation.reuseReady(ready, runtime.optBoolean("loaded"),
                modelCatalogReady, openingConnection, runtime.optBoolean("released"), nativeFailed)) return
        if (connectionRequested && !nativeFailed &&
            (running || approvalPending || phase in listOf("loading", "new", "acquiring", "activating", "recovery", "stopping"))) return
        connect()
    }
    private var connectionEpoch = 0L
    private var modelGrant by mutableStateOf<AssistantComposerLogic.Grant?>(null)
    var modelId by mutableStateOf("")
        private set
    fun chooseModel(id: String) {
        if (id != modelId) { modelGrant = null; modelId = id }
    }
    fun revokeGrant() { modelGrant = null }
    val granted: Boolean get() = ready && modelGrant?.matches(
        runtime.assistantString("sessionId"), modelId, models.assistantString("version"), connectionEpoch) == true
    private fun intentIsCurrent(intent: SendIntent): Boolean =
        ready && modelCatalogReady && !startupPending && !showStartupSpinner && !stopping && !running && pendingInput == null && pendingWrites == 0 && !syncFailed &&
            intent.modelId == modelId && intent.version.toString() == models.assistantString("version") &&
            intent.sessionId == runtime.assistantString("sessionId") && intent.connectionEpoch == connectionEpoch &&
            (intent.writing || intent.draftEpoch == inputEpoch)

    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    var writingError by mutableStateOf("")
        private set
    var input by mutableStateOf("")
        private set
    var references by mutableStateOf(emptyList<String>())
        private set
    private var inputEpoch = 0L
    private var pendingInput by mutableStateOf<Pair<String, SendIntent>?>(null)
    val awaitingAdmission get() = pendingInput != null
    var stopping by mutableStateOf(false)
        private set

    var manuscript by mutableStateOf(JSONObject())
        private set
    var text by mutableStateOf("")
        private set
    var history by mutableStateOf(JSONObject())
        private set
    var inspection by mutableStateOf<WritingInspection?>(null)
    var pendingWrites by mutableStateOf(0)
        private set
    var syncFailed by mutableStateOf(false)
        private set
    private var editEpoch = 0L
    private var writingRevision = ""
    private var pendingWritingRefresh = false
    private var editorChange = 0L
    private var boundSession = ""
    var writingOpen by mutableStateOf(false)
        private set

    val phase: String get() = runtime.optString("phase", "disconnected")
    val running: Boolean get() = runtime.optBoolean("taskRunning") || runtime.optBoolean("writingPending")
    val ready: Boolean get() = phase == "ready" && !runtime.optBoolean("closed")
    val dirty: Boolean get() = syncFailed || manuscript.optBoolean("dirty") || text != manuscript.optString("text")
    val canWrite: Boolean get() = !busy && !running && pendingWrites == 0 && !syncFailed
    val availableModels: List<JSONObject> get() = models.optJSONArray("channels").assistantObjects()
    val selectedModel: JSONObject? get() = availableModels.firstOrNull { it.optString("id") == modelId }
    val canSend: Boolean get() = ready && modelCatalogReady && !startupPending && !showStartupSpinner && !busy && !stopping && !running && pendingInput == null && pendingWrites == 0
        && !syncFailed && selectedModel != null

    fun typeInput(value: String) {
        if (value.toByteArray(Charsets.UTF_8).size > 256 * 1024) return
        input = value; inputEpoch++
    }
    fun changeReferences(value: List<String>) { references = value.distinct().take(50); inputEpoch++ }
    private suspend fun nativeModels() {
        val next = withContext(Dispatchers.IO) { JSONObject(bridge.models()) }
        if (next.optJSONArray("channels") == null || next.assistantString("version").toULongOrNull() == null)
            throw IllegalStateException("agent.errorUnexpected")
        if (next.assistantString("version") != models.assistantString("version")) revokeGrant()
        models = next
        if (availableModels.none { it.optString("id") == modelId }) {
            chooseModel(next.assistantString("default").takeIf { id -> availableModels.any { it.optString("id") == id } }
                ?: availableModels.firstOrNull()?.optString("id").orEmpty())
        }
        modelCatalogReady = true
    }
    private suspend fun readWriting(force: Boolean = false) {
        val next = withContext(Dispatchers.IO) { JSONObject(bridge.manuscript()) }
        if (pendingWrites == 0 && (!syncFailed || force)) {
            manuscript = next
            text = next.optString("text")
            if (force) syncFailed = false
        }
        history = withContext(Dispatchers.IO) { JSONObject(bridge.history()) }
    }

    /** Snapshot is read only after a real event or an explicit user action.
     * It never asks the provider for status. */
    suspend fun refresh() = refreshes.withLock {
        val next = withContext(Dispatchers.IO) { JSONObject(bridge.snapshot()) }
        val currentSession = next.assistantString("sessionId")
        if (next.assistantString("path").let { it.isNotEmpty() && it != path }) return@withLock
        if (currentSession != boundSession) {
            revokeGrant()
            boundSession = currentSession
            editorChange = 0L
            writingRevision = ""
            pendingWritingRefresh = false
        }
        runtime = next
        if (next.optBoolean("closed") || next.optBoolean("released") || next.assistantString("phase") == "stopping") revokeGrant()
        if (next.optBoolean("released") || next.assistantString("phase") == "disconnected") stopping = false
        val accepted = next.assistantString("acceptedId")
        pendingInput?.let { (id, intent) ->
            if (accepted == id) {
                if (!intent.writing && inputEpoch == intent.draftEpoch) {
                    input = ""; references = emptyList(); inputEpoch++
                }
                pendingInput = null
            } else if (!next.optBoolean("taskRunning") && !next.optBoolean("waitingForReady")) {
                // No native admission receipt: keep all of the submitted draft.
                pendingInput = null
            }
        }
        val change = next.assistantString("editorChange").toLongOrNull() ?: 0L
        if (change > editorChange) { editorChange = change; onNativeEdit() }
        if (change < editorChange) editorChange = change
        val writing = next.assistantString("writingRevision")
        if (writing != writingRevision && writing.isNotEmpty()) {
            writingRevision = writing
            val issue = next.assistantString("writingError")
            writingError = if (issue.isBlank()) "" else assistantError(issue)
            pendingWritingRefresh = true
        }
        if (pendingWritingRefresh && writingOpen && pendingWrites == 0 && !syncFailed) {
            readWriting()
            pendingWritingRefresh = false
        }
    }

    private fun perform(onFinished: () -> Unit = {}, action: suspend () -> Unit) {
        if (busy || pendingWrites != 0) return
        busy = true; error = ""
        scope.launch {
            try {
                actions.withLock { action() }
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = assistantError(e.message.orEmpty())
                try { refresh() } catch (_: Exception) { }
            } finally { busy = false; onFinished() }
        }
    }

    fun connect() {
        if (busy || pendingWrites != 0 || stopping) return
        // Mark the initial attempt synchronously, before the first native
        // callback. Warm reopens do not replace a verified ready state.
        openingConnection = !connectionRequested || !ready || !modelCatalogReady
        connectionRequested = true
        if (openingConnection) modelCatalogReady = false
        perform(onFinished = { openingConnection = false }) {
            try {
                // A presentation-only reopen reuses the same native owner and its
                // exact model grant. Starting a new owner always revokes consent.
                if (phase == "disconnected" || runtime.optBoolean("closed") || runtime.optBoolean("released")) {
                    connectionEpoch++
                    revokeGrant()
                }
                withContext(Dispatchers.IO) {
                    // The current upstream phone timeline has no lock toggles.
                    // Native bind validates the real session even for an empty set.
                    bridge.connect(path, locale.code, locale.nativeWords(), emptyList())
                }
                nativeModels()
                val draft = withContext(Dispatchers.IO) { JSONObject(bridge.manuscript()) }
                if (pendingWrites == 0 && !syncFailed) {
                    manuscript = draft
                    text = draft.optString("text")
                }
                if (writingOpen) readWriting()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                modelCatalogReady = false
                revokeGrant()
                throw e
            }
        }
    }

    fun openWriting() {
        writingOpen = true
        if (busy || pendingWrites > 0) return
        perform { readWriting() }
    }
    fun leaveWriting() { writingOpen = false }

    fun prepareSend(edit: Boolean, writing: Boolean = false, instruction: String = "", rewrite: Boolean = false): SendIntent? {
        if (!canSend) return null
        val selected = selectedModel ?: return null
        val version = models.assistantString("version").toULongOrNull() ?: return null
        val body = if (writing) instruction else input
        if (body.isBlank()) return null
        return SendIntent(body, edit, writing, rewrite, selected.optString("id"), version,
            selected.optString("label"), selected.optString("model"), if (writing) emptyList() else references,
            inputEpoch, runtime.assistantString("sessionId"), connectionEpoch)
    }
    fun send(intent: SendIntent, authorize: Boolean = false) = perform {
        if (!intentIsCurrent(intent) || (!authorize && !granted)) {
            error = "agent.connectAndReview"
            return@perform
        }
        // The underlying native call checks the configuration version, exact
        // project, ready state and permissions again. A remembered UI grant
        // cannot submit on a stale model or bypass native write approval.
        if (intent.writing && intent.posterSource != null) {
            if (dirty && text != intent.posterSource) {
                error = "script.unsaved"
                return@perform
            }
            val updated = withContext(Dispatchers.IO) {
                preparePosterSource(bridge, intent.posterSource)
            }
            applyWriting(updated)
        }
        val id = withContext(Dispatchers.IO) {
            if (intent.writing) bridge.generate(intent.text, intent.rewrite, intent.modelId, intent.version)
            else bridge.send(intent.text, intent.edit, intent.modelId, intent.version, intent.references)
        }
        if (authorize) modelGrant = AssistantComposerLogic.Grant(intent.sessionId,
            intent.modelId, intent.version.toString(), intent.connectionEpoch)
        pendingInput = id to intent
    }
    fun decide(id: String, approved: Boolean) = perform {
        withContext(Dispatchers.IO) { bridge.decideTool(id, approved) }
    }
    fun permission(mode: Int) = perform { withContext(Dispatchers.IO) { bridge.setToolMode(mode) } }
    fun recover(id: String, decision: String) = perform {
        if (!isCurrentRecovery(id)) {
            error = "agent.errorRecoveryChanged"
            return@perform
        }
        withContext(Dispatchers.IO) { bridge.confirmRecovery(id, decision) }
    }
    fun inspectRecovery() = perform {
        if (showRecoveryReview) withContext(Dispatchers.IO) { bridge.inspectRecovery() }
    }

    /** Stop may interrupt a native request even while a different UI action
     * is blocked. Do not wait on the user-action mutex before revoking. */
    fun stop(after: (() -> Unit)? = null, failed: (() -> Unit)? = null) {
        if (stopping) return
        stopping = true
        revokeGrant()
        connectionEpoch++
        scope.launch {
            try {
                withContext(Dispatchers.IO) { bridge.stop() }
                refresh()
                after?.invoke()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                stopping = false
                error = assistantError(e.message.orEmpty())
                failed?.invoke()
            }
        }
    }

    /** Every native typing event is serialized. If any cannot be recorded,
     * keep the text and fail closed rather than accept a stale candidate. */
    fun typeManuscript(value: String) {
        if (busy || syncFailed || value.toByteArray(Charsets.UTF_8).size > 16 * 1024 * 1024) return
        text = value
        val epoch = ++editEpoch
        pendingWrites++
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val next = actions.withLock {
                    withContext(Dispatchers.IO) { JSONObject(bridge.editManuscript(value)) }
                }
                if (epoch == editEpoch) manuscript = next
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                syncFailed = true
                error = assistantError(e.message.orEmpty())
                withContext(Dispatchers.IO) { bridge.stop() }
            } finally {
                pendingWrites--
                if (pendingWrites == 0 && pendingWritingRefresh && !syncFailed) {
                    try { refresh() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = assistantError(e.message.orEmpty()) }
                }
            }
        }
    }
    private suspend fun applyWriting(value: String) {
        manuscript = JSONObject(value); text = manuscript.optString("text"); syncFailed = false
        history = withContext(Dispatchers.IO) { JSONObject(bridge.history()) }
    }
    fun saveWriting() = perform { applyWriting(withContext(Dispatchers.IO) { bridge.saveManuscript() }) }
    fun selectVersion(version: ULong) = perform {
        applyWriting(withContext(Dispatchers.IO) { bridge.selectVersion(version) }); inspection = null
    }
    fun acceptCandidate(id: String) = perform {
        applyWriting(withContext(Dispatchers.IO) { bridge.acceptCandidate(id) }); inspection = null
    }
    fun discardWriting(after: (() -> Unit)? = null) = perform {
        // No destructive fallback: the user explicitly chose to discard.
        applyWriting(withContext(Dispatchers.IO) { bridge.reloadManuscript(true) })
        after?.invoke()
    }
    fun reloadWriting() = perform {
        applyWriting(withContext(Dispatchers.IO) { bridge.reloadManuscript(false) })
    }
    fun inspectVersion(version: ULong, title: String) = perform {
        inspection = WritingInspection(title, withContext(Dispatchers.IO) { bridge.versionText(version) }, version, null)
    }
    fun inspectCandidate(id: String, title: String) = perform {
        inspection = WritingInspection(title, withContext(Dispatchers.IO) { bridge.candidateText(id) }, null, id)
    }

    suspend fun observe() {
        bridge.changes.collect {
            try { refresh() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = assistantError(e.message.orEmpty()) }
        }
    }
}

/** Called only after the usual model authorization. Never send an unrelated
 * script to the model or change the immutable version selected for editing. */
internal fun preparePosterSource(bridge: AssistantBridge, source: String): String {
    val original = bridge.manuscript()
    val current = JSONObject(original)
    if (current.optBoolean("dirty") && current.optString("text") != source)
        throw IllegalStateException("script.unsaved")
    if (current.optBoolean("saved") && !current.optBoolean("dirty") && current.optString("text") == source)
        return original
    if (current.optString("text") != source) bridge.editManuscript(source)
    return try {
        bridge.saveManuscript()
    } catch (failure: Exception) {
        if (current.optString("text") != source) bridge.editManuscript(current.optString("text"))
        throw failure
    }
}
