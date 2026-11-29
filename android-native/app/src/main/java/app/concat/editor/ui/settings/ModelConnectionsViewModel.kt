// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.concat
import app.concat.editor.settings.ModelSettingsAccess
import app.concat.editor.settings.ModelSettingsBridge
import java.math.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.optionalString(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

internal data class ConnectionDraft(
    val provider: String = "custom",
    val label: String = "",
    val endpoint: String = "",
    val protocol: String = "openai-completions",
    val model: String = "",
    val timeout: String = "60",
    val output: String = "4096",
) {
    companion object {
        fun saved(c: JSONObject) = ConnectionDraft(
            c.getString("provider_id"), c.getString("label"), c.getString("endpoint"), c.getString("protocol"),
            c.getString("model"), BigDecimal.valueOf(c.getLong("request_timeout_ms"), 3).stripTrailingZeros().toPlainString(),
            c.getLong("max_output_tokens").toString(),
        )
        fun preset(p: JSONObject) = ConnectionDraft(
            p.getString("id"), if (p.getString("id") == "custom") "" else p.getString("name"),
            p.getString("endpoint"), p.getString("protocol"),
        )
    }
}

internal data class ConnectionsUi(
    val version: ULong? = null,
    val providers: List<JSONObject> = emptyList(),
    val channels: List<JSONObject> = emptyList(),
    val active: String? = null,
    val selected: String = "",
    val draft: ConnectionDraft = ConnectionDraft(),
    val detail: JSONObject? = null,
    val busy: Boolean = false,
    val network: Boolean = false,
    val needsReload: Boolean = false,
    val message: String? = null,
    val error: String? = null,
) {
    val channel: JSONObject? get() = channels.firstOrNull { it.optString("id") == selected }
    val dirty: Boolean get() = channel?.let { ConnectionDraft.saved(it) != draft }
        ?: (draft != ConnectionDraft())
    val canOperate: Boolean get() = version != null && !busy && !needsReload
    // Model selection alone does not change the account, endpoint or policy.
    val connectionMatches: Boolean get() = channel?.let {
        ConnectionDraft.saved(it).copy(model = draft.model) == draft
    } ?: false
    val saved: Boolean get() = canOperate && connectionMatches
    val credentialScopeMatches: Boolean get() = channel?.let {
        val stored = ConnectionDraft.saved(it)
        stored.provider == draft.provider && stored.protocol == draft.protocol && stored.endpoint == draft.endpoint
    } ?: false
}

internal class ModelConnectionsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.concat
    @Volatile private var access: ModelSettingsBridge? = null
    private val mutable = MutableStateFlow(ConnectionsUi())
    val state: StateFlow<ConnectionsUi> = mutable
    private fun bridge(): ModelSettingsBridge = access ?: (
        (app.api.engine as? ModelSettingsAccess)?.modelSettings ?: error("modelSettings.configurationUnavailable")
    ).also { access = it }
    private fun newDraft(providers: List<JSONObject>) =
        providers.firstOrNull { it.optString("id") == "custom" }?.let { ConnectionDraft.preset(it) } ?: ConnectionDraft()

    private fun project(b: ModelSettingsBridge, raw: String, providers: List<JSONObject>, wanted: String?,
                        message: String? = null): ConnectionsUi {
        val snapshot = JSONObject(raw)
        val version = snapshot.getString("version").toULong()
        val channels = snapshot.optJSONArray("channels").objects()
        val active = snapshot.optionalString("active")
        val proposed = wanted ?: snapshot.optionalString("selected") ?: active
        val chosen = if (proposed == "") null else channels.firstOrNull { it.optString("id") == proposed } ?: channels.firstOrNull()
        val id = chosen?.getString("id") ?: ""
        val detail = chosen?.let { JSONObject(b.details(version, id)) }
        return ConnectionsUi(version, providers, channels, active, id,
            chosen?.let { ConnectionDraft.saved(it) } ?: newDraft(providers), detail,
            message = message ?: snapshot.optionalString("message"))
    }
    private fun errorKey(error: Exception): String =
        Regex("""(?:modelSettings|modelCatalogue|catalogue)\.[A-Za-z0-9]+""").find(error.message.orEmpty())?.value
            ?: "modelSettings.configurationUnavailable"

    private fun operate(network: Boolean = false, cleanup: () -> Unit = {},
                        block: (ModelSettingsBridge, ConnectionsUi) -> ConnectionsUi) {
        val previous = mutable.value
        if (previous.busy) { cleanup(); return }
        mutable.value = previous.copy(busy = true, network = network, message = null, error = null)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                mutable.value = withContext(Dispatchers.IO) { block(bridge(), previous) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never echo endpoint, credential, provider body or exception text.
                mutable.value = previous.copy(busy = false, network = false, needsReload = true,
                    detail = null, error = errorKey(e))
            } finally { cleanup() }
        }
    }

    fun reload() = operate { b, old ->
        val providers = JSONArray(b.providers()).objects()
        project(b, b.snapshot(), providers, old.selected.takeIf { it.isNotEmpty() })
    }

    fun select(id: String) {
        if (!mutable.value.canOperate) return
        operate { b, old -> project(b, b.snapshot(), old.providers, id) }
    }

    fun draft(change: (ConnectionDraft) -> ConnectionDraft) {
        val s = mutable.value
        if (s.canOperate) mutable.value = s.copy(draft = change(s.draft), message = null, error = null)
    }
    fun provider(id: String) {
        val s = mutable.value
        if (!s.canOperate || id == s.draft.provider) return
        val p = s.providers.firstOrNull { it.optString("id") == id } ?: return
        // Switching supplier is a new connection, never overwrite another account.
        mutable.value = s.copy(selected = "", draft = ConnectionDraft.preset(p),
            detail = null, message = null, error = null)
    }
    private fun millis(value: String): UInt {
        val decimal = value.toBigDecimalOrNull() ?: error("modelSettings.invalidTimeout")
        if (decimal.scale() > 3 || decimal < BigDecimal.ONE || decimal > BigDecimal.valueOf(600))
            error("modelSettings.invalidTimeout")
        return decimal.movePointRight(3).longValueExact().toUInt()
    }
    private fun persist(b: ModelSettingsBridge, s: ConnectionsUi, bytes: ByteArray): ConnectionsUi {
        val d = s.draft
        val output = d.output.toUIntOrNull()?.takeIf { it in 1u..1_000_000u }
            ?: error("modelSettings.invalidOutputLimit")
        val raw = b.saveConnection(s.version!!, s.selected, d.provider, d.label, d.protocol,
            d.endpoint, d.model, millis(d.timeout), output, bytes)
        return project(b, raw, s.providers, null)
    }

    fun save() {
        if (!mutable.value.canOperate) return
        operate { b, s -> persist(b, s, ByteArray(0)) }
    }

    /** The old approved flow: native save (including optional scoped key),
     * then explicit directory refresh. No inference/default selection. */
    fun saveAndLoad(bytes: ByteArray) {
        val s = mutable.value
        if (!s.canOperate) { bytes.fill(0); return }
        val epoch = try { access?.networkEpoch() ?: error("modelSettings.readFirst") }
        catch (e: Exception) {
            bytes.fill(0)
            mutable.value = s.copy(error = errorKey(e))
            return
        }
        operate(network = true, cleanup = { bytes.fill(0) }) { b, old ->
            val saved = try { persist(b, old, bytes) } finally { bytes.fill(0) }
            check(saved.selected.isNotEmpty() && saved.version != null)
            try {
                val message = b.requestNetwork(saved.version, saved.selected, "directory", "", epoch)
                project(b, b.snapshot(), saved.providers, saved.selected, message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A directory failure is not a save failure. Reflect actual
                // committed state without repeating the write or the request.
                project(b, b.snapshot(), saved.providers, saved.selected).copy(error = errorKey(e))
            }
        }
    }
    fun credential(bytes: ByteArray) {
        if (!mutable.value.saved) { bytes.fill(0); return }
        operate(cleanup = { bytes.fill(0) }) { b, s ->
            project(b, b.setCredential(s.version!!, s.selected, bytes), s.providers, s.selected)
        }
    }
    fun deleteCredential() {
        if (!mutable.value.saved) return
        operate { b, s -> project(b, b.deleteCredential(s.version!!, s.selected), s.providers, s.selected) }
    }
    fun deleteConnection() {
        if (!mutable.value.saved) return
        operate { b, s -> project(b, b.deleteConnection(s.version!!, s.selected), s.providers, null) }
    }
    fun chooseDefault() {
        val s = mutable.value
        if (!s.saved || s.draft.model.isEmpty()) return
        operate { b, old -> project(b, b.selectModel(old.version!!, old.selected, old.draft.model), old.providers, old.selected) }
    }
    fun capacity(value: String) {
        val s = mutable.value
        if (!s.saved || s.draft.model.isEmpty()) return
        val capacity = if (value.isBlank()) null else value.toUIntOrNull()?.takeIf { it in 1u..100_000_000u }
        if (value.isNotBlank() && capacity == null) {
            mutable.value = s.copy(error = "modelSettings.invalidCapacity")
            return
        }
        operate { b, old -> project(b, b.setContextCapacity(old.version!!, old.selected, old.draft.model, capacity), old.providers, old.selected) }
    }
    fun network(action: String) {
        val s = mutable.value
        if (!s.saved || (action != "directory" && s.draft.model.isBlank())) return
        // Capture before queueing: backing out cancels even a not-yet-started worker.
        val epoch = try { access?.networkEpoch() ?: return } catch (e: Exception) {
            mutable.value = s.copy(error = errorKey(e)); return
        }
        operate(network = true) { b, old ->
            try {
                val message = b.requestNetwork(old.version!!, old.selected, action, old.draft.model, epoch)
                val refreshed = project(b, b.snapshot(), old.providers, old.selected, message)
                if (refreshed.selected == old.selected && refreshed.draft.copy(model = old.draft.model) == old.draft)
                    refreshed.copy(draft = refreshed.draft.copy(model = old.draft.model)) else refreshed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Read committed failure facts, not a guessed verification outcome.
                val refreshed = project(b, b.snapshot(), old.providers, old.selected)
                val chosen = if (refreshed.selected == old.selected && refreshed.draft.copy(model = old.draft.model) == old.draft)
                    refreshed.copy(draft = refreshed.draft.copy(model = old.draft.model)) else refreshed
                chosen.copy(error = errorKey(e))
            }
        }
    }
    fun cancel() { access?.cancel() }
    override fun onCleared() { cancel(); super.onCleared() }
}
