// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import app.concat.editor.ConcatNative
import app.concat.editor.MainActivity
import app.concat.editor.concat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

/** Internal recovery/scheduling UI. No API, database, model store or engine is touched. */
class ProfileTransferActivity : Activity() {
    private val manager get() = applicationContext.concat.profileTransfers
    private lateinit var text: ProfileTransferText
    private lateinit var body: LinearLayout
    private val delivery = ProfileActivityDelivery()
    private var busy = false
    private var localError: String? = null
    private var models = false
    private var history = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        models = savedInstanceState?.getBoolean("models") ?: false
        history = savedInstanceState?.getBoolean("history") ?: true
        text = ProfileTransferText(this)
        // A restored task can open this internal activity before MainActivity.
        // This only installs native context and logging, never an engine.
        perform {
            ConcatNative.init(applicationContext, filesDir.absolutePath)
            if (!manager.startupAttempted()) manager.prepareStartup()
        }
    }
    override fun onDestroy() {
        delivery.close()
        super.onDestroy()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("models", models);outState.putBoolean("history", history)
        super.onSaveInstanceState(outState)
    }
    private fun perform(work: suspend () -> Unit) {
        if (busy) return
        busy = true; localError = null; renderBusy()
        // The application owns the operation across rotations. Closing a screen
        // cannot discard a native publication or its durable recovery state.
        applicationContext.concat.scope.launch(Dispatchers.Main.immediate) {
            try { work() }
            catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                localError = errorKey(manager.failureCode(error))
            } finally {
                busy = false
                if (!isFinishing && !isDestroyed) refresh()
            }
        }
    }
    private fun base() {
        text = ProfileTransferText(this)
        val padding = (20 * resources.displayMetrics.density).toInt()
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            layoutDirection = if (text.language in setOf("ar", "fa", "he", "ur")) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        setContentView(ScrollView(this).apply { addView(body) })
        label(text.text("title"), 24f)
    }
    private fun label(value: String, size: Float = 16f) {
        body.addView(TextView(this).apply { text = value;textSize = size;setPadding(0, 12, 0, 12) })
    }
    private fun button(key: String, enabled: Boolean = true, action: () -> Unit) {
        body.addView(Button(this).apply { text = this@ProfileTransferActivity.text.text(key);isEnabled = enabled;setOnClickListener { action() } })
    }
    private fun renderBusy() {
        base();label(text.text("working"));body.addView(ProgressBar(this))
    }
    private fun refresh() {
        applicationContext.concat.scope.launch(Dispatchers.Main.immediate) {
            val status = try { manager.status() } catch (_: Exception) { null }
            if (isFinishing || isDestroyed) return@launch
            base()
            label(text.text("scope"))
            label(text.text("credentials"))
            label(text.text("projects"))
            label(text.text("restartSteps"))
            localError?.let { label(text.text(it)) }
            if (status == null) {
                label(text.text("errorControl"));button("retry") { perform { manager.prepareStartup() } }
                appInfo();return@launch
            }
            val error = status.error
            if (error != null && error != "ReviewRequired") label(text.text(errorKey(error)))
            if (status.review) {
                val n = NumberFormat.getIntegerInstance(Locale.forLanguageTag(text.language))
                label(text.text("reviewSummary", n.format(status.files), n.format(status.bytes),
                    n.format(status.connections), n.format(status.externalProjects)))
                button("activate", !manager.hasStarted()) { perform { continueIfReady(manager.confirmReview()) } }
            } else if (status.pending) {
                label(text.text(if (manager.hasStarted()) "queued" else "pending"))
                if (!manager.hasStarted()) button("retry") { perform { continueIfReady(manager.prepareStartup()) } }
                if (status.backupPending) button("newDestination") { pickBackup() }
            }
            if (status.canCancel) button("cancelRetain") { perform {
                manager.cancelPending()?.let { continueIfReady(it) }
            } }
            if (!status.pending) {
                if (status.result.isNotEmpty()) label(text.text(when (status.result) {
                    "BACKUP_VERIFIED" -> "backupComplete"
                    "SWITCHED" -> "switchComplete"
                    "CANCELLED_RETAINED" -> "cancelled"
                    else -> "retained"
                }))
                body.addView(CheckBox(this@ProfileTransferActivity).apply {
                    text = this@ProfileTransferActivity.text.text("includeModels");isChecked = models
                    setOnCheckedChangeListener { _, checked -> models = checked }
                })
                body.addView(CheckBox(this@ProfileTransferActivity).apply {
                    text = this@ProfileTransferActivity.text.text("includeHistory");isChecked = history
                    setOnCheckedChangeListener { _, checked -> history = checked }
                })
                button("backup") { pickBackup() }
                button("import") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream"))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_IMPORT) }
                if (status.previous) button("rollback") { perform {
                    manager.scheduleRollback()
                    if (!manager.hasStarted()) continueIfReady(manager.prepareStartup())
                } }
                for (candidate in status.candidates.filter { it.id != status.activeId }) {
                    // The local identifier is not imported archive metadata; no private path is displayed.
                    label(text.text("retainedProfile", candidate.id.take(8)))
                    button("queueActivation") { perform {
                        manager.scheduleActivation(candidate.id)
                        if (!manager.hasStarted()) continueIfReady(manager.prepareStartup())
                    } }
                }
            }
            appInfo()
            if (manager.hasStarted()) button("continue") { openMain() }
        }
    }
    private fun appInfo() = button("appInfo") {
        // Keep external system settings in their own task. After a force-stop,
        // the launcher must reopen the product, not a retained Settings page.
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
    private fun pickBackup() = startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
        .setType("application/zip").addCategory(Intent.CATEGORY_OPENABLE)
        .putExtra(Intent.EXTRA_TITLE, "BK-CUT-profile.bkcutprofile")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK_BACKUP)
    @Deprecated("Normal document result callback retained for this internal activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val kind = when (requestCode) { PICK_BACKUP -> ProfileLedger.Kind.BACKUP;PICK_IMPORT -> ProfileLedger.Kind.IMPORT;else -> return }
        perform {
            manager.scheduleDocument(kind, requireNotNull(data.data), data.flags, models, history)
            // Recovery has no engine; an explicitly reselected backup destination may retry now.
            // A running editor can only queue for the next NEW process.
            if (!manager.hasStarted()) manager.prepareStartup()
        }
    }
    private fun continueIfReady(result: ProfileStartupResult) {
        if (result is ProfileStartupResult.Ready) openMain()
    }
    private fun openMain() {
        delivery.deliver(isFinishing, isDestroyed) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
        }
    }
    private fun errorKey(code: String) = when (code) {
        "NativeUpgradeRequired", "UnsupportedProtocol" -> "errorUpgrade"
        "PlatformUnsupported" -> "errorPlatform"
        "TransferBusy", "SourceBusy" -> "errorBusy"
        "BackupDestinationChanged", "ChooseNewDocument" -> "errorDestination"
        "PersistablePermissionRequired", "DocumentPermissionRequired", "DocumentReadFailed", "DocumentReadbackFailed", "DocumentWriteFailed" -> "errorDocument"
        "UnsupportedSchema", "UnsupportedSnapshot", "InvalidSettings", "InvalidConnections", "InvalidSession" -> "errorUnsupported"
        "ProfileReceiptChanged", "UnsafePath", "LinkedOrUnsupported", "LocalArchiveChanged", "SourceChanged" -> "errorIntegrity"
        "RestartRequired" -> "queued"
        else -> "errorGeneric"
    }
    private companion object { const val PICK_BACKUP = 901;const val PICK_IMPORT = 902 }
}
