// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shared native embedded request boundary. The original task owner has
//! already authenticated the component, project, invocation and consumed the
//! exact native approval ticket. No method here is exported to model JSON.

use crate::operations::{Admission, Invocation, JournalError, OperationJournal};
use crate::{OwnerToken, SessionOwner};
use concat_api::{Api, ApiError, ErrorCode, Request, Response};
use serde_json::Value;
use std::sync::{Arc, Mutex};

/// Native-only crash observation seam, with the original durable ordering.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum EditCheckpoint {
    /// Intent recorded before any editor callback.
    Intent,
    /// Editor returned, but the receipt is not yet persisted.
    Applied,
    /// Exact editor receipt persisted.
    Receipt,
}

/// Dispatch the original embedded allowlist against a native window borrower.
/// Only the trusted task owner may supply invocation context and journal.
/// An unknown outcome revokes the generation; identical calls never replay.
/// Checkpoints are native test hooks, never model-controlled.
pub fn dispatch_embedded(
    api: &mut Api,
    owner: &SessionOwner,
    token: &OwnerToken,
    journal: &Mutex<Option<Arc<OperationJournal>>>,
    invocation: &Mutex<Option<Invocation>>,
    request: Request,
    checkpoint: impl FnMut(EditCheckpoint, u64, Option<&Value>) -> Result<(), ApiError>,
) -> Result<Value, ApiError> {
    owner
        .with_owned(token, || ())
        .map_err(|error| ApiError::new(ErrorCode::Refused, error.to_string()))?;
    // Defence in depth: hiding a tool in the catalogue is not admission.
    // ProjectGet cannot open a second session: no open/create path is allowed.
    if !matches!(
        &request,
        Request::Version | Request::ProjectGet { .. } | Request::EditApplyGuarded { .. }
    ) {
        return Err(ApiError::new(
            ErrorCode::Refused,
            "this operation is not available to the embedded agent",
        ));
    }
    if matches!(&request, Request::EditApplyGuarded { .. }) {
        let invocation = invocation
            .lock()
            .map_err(|_| ApiError::failed("native invocation state failed"))?
            .clone()
            .ok_or_else(|| {
                ApiError::new(
                    ErrorCode::Refused,
                    "guarded edits require the original Pi invocation context",
                )
            })?;
        let journal = journal
            .lock()
            .map_err(|_| ApiError::failed("native journal state failed"))?
            .clone()
            .ok_or_else(|| {
                ApiError::new(
                    ErrorCode::Refused,
                    "native edit journal is not open after recovery approval",
                )
            })?;
        let result = journaled_edit(
            &journal,
            &invocation,
            request,
            |request| dispatch(api, request),
            checkpoint,
        );
        // An unknown native outcome must not lead to another tool or
        // provider call in this generation. Proven zero-change refusals
        // remain normal tool errors that the user can correct.
        if result.as_ref().is_err_and(|error| !proven_no_change(error)) {
            owner.revoke();
        }
        return result;
    }
    dispatch(api, request)
}

fn dispatch(api: &mut Api, request: Request) -> Result<Value, ApiError> {
    match api.dispatch(request) {
        Response::Result(reply) => {
            serde_json::to_value(reply).map_err(|error| ApiError::failed(error.to_string()))
        }
        Response::Error(error) => Err(error),
    }
}

/// The intent is durably committed before dispatch enters the native editor.
/// Unknown or repeated outcomes never turn into a second edit.
fn journaled_edit(
    journal: &OperationJournal,
    invocation: &Invocation,
    request: Request,
    execute: impl FnOnce(Request) -> Result<Value, ApiError>,
    mut checkpoint: impl FnMut(EditCheckpoint, u64, Option<&Value>) -> Result<(), ApiError>,
) -> Result<Value, ApiError> {
    let Request::EditApplyGuarded {
        path,
        expected_session,
        expected_revision,
        ..
    } = &request
    else {
        return Err(ApiError::new(
            ErrorCode::Refused,
            "the journal accepts only guarded edits",
        ));
    };
    let encoded =
        serde_json::to_value(&request).map_err(|error| ApiError::failed(error.to_string()))?;
    let admission = journal
        .prepare(
            invocation,
            &encoded,
            path,
            *expected_session,
            *expected_revision,
        )
        .map_err(|error| {
            let code = match &error {
                JournalError::NeedsReconciliation { .. } => ErrorCode::Busy,
                JournalError::InvalidInvocation
                | JournalError::ConflictingInvocation
                | JournalError::Owner(_) => ErrorCode::Refused,
                _ => ErrorCode::Failed,
            };
            ApiError::new(code, error.to_string())
        })?;
    let expected = (*expected_session, *expected_revision);
    let operation_id = match admission {
        Admission::New(id) => id,
        Admission::AlreadyApplied { operation_id, .. } => {
            return Err(ApiError::new(
                ErrorCode::Refused,
                format!(
                    "operation {operation_id} was already applied; read the current project before a new plan"
                ),
            ));
        }
        Admission::PreviouslyRejected { error, .. } => {
            return Err(serde_json::from_value(error)
                .map_err(|_| ApiError::failed("native refusal record is invalid"))?);
        }
    };
    checkpoint(EditCheckpoint::Intent, operation_id, None)?;
    let reply = match execute(request) {
        Ok(reply) => reply,
        Err(error) => {
            if proven_no_change(&error) {
                let encoded = serde_json::to_value(&error)
                    .map_err(|failure| ApiError::failed(failure.to_string()))?;
                journal.record_rejected(operation_id, &encoded)
                    .map_err(|failure| ApiError::failed(format!("native edit was refused, but its terminal receipt was not persisted: {failure}")))?;
            }
            return Err(error);
        }
    };
    checkpoint(EditCheckpoint::Applied, operation_id, Some(&reply))?;
    let session = reply
        .get("sessionId")
        .and_then(Value::as_u64)
        .ok_or_else(|| {
            ApiError::failed("native edit reply has no session identity; reconcile the project")
        })?;
    let revision = reply
        .get("revision")
        .and_then(Value::as_u64)
        .ok_or_else(|| {
            ApiError::failed("native edit reply has no revision; reconcile the project")
        })?;
    if (session, revision) == expected {
        journal
            .record_unchanged(operation_id, session, revision, &reply)
            .map_err(|error| {
                ApiError::failed(format!(
                    "native no-op result could not be persisted: {error}"
                ))
            })?;
        return Ok(reply);
    }
    journal.record_receipt(operation_id, session, revision, &reply)
        .map_err(|error| ApiError::failed(format!("native edit applied but its receipt was not persisted: {error}; reconcile before retry")))?;
    checkpoint(EditCheckpoint::Receipt, operation_id, Some(&reply))?;
    Ok(reply)
}

/// These structured codes are audited on the guarded current-window route:
/// Refused and NotOpen precede mutation, and Cancelled only retires a queued
/// ticket. A running timeout is Busy; a lost/failed result is never terminal.
fn proven_no_change(error: &ApiError) -> bool {
    matches!(
        error.code,
        ErrorCode::Refused | ErrorCode::NotOpen | ErrorCode::Invalid | ErrorCode::Cancelled
    )
}
