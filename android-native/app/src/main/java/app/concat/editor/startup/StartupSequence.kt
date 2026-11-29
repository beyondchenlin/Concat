// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive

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
