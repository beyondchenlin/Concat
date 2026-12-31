// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull

internal sealed interface StartupStage {
    object Preparing : StartupStage
    object RecoveryRequired : StartupStage
    // A null outcome allows Compose to start while the engine is still on its IO worker.
    data class Content(val outcome: Result<Unit>?) : StartupStage
}

/** Each window installs Compose exactly once, including when it missed the loading stage. */
internal suspend fun StateFlow<StartupStage>.attachWorkbench(
    recover: () -> Unit,
    install: (Result<Unit>?) -> Unit,
    complete: (Result<Unit>) -> Unit,
) {
    val stage = first { it != StartupStage.Preparing }
    if (stage !is StartupStage.Content) {
        recover()
        return
    }
    install(stage.outcome)
    val result = stage.outcome ?: filterIsInstance<StartupStage.Content>()
        .mapNotNull { it.outcome }.first()
    complete(result)
}

/**
 * Queue engine work before installing the single composition on the caller.
 * The caller may show only loading until this returns the real engine outcome.
 * Cancellation is lifecycle control, never an engine failure to display later.
 * Engine ownership stays in ConcatApplication; this function owns no engine.
 */
internal suspend fun initializeWithContent(
    initialize: suspend () -> Unit,
    installContent: () -> Unit,
    worker: CoroutineDispatcher = Dispatchers.IO,
): Result<Unit> = coroutineScope {
    val outcome = async(worker) {
        try {
            initialize()
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure<Unit>(failure)
        }
    }
    installContent()
    val result = outcome.await()
    ensureActive()
    result
}
