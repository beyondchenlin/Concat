// SPDX-License-Identifier: AGPL-3.0-or-later

//! The native, process-local endpoint for the embedded agent runtime.
//!
//! This uses the real MCP implementation and current-window API, with a
//! separate allowlist at the backend boundary. It opens no listening socket,
//! never discovers an external server, and cannot fall back to a headless
//! editing session. Acquiring it does not open Pi storage or start a scheduler.
//! The platform runtime must acquire this endpoint before opening that storage,
//! reconcile it, and obtain a native user decision before admitting writes.

pub(crate) mod native;
/// Isolated real-window integration driver, excluded from ordinary builds.
#[cfg(feature = "bk-cat-native-probe")]
pub mod probe;
pub(crate) mod project_save;
/// Isolated native document integration driver, excluded from ordinary builds.
#[cfg(feature = "bk-cat-native-probe")]
pub mod script_probe;
pub(crate) mod tasks;
pub(crate) mod tool_approval;
pub(crate) mod window;

mod platform;

include!("../../concat-agent/shared/native_runtime/bridge.rs");

impl AgentBridge {
    /// Acquire exclusive storage ownership before any writable Pi adapter opens.
    /// A second instance returns an error and receives no agent endpoint.
    pub fn acquire(dirs: &AppDirs, open: OpenProjects, exporter: Exporter) -> Result<Self, String> {
        let storage = dirs.data.join("bk-cat").join("agent-session");
        std::fs::create_dir_all(&storage)
            .map_err(|error| format!("create agent storage: {error}"))?;
        let owner = Arc::new(SessionOwner::acquire(&storage).map_err(|error| error.to_string())?);
        let token = owner.token();
        let live = Arc::new(Live::new(Arc::clone(&owner), token.clone()));
        Self::from_native_owner(dirs, owner, token, live, open, exporter, ())
    }
}

// Preserve the original desktop crash checkpoints exactly, including their
// location relative to intent, actual edit and receipt persistence.
fn native_edit_checkpoint(
    point: concat_agent::editor_protocol::EditCheckpoint,
    operation_id: u64,
    reply: Option<&Value>,
) -> Result<(), ApiError> {
    #[cfg(feature = "bk-cat-native-probe")]
    {
        use concat_agent::editor_protocol::EditCheckpoint;
        let point = match point {
            EditCheckpoint::Intent => probe::crash::Point::Intent,
            EditCheckpoint::Applied => probe::crash::Point::Applied,
            EditCheckpoint::Receipt => probe::crash::Point::Receipt,
        };
        probe::crash::checkpoint(point, operation_id, reply).map_err(ApiError::failed)?;
    }
    #[cfg(not(feature = "bk-cat-native-probe"))]
    let _ = (point, operation_id, reply);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    struct Scratch(std::path::PathBuf);
    impl Scratch {
        fn new() -> Self {
            static NEXT: AtomicU64 = AtomicU64::new(0);
            let path = std::env::temp_dir().join(format!(
                "bk-cat-bridge-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            std::fs::create_dir(&path).expect("new isolated test directory");
            Self(path)
        }
    }
    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn embedded_endpoint_keeps_one_owner_and_never_approves_recovery() {
        let scratch = Scratch::new();
        let dirs = AppDirs::under(&scratch.0);
        let first = AgentBridge::acquire(&dirs, OpenProjects::default(), Exporter::new()).unwrap();
        assert_eq!(
            first.status().unwrap().phase,
            concat_agent::Phase::RecoveryRequired
        );
        assert!(AgentBridge::acquire(&dirs, OpenProjects::default(), Exporter::new()).is_err());
        let reply = first
            .handle(json!({
                "jsonrpc": "2.0", "id": 1, "method": "initialize",
                "params": { "protocolVersion": "2025-11-25", "capabilities": {},
                            "clientInfo": { "name": "native-isolated-test", "version": "1" } }
            }))
            .unwrap()
            .unwrap();
        assert_eq!(reply["result"]["protocolVersion"], "2025-11-25");
        assert_eq!(
            first.status().unwrap().phase,
            concat_agent::Phase::RecoveryRequired
        );
        first.stop();
        assert!(
            first
                .handle(json!({"jsonrpc":"2.0","id":2,"method":"ping"}))
                .is_err()
        );
        first.finish_handoff(Duration::ZERO).unwrap();
        let replacement =
            AgentBridge::acquire(&dirs, OpenProjects::default(), Exporter::new()).unwrap();
        assert!(replacement.status().unwrap().generation > first.status().unwrap().generation);
        assert_eq!(
            replacement.status().unwrap().phase,
            concat_agent::Phase::RecoveryRequired
        );
    }

    #[test]
    fn protocol_cancellation_does_not_wait_for_the_running_protocol_call() {
        let scratch = Scratch::new();
        let bridge = Arc::new(
            AgentBridge::acquire(
                &AppDirs::under(&scratch.0),
                OpenProjects::default(),
                Exporter::new(),
            )
            .unwrap(),
        );
        let held = bridge.protocol.lock().unwrap();
        let cancelling = Arc::clone(&bridge);
        let (sent, received) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            let result = cancelling.handle(json!({ "jsonrpc": "2.0",
                "method": "notifications/cancelled", "params": { "requestId": 9 } }));
            sent.send(result).unwrap();
        });
        let result = received.recv_timeout(Duration::from_secs(2));
        drop(held);
        worker.join().unwrap();
        assert!(
            matches!(result, Ok(Ok(None))),
            "cancel never waits behind protocol dispatch"
        );
        assert_eq!(
            bridge.status().unwrap().phase,
            concat_agent::Phase::Draining
        );
    }
}
