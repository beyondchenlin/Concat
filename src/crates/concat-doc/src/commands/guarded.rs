// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 BK CAT contributors

//! Native fail-closed plan transaction. It stages one draft, checks each leaf's
//! direct targets and actual effects, and returns a single native commit.
//! Host integration must independently authenticate the plan, compare the live
//! project/session identity, and supply the current locks and approved revision
//! on the owning thread. This module is not a public authorization endpoint.
//! Only the exact native first-format projection is an allowed non-item effect.
//! Only a top-level typed template may create five verified new role lanes.

use std::collections::{BTreeSet, HashSet};
use std::fmt;

use crate::document::{ChangeSet, Document, Draft, Origin, Rejected, Revision, Schema};
use crate::model::{Item, ItemId, LaneId, Model, SequenceId};

use super::clips::{ExactLaneKind, exact_destination, exact_span};
use super::{Applied, Command, CommandError, Outcome, apply_without_hdr, initial_format};

const MAX_BATCH_DEPTH: usize = 16;
const MAX_BATCH_OPERATIONS: usize = 1024;

/// Authority supplied by the already-authorized live session, never by a plan.
pub struct GuardScope<'a> {
    /// The exact native document revision the plan was reviewed against.
    pub revision: Revision,
    /// The timeline the review referred to.
    pub sequence: SequenceId,
    /// The current lock set from the native editor.
    pub locked_lanes: &'a HashSet<LaneId>,
}

/// The refusal of a guarded transaction; no live document was changed.
#[derive(Clone, Debug, PartialEq)]
pub enum GuardError {
    /// The reviewed document revision is stale or the counter is exhausted.
    StaleRevision,
    /// A target is missing or belongs to another timeline.
    TargetChanged,
    /// The plan repeated one clip in a single move/removal operation.
    DuplicateClip,
    /// A direct or indirect effect touches currently locked lanes.
    LockedTracks {
        /// Stable lane identities, sorted for reproducible diagnostics.
        track_ids: Vec<String>,
    },
    /// The operation is outside the admitted native command surface.
    Unsupported,
    /// The operation escaped the permitted native item scope.
    UnsupportedEffect,
    /// A manual placement fallback changed the approved position.
    InexactPlacement,
    /// A nested batch exceeded its pre-existing limits.
    BatchLimit,
    /// The native command or document validation refused the edit.
    Command(CommandError),
}

impl From<CommandError> for GuardError {
    fn from(error: CommandError) -> Self {
        Self::Command(error)
    }
}

impl fmt::Display for GuardError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::StaleRevision => {
                f.write_str("The reviewed document revision is stale or exhausted.")
            }
            Self::TargetChanged => f.write_str("The reviewed clip or timeline target has changed."),
            Self::DuplicateClip => f.write_str("The plan names a clip more than once."),
            Self::LockedTracks { track_ids } => {
                write!(f, "The batch touches locked tracks: {track_ids:?}.")
            }
            Self::Unsupported => {
                f.write_str("This operation is not admitted by the guarded editor.")
            }
            Self::UnsupportedEffect => {
                f.write_str("The edit changed state outside its guarded item scope.")
            }
            Self::InexactPlacement => {
                f.write_str("The edit would not land at its reviewed destination.")
            }
            Self::BatchLimit => {
                f.write_str("The edit batch exceeds its operation or nesting limit.")
            }
            Self::Command(error) => error.fmt(f),
        }
    }
}
impl std::error::Error for GuardError {}

fn lane_in_scope(model: &Model, lane: LaneId, scope: &GuardScope<'_>) -> Result<(), GuardError> {
    if model
        .lanes
        .get(lane)
        .is_some_and(|row| row.sequence == scope.sequence)
    {
        Ok(())
    } else {
        Err(GuardError::TargetChanged)
    }
}

fn clip_in_scope<'a>(
    model: &'a Model,
    id: ItemId,
    scope: &GuardScope<'_>,
) -> Result<&'a Item, GuardError> {
    let item = model.items.get(id).ok_or(GuardError::TargetChanged)?;
    lane_in_scope(model, item.lane, scope)?;
    Ok(item.as_ref())
}

fn reject_locked(
    lanes: impl IntoIterator<Item = LaneId>,
    scope: &GuardScope<'_>,
) -> Result<(), GuardError> {
    let track_ids: Vec<_> = lanes
        .into_iter()
        .filter(|lane| scope.locked_lanes.contains(lane))
        .map(|lane| lane.to_string())
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();
    if track_ids.is_empty() {
        Ok(())
    } else {
        Err(GuardError::LockedTracks { track_ids })
    }
}

fn check_targets(
    model: &Model,
    command: &Command,
    scope: &GuardScope<'_>,
) -> Result<(), GuardError> {
    let mut touched = Vec::new();
    match command {
        Command::AddMediaClipExact { lane, .. } => {
            lane_in_scope(model, *lane, scope)?;
            touched.push(*lane);
        }
        Command::AddTextClip {
            lane: Some(lane),
            len: Some(len),
            start,
            ..
        } => {
            lane_in_scope(model, *lane, scope)?;
            exact_destination(model, *lane, ExactLaneKind::Text, *start, *len)?;
            touched.push(*lane);
        }
        Command::MoveClips { moves } => {
            let mut seen = HashSet::new();
            for wanted in moves {
                if !seen.insert(wanted.item) {
                    return Err(GuardError::DuplicateClip);
                }
                let item = clip_in_scope(model, wanted.item, scope)?;
                let lane = wanted.lane.ok_or(GuardError::Unsupported)?;
                lane_in_scope(model, lane, scope)?;
                exact_span(wanted.start, item.len)?;
                touched.extend([item.lane, lane]);
            }
        }
        Command::UpdateClip { item, .. } => {
            touched.push(clip_in_scope(model, *item, scope)?.lane);
        }
        Command::RemoveClips {
            items,
            ripple: false,
        } => {
            let mut seen = HashSet::new();
            for id in items {
                if !seen.insert(*id) {
                    return Err(GuardError::DuplicateClip);
                }
                touched.push(clip_in_scope(model, *id, scope)?.lane);
            }
        }
        _ => return Err(GuardError::Unsupported),
    }
    // Directly naming a locked clip is a refusal even for a no-op.
    reject_locked(touched, scope)
}

