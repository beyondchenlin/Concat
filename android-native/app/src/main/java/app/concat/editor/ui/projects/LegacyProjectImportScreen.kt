// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 BK CUT contributors

package app.concat.editor.ui.projects

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Spacing
import java.text.NumberFormat
import java.util.Locale

internal enum class LegacyImportUiPhase {
    Inspecting, Review, Copying, Verifying, Publishing, Cancelling,
    RecoveryChoice, Recovering, Complete, Failed,
}

internal enum class LegacyImportUiError { Generic, Conflict, Changed, Unsupported, Pending }

internal data class LegacyImportSelectionUi(
    val reference: String,
    val sourcePath: String,
    val selectedName: String?,
)

internal data class LegacyImportRecoveryUi(val jobId: String, val name: String?)

internal data class LegacyImportUi(
    val phase: LegacyImportUiPhase,
    val name: String? = null,
    val mediaCount: Int = 0,
    val fontCount: Int = 0,
    val coverCount: Int = 0,
    val selections: List<LegacyImportSelectionUi> = emptyList(),
    val estimatedBytes: Long? = null,
    val copiedFiles: Int = 0,
    val totalFiles: Int = 0,
    val recoveryJobs: List<LegacyImportRecoveryUi> = emptyList(),
    val error: LegacyImportUiError? = null,
    val canCancel: Boolean = true,
    val canRetry: Boolean = false,
    val requiresReadback: Boolean = false,
    val alreadyImported: Boolean = false,
)

/**
 * The native transaction and document reader own all file operations.
 * This panel receives display state and explicit user actions only.
 */
