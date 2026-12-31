// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StartupSequenceTest {
    @Test fun replacementDuringEngineLoadOwnsCompletion() = runBlocking {
        withTimeout(3000) {
            val stage = MutableStateFlow<StartupStage>(StartupStage.Preparing)
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val installed = CompletableDeferred<Unit>()
            fun window(name: String) = launch(start = CoroutineStart.UNDISPATCHED) {
                stage.attachWorkbench(
                    recover = { error("unexpected recovery") },
                    install = { assertNull(it); events += "$name install"; installed.complete(Unit) },
                    complete = { it.getOrThrow(); events += "$name ready" },
                )
            }
            val first = window("old")
            val engine = launch {
                val result = initializeWithContent(
                    initialize = { release.await() },
                    installContent = { stage.value = StartupStage.Content(null) },
                )
                stage.value = StartupStage.Content(result)
            }
            installed.await()
            first.cancelAndJoin()
            val next = window("new")
            release.complete(Unit)
            engine.join()
            next.join()
            assertEquals(listOf("old install", "new install", "new ready"), events)
        }
    }

    @Test fun completedStartupDoesNotReinstallLoadingOnRelaunch() = runBlocking {
        val stage = MutableStateFlow<StartupStage>(StartupStage.Content(Result.success(Unit)))
        var installs = 0
        var binds = 0
        repeat(3) {
            stage.attachWorkbench(
                recover = { error("unexpected recovery") },
                install = { check(it != null && it.isSuccess); installs++ },
                complete = { it.getOrThrow(); binds++ },
            )
        }
        assertEquals(3, installs)
        assertEquals(3, binds)
    }

    @Test fun recoveryDoesNotExposeContent() = runBlocking {
        var redirected = false
        MutableStateFlow<StartupStage>(StartupStage.RecoveryRequired).attachWorkbench(
            recover = { redirected = true },
            install = { error("must not open content") },
            complete = { error("must not bind") },
        )
        check(redirected)
    }

    @Test fun originalFailureSurvivesRelaunch() = runBlocking {
        val failure = IllegalStateException("engine")
        val stage = MutableStateFlow<StartupStage>(StartupStage.Content(Result.failure(failure)))
        stage.attachWorkbench(
            recover = { error("unexpected recovery") },
            install = { assertSame(failure, it?.exceptionOrNull()) },
            complete = { assertSame(failure, it.exceptionOrNull()) },
        )
    }
}
