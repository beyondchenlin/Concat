// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine

/**
 * Product-owned native import operations. Every call belongs on a background
 * thread. No operation opens an editing session or restores a content grant.
 * The native owner allocates both roots; callers can supply only a job id,
 * the exact manifest digest and the assets copied into that job's input folder.
 */
interface LegacyProjectImportAccess {
    fun beginLegacyImport(): LegacyImportJob
    fun inspectLegacyImport(jobId: String): LegacyImportInspection
    fun publishLegacyImport(jobId: String, request: LegacyImportRequest): LegacyImportOutcome
    fun readBackLegacyImport(jobId: String): LegacyImportRecovery
    fun cancelLegacyImport(jobId: String): LegacyImportCancellation
    fun recoverLegacyImports(): List<LegacyImportJob>
    /** CLEANUP_PENDING only completes an already-authorized private cleanup. */
    fun finishLegacyImport(jobId: String)
}

enum class LegacyImportPhase(val wireValue: String) {
    STAGING("staging"),
    PREPARED("prepared"),
    PUBLISHING("publishing"),
    RECOVERY_REQUIRED("recoveryRequired"),
    REGISTERED("registered"),
    /** Publication+registration or non-publication+cancellation was confirmed.
     * Only private input cleanup remains; no source or fresh outcome is returned. */
    CLEANUP_PENDING("cleanupPending"),
}

enum class LegacyImportKind(val wireValue: String) {
    MEDIA("media"),
    FONT("font"),
    PICTURE_COVER("pictureCover"),
}

enum class LegacyImportDisposition(val wireValue: String) {
    PUBLISHED("published"),
    ALREADY_IMPORTED("alreadyImported"),
}

enum class LegacyImportCancellationState(val wireValue: String) {
    REQUESTED("requested"),
    CANCELLED("cancelled"),
    PUBLISHED("published"),
}

/** Error codes are data for localization, never raw provider/native messages. */
enum class LegacyImportErrorCode(val wireValue: String) {
    INVALID_CONTEXT("invalidContext"),
    UNSAFE_PATH("unsafePath"),
    AMBIGUOUS_MANIFEST("ambiguousManifest"),
    MISSING_MANIFEST("missingManifest"),
    MALFORMED_MANIFEST("malformedManifest"),
    UNSUPPORTED_DOCUMENT("unsupportedDocument"),
    INVALID_IDENTITY("invalidIdentity"),
    SOURCE_CHANGED("sourceChanged"),
    MISSING_BINDING("missingBinding"),
    AMBIGUOUS_BINDING("ambiguousBinding"),
    UNEXPECTED_BINDING("unexpectedBinding"),
    CHECKSUM_MISMATCH("checksumMismatch"),
    DESTINATION_CONFLICT("destinationConflict"),
    IDENTITY_CONFLICT("identityConflict"),
    RECEIPT_MISMATCH("receiptMismatch"),
    CANCELLED("cancelled"),
    IO_BEFORE_PUBLICATION("ioBeforePublication"),
    PUBLICATION_UNCERTAIN("publicationUncertain"),
    BUSY("busy"),
    INVALID_JOB("invalidJob"),
    INVALID_REQUEST("invalidRequest"),
    JOB_STORAGE_FAILED("jobStorageFailed"),
    JOB_STATE_CHANGED("jobStateChanged"),
    RECOVERY_REQUIRED("recoveryRequired"),
    REGISTRATION_FAILED("registrationFailed"),
    REGISTRY_UNAVAILABLE("registryUnavailable"),
    UNAVAILABLE("unavailable"),
}

/** stagingPath is the native-created input folder, not the job ledger folder. */
data class LegacyImportJob(
    val jobId: String,
    val stagingPath: String,
    val phase: LegacyImportPhase,
)

data class LegacyImportReference(
    val reference: String,
    val kind: LegacyImportKind,
    val sourcePath: String,
)

data class LegacyImportInspection(
    val manifestName: String,
    val sourceSha256: String,
    val name: String,
    val persistentProjectId: String?,
    val references: List<LegacyImportReference>,
)

/** stagedPath is relative to LegacyImportJob.stagingPath. */
data class LegacyImportBinding(
    val reference: String,
    val stagedPath: String,
    val bytes: Long,
    val sha256: String,
)

data class LegacyImportRequest(
    val sourceSha256: String,
    val bindings: List<LegacyImportBinding>,
)

/** Returned only after native readback and durable recent-project registration. */
data class LegacyImportOutcome(
    val disposition: LegacyImportDisposition,
    val path: String,
    val fingerprint: String,
    val name: String,
    val persistentProjectId: String,
)

/**
 * An outcome means the published target was fully verified and registered.
 * canPublish means native reconciliation proved there is no completed target.
 * No result authorizes re-reading an original source without a current grant.
 * readBack refuses CLEANUP_PENDING: its inputs may already have been removed.
 * That phase supports only finish, without claiming a new full target check.
 */
data class LegacyImportRecovery(
    val job: LegacyImportJob,
    val outcome: LegacyImportOutcome?,
    val canPublish: Boolean,
)

data class LegacyImportCancellation(
    val jobId: String,
    val state: LegacyImportCancellationState,
    val outcome: LegacyImportOutcome?,
)

/** A failed registration can name an already published target. Keep its job. */
class LegacyImportFailure(
    val code: LegacyImportErrorCode,
    val reference: String? = null,
    val publishedPath: String? = null,
    val detailCategory: String? = null,
    cause: Throwable? = null,
) : RuntimeException(code.wireValue, cause)