@Composable
internal fun LegacyProjectImportScreen(
    state: LegacyImportUi,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onImport: () -> Unit,
    onChooseDependency: (reference: String) -> Unit,
    onCheckRecovery: (jobId: String) -> Unit,
    onCheckCurrent: () -> Unit,
    onChooseProjectAgain: () -> Unit,
    onOpen: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    val numbers = NumberFormat.getIntegerInstance(Locale.forLanguageTag(locale.code))
    val busy = state.phase in setOf(
        LegacyImportUiPhase.Inspecting, LegacyImportUiPhase.Copying,
        LegacyImportUiPhase.Verifying, LegacyImportUiPhase.Publishing,
        LegacyImportUiPhase.Cancelling, LegacyImportUiPhase.Recovering,
    )
    val backEnabled = !busy || state.canCancel
    BackHandler {
        if (backEnabled) {
            if (busy || state.phase == LegacyImportUiPhase.Review) onCancel() else onBack()
        }
    }
    val title = when (state.phase) {
        LegacyImportUiPhase.Inspecting -> locale.text("bkcut.mobile.importOldProjectInspecting")
        LegacyImportUiPhase.Copying -> locale.text(
            "bkcut.mobile.importOldProjectCopying", state.copiedFiles.toString(), state.totalFiles.toString(),
        )
        LegacyImportUiPhase.Verifying -> locale.text("bkcut.mobile.importOldProjectVerifying")
        LegacyImportUiPhase.Publishing -> locale.text("bkcut.mobile.importOldProjectPublishing")
        LegacyImportUiPhase.Cancelling -> locale.text("bkcut.mobile.importOldProjectCancelling")
        LegacyImportUiPhase.Recovering -> locale.text("bkcut.mobile.importOldProjectRecover")
        LegacyImportUiPhase.Complete -> if (state.alreadyImported) {
            locale.text("bkcut.mobile.importOldProjectExisting")
        } else {
            locale.text("bkcut.mobile.importOldProjectSuccess")
        }
        else -> locale.text("bkcut.mobile.importOldProject")
    }

    Column(
        Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(Spacing.lg),
    ) {
        Text(title, style = ConcatType.title, color = ConcatColors.fg)
        Spacer(Modifier.height(Spacing.md))
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(Spacing.md))
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            state.name?.takeIf { it.isNotBlank() }?.let { name ->
                item { Text(name, style = ConcatType.body, color = ConcatColors.fg) }
            }
            if (state.phase == LegacyImportUiPhase.Review) {
                item {
                    Text(
                        locale.text("bkcut.mobile.importOldProjectSummary",
                            state.mediaCount.toString(), state.fontCount.toString(), state.coverCount.toString()),
                        style = ConcatType.body, color = ConcatColors.fg,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (state.estimatedBytes != null)
                            locale.text("bkcut.mobile.importOldProjectSize", numbers.format(state.estimatedBytes))
                        else locale.text("bkcut.mobile.importOldProjectSizeUnknown"),
                        style = ConcatType.body, color = ConcatColors.fgMuted,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(locale.text("bkcut.mobile.importOldProjectHelp"),
                        style = ConcatType.body, color = ConcatColors.fgMuted)
                    val missing = state.selections.count { it.selectedName == null }
                    if (missing > 0) {
                        Spacer(Modifier.height(8.dp))
                        Text(locale.text("bkcut.mobile.importOldProjectUnresolved", missing.toString()),
                            style = ConcatType.body, color = ConcatColors.fg)
                    }
                }
                items(state.selections, key = { it.reference }) { selection ->
                    Column(Modifier.fillMaxWidth().background(ConcatColors.launchRaised).padding(Spacing.md)) {
                        SelectionContainer {
                            Text(selection.sourcePath,
                                style = ConcatType.body.copy(textDirection = TextDirection.Ltr),
                                color = ConcatColors.fg)
                        }
                        selection.selectedName?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, style = ConcatType.body, color = ConcatColors.fgMuted)
                        }
                        TextButton(onClick = { onChooseDependency(selection.reference) }) {
                            Text(locale.text("bkcut.mobile.importOldProjectLocate"))
                        }
                    }
                }
            }
            if (state.phase == LegacyImportUiPhase.RecoveryChoice) {
                item {
                    Text(locale.text("bkcut.mobile.importOldProjectRecovered"),
                        style = ConcatType.body, color = ConcatColors.fgMuted)
                }
                items(state.recoveryJobs, key = { it.jobId }) { job ->
                    Column(Modifier.fillMaxWidth().background(ConcatColors.launchRaised).padding(Spacing.md)) {
                        Text(job.name ?: locale.text("bkcut.mobile.importOldProject"),
                            style = ConcatType.body, color = ConcatColors.fg)
                        TextButton(onClick = { onCheckRecovery(job.jobId) }) {
                            Text(locale.text("bkcut.mobile.importOldProjectRecover"))
                        }
                    }
                }
            }
            if (state.phase == LegacyImportUiPhase.Failed) {
                item {
                    val message = when (state.error) {
                        LegacyImportUiError.Conflict -> locale.text("bkcut.mobile.importOldProjectConflict")
                        LegacyImportUiError.Changed -> locale.text("bkcut.mobile.importOldProjectChanged")
                        LegacyImportUiError.Unsupported -> locale.text("bkcut.mobile.importOldProjectUnsupported")
                        LegacyImportUiError.Pending -> locale.text("bkcut.mobile.importOldProjectPending")
                        else -> locale.text("bkcut.mobile.importOldProjectError")
                    }
                    Text(message, style = ConcatType.body, color = ConcatColors.fg)
                }
            }
        }
        Spacer(Modifier.height(Spacing.md))
        if (state.phase == LegacyImportUiPhase.Review) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                TextButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                    Text(locale.text("common.cancel"))
                }
                TextButton(onClick = onImport, enabled = state.selections.all { it.selectedName != null },
                    modifier = Modifier.weight(1f)) {
                    Text(locale.text("bkcut.mobile.importOldProjectReady"))
                }
            }
        } else if (busy) {
            TextButton(onClick = onCancel, enabled = state.canCancel,
                modifier = Modifier.fillMaxWidth()) { Text(locale.text("common.cancel")) }
        } else if (state.phase == LegacyImportUiPhase.Complete) {
            TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
                Text(locale.text("start.openProject"))
            }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text(locale.text("mobile.back"))
            }
        } else {
            if (state.requiresReadback) {
                TextButton(onClick = onCheckCurrent, modifier = Modifier.fillMaxWidth()) {
                    Text(locale.text("bkcut.mobile.importOldProjectRecover"))
                }
            }
            if (state.canRetry && !state.requiresReadback) {
                TextButton(onClick = onChooseProjectAgain, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        if (state.phase == LegacyImportUiPhase.RecoveryChoice)
                            locale.text("bkcut.mobile.importOldProject")
                        else locale.text("bkcut.mobile.importOldProjectRetry"),
                    )
                }
            }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text(locale.text("mobile.back"))
            }
        }
    }
}
