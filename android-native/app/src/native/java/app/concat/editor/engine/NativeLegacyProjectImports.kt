// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine

import uniffi.concat_mobile.EditorApi
import uniffi.concat_mobile.MobileImportBinding
import uniffi.concat_mobile.MobileImportCancellation
import uniffi.concat_mobile.MobileImportException
import uniffi.concat_mobile.MobileImportInspection
import uniffi.concat_mobile.MobileImportJob
import uniffi.concat_mobile.MobileImportOutcome
import uniffi.concat_mobile.MobileImportRequest
import uniffi.concat_mobile.MobileProjectImports

/** No paths or success results are synthesized here: every operation delegates
 * to the real native owner, separate from the generic JSON request dispatcher. */
internal class NativeLegacyProjectImports(
    api: EditorApi,
    stagingRoot: String,
    projectsRoot: String,
) : LegacyProjectImportAccess {
    // Creation failures are translated inside the same checked call as the
    // operation. A failed lazy initialization never leaks a different error ABI.
    private val service: MobileProjectImports by lazy {
        api.legacyImports(stagingRoot, projectsRoot)
    }

    override fun beginLegacyImport() = checked {
        service.beginLegacyImport().toLegacy()
    }

    override fun inspectLegacyImport(jobId: String) = checked {
        service.inspectLegacyImport(jobId).toLegacy()
    }

    override fun publishLegacyImport(jobId: String, request: LegacyImportRequest) = checked {
        if (request.bindings.any { it.bytes < 0 }) {
            throw LegacyImportFailure(LegacyImportErrorCode.INVALID_REQUEST)
        }
        service.publishLegacyImport(
            jobId,
            MobileImportRequest(
                request.sourceSha256,
                request.bindings.map {
                    MobileImportBinding(it.reference, it.stagedPath, it.bytes.toULong(), it.sha256)
                },
            ),
        ).toLegacy()
    }

    override fun readBackLegacyImport(jobId: String) = checked {
        val recovered = service.readBackLegacyImport(jobId)
        LegacyImportRecovery(
            job = recovered.job.toLegacy(),
            outcome = recovered.outcome?.toLegacy(),
            canPublish = recovered.canPublish,
        )
    }

    override fun cancelLegacyImport(jobId: String) = checked {
        service.cancelLegacyImport(jobId).toLegacy()
    }

    override fun recoverLegacyImports() = checked {
        service.recoverLegacyImports().map { it.toLegacy() }
    }

    override fun finishLegacyImport(jobId: String) = checked {
        service.finishLegacyImport(jobId)
    }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (error: MobileImportException.Failed) {
        throw LegacyImportFailure(
            code = LegacyImportErrorCode.entries.firstOrNull { it.wireValue == error.code }
                ?: LegacyImportErrorCode.UNAVAILABLE,
            reference = error.reference,
            publishedPath = error.publishedPath,
            detailCategory = error.details,
            cause = error,
        )
    }
}

private fun MobileImportJob.toLegacy() = LegacyImportJob(
    jobId = jobId,
    stagingPath = stagingPath,
    phase = LegacyImportPhase.entries.firstOrNull { it.wireValue == phase }
        ?: throw LegacyImportFailure(
            LegacyImportErrorCode.UNAVAILABLE,
            detailCategory = "unknownNativePhase",
        ),
)

private fun MobileImportInspection.toLegacy() = LegacyImportInspection(
    manifestName = manifestName,
    sourceSha256 = sourceSha256,
    name = name,
    persistentProjectId = persistentProjectId,
    references = references.map { source ->
        LegacyImportReference(
            reference = source.reference,
            kind = LegacyImportKind.entries.firstOrNull { it.wireValue == source.kind }
                ?: throw LegacyImportFailure(
                    LegacyImportErrorCode.UNAVAILABLE,
                    detailCategory = "unknownNativeReference",
                ),
            sourcePath = source.sourcePath,
        )
    },
)

private fun MobileImportOutcome.toLegacy() = LegacyImportOutcome(
    disposition = LegacyImportDisposition.entries.firstOrNull { it.wireValue == disposition }
        ?: throw LegacyImportFailure(
            LegacyImportErrorCode.UNAVAILABLE,
            detailCategory = "unknownNativeDisposition",
        ),
    path = path,
    fingerprint = fingerprint,
    name = name,
    persistentProjectId = persistentProjectId,
)

private fun MobileImportCancellation.toLegacy() = LegacyImportCancellation(
    jobId = jobId,
    state = LegacyImportCancellationState.entries.firstOrNull { it.wireValue == state }
        ?: throw LegacyImportFailure(
            LegacyImportErrorCode.UNAVAILABLE,
            detailCategory = "unknownNativeCancellation",
        ),
    outcome = outcome?.toLegacy(),
)