fn check_effects(before: &Model, after: &Model, scope: &GuardScope<'_>) -> Result<(), GuardError> {
    // Whitelist only item-table changes. New top-level fields remain denied
    // without a reviewed exemption, rather than silently becoming writable.
    let mut expected = before.clone();
    expected.items = after.items.clone();
    initial_format::match_inserted(before, &mut expected)?;
    if expected != *after {
        return Err(GuardError::UnsupportedEffect);
    }
    let changed = <Model as Schema>::diff(before, after).items;
    let mut affected = Vec::new();
    for (_, item) in &changed.added {
        lane_in_scope(after, item.lane, scope)?;
        affected.push(item.lane);
    }
    for (_, item) in &changed.removed {
        lane_in_scope(before, item.lane, scope)?;
        affected.push(item.lane);
    }
    for change in &changed.replaced {
        lane_in_scope(before, change.old.lane, scope)?;
        lane_in_scope(after, change.new.lane, scope)?;
        affected.extend([change.old.lane, change.new.lane]);
    }
    reject_locked(affected, scope)
}

fn check_placement(before: &Model, after: &Model, command: &Command) -> Result<(), GuardError> {
    if let Command::MoveClips { moves } = command {
        for wanted in moves {
            let old = before
                .items
                .get(wanted.item)
                .ok_or(GuardError::TargetChanged)?;
            let new = after
                .items
                .get(wanted.item)
                .ok_or(GuardError::TargetChanged)?;
            if Some(new.lane) != wanted.lane || new.start != wanted.start || new.len != old.len {
                return Err(GuardError::InexactPlacement);
            }
        }
    }
    Ok(())
}

/// Build a single native commit using live editor authority. Refusals and
/// all intermediate mutations are discarded. The host must record the commit
/// only in the same owning session/history, after checking its identity.
pub fn run_guarded(
    document: &Document<Model>,
    command: &Command,
    scope: &GuardScope<'_>,
    origin: Origin,
) -> Result<Outcome, GuardError> {
    if document.revision() != scope.revision || scope.revision.0 == u64::MAX {
        return Err(GuardError::StaleRevision);
    }
    if document.view.showing != Some(scope.sequence) || !document.sequences.contains(scope.sequence)
    {
        return Err(GuardError::TargetChanged);
    }
    fn visit(
        draft: &mut Draft<Model>,
        command: &Command,
        scope: &GuardScope<'_>,
        depth: usize,
        remaining: &mut usize,
        combined: &mut Applied,
    ) -> Result<(), GuardError> {
        if depth > MAX_BATCH_DEPTH || *remaining == 0 {
            return Err(GuardError::BatchLimit);
        }
        *remaining -= 1;
        if let Command::Batch { commands } = command {
            for child in commands {
                visit(draft, child, scope, depth + 1, remaining, combined)?;
            }
            return Ok(());
        }
        check_targets(draft.tables(), command, scope)?;
        let before = draft.tables().clone();
        let result = apply_without_hdr(draft, command)?;
        check_effects(&before, draft.tables(), scope)?;
        check_placement(&before, draft.tables(), command)?;
        if result.created.is_some() {
            combined.created = result.created;
        }
        if result.selection.is_some() {
            combined.selection = result.selection;
        }
        combined.minted.extend(result.minted);
        Ok(())
    }
    let mut draft = document.begin(command.label(), origin);
    let mut remaining = MAX_BATCH_OPERATIONS;
    let mut applied = Applied::default();
    if let Command::ApplySingleMainTemplate { plan } = command {
        applied = apply_without_hdr(&mut draft, command)?;
        if !super::single_main::verify_effects(
            document.tables(),
            draft.tables(),
            plan,
            scope.sequence,
            scope.locked_lanes,
        )? {
            return Err(GuardError::UnsupportedEffect);
        }
    } else {
        visit(&mut draft, command, scope, 0, &mut remaining, &mut applied)?;
    }
    let first_match = initial_format::state(document.tables()) == initial_format::State::Waiting
        && initial_format::state(draft.tables()) == initial_format::State::Matched;
    let mut expected = draft.tables().clone();
    initial_format::follow_first_hdr(document.tables(), &mut expected)?;
    if expected != *draft.tables() {
        if !first_match {
            return Err(GuardError::UnsupportedEffect);
        }
        *draft.tables_mut() = expected;
    }
    if draft.changes().is_empty() {
        return Ok(Outcome {
            commit: None,
            applied: Applied::default(),
        });
    }
    let commit = draft.commit().map_err(|error| match error {
        Rejected::Invalid(broken) => GuardError::Command(CommandError::Broken(broken)),
        Rejected::Unminted(_) => GuardError::UnsupportedEffect,
    })?;
    Ok(Outcome {
        commit: Some(commit),
        applied,
    })
}
