// SPDX-License-Identifier: AGPL-3.0-or-later
//! Settings integration in a new portable directory. This module is reachable
//! only through the opt-in probe feature, never the ordinary product entry.

use std::ops::ControlFlow;

use concat_agent::configuration::{CONFIGURATION_FILE, ConfigurationSnapshot};
use concat_agent::credentials::{
    CredentialScope, CredentialStatus, CredentialStore, Secret, platform_store,
};
use slint::private_unstable_api::re_exports::{
    ComplexText, InputType, LogicalPoint, LogicalRect, SimpleText, TextInput, TouchArea,
    WindowInner,
};

use super::*;
use crate::panes::agent_settings::configuration_store;
use crate::ui::{AgentSettingsUi, ModelChannelDraftData};

pub(super) struct CreatedCredentials {
    pub(super) store: Arc<dyn CredentialStore>,
    pub(super) scopes: Vec<CredentialScope>,
}

impl CreatedCredentials {
    pub(super) fn cleanup(&self) -> Result<(), String> {
        let mut failure = None;
        for scope in &self.scopes {
            let result = self
                .store
                .delete(scope)
                .and_then(|()| self.store.status(scope));
            let result = result
                .map_err(|error| error.to_string())
                .and_then(|status| {
                    ensure(
                        status == CredentialStatus::Missing,
                        "isolated credential cleanup did not confirm absence",
                    )
                });
            if let Err(error) = result {
                failure.get_or_insert(error);
            }
        }
        failure.map_or(Ok(()), Err)
    }
}

impl Drop for CreatedCredentials {
    fn drop(&mut self) {
        let _ = self.cleanup();
    }
}

fn fixture_endpoint(port: u16, scope: &str) -> String {
    // The only network target permitted by this feature-gated probe is
    // the loopback directory service owned by its test driver.
    format!("http://127.0.0.1:{port}/{scope}/v1")
}

fn draft(port: u16) -> ModelChannelDraftData {
    ModelChannelDraftData {
        label: "本次隔离设置验证".into(),
        protocol: 2,
        endpoint: fixture_endpoint(port, "team-a").into(),
        model: "isolated-no-network-model".into(),
        timeout_seconds: "60".into(),
        max_output_tokens: "1024".into(),
    }
}

fn idle() -> Result<(), String> {
    wait_for("native settings worker", || {
        on_ui(|_, app| {
            let ui = app.global::<AgentSettingsUi>();
            if ui.get_busy() {
                return Ok(None);
            }
            ensure(
                ui.get_error().is_empty(),
                &format!("native settings rejected action: {}", ui.get_error()),
            )?;
            ensure(
                ui.get_can_modify(),
                "native settings did not load a valid configuration",
            )?;
            Ok(Some(()))
        })
    })
}

fn saved(configuration: &Configuration) -> Result<ConfigurationSnapshot, String> {
    configuration_store(&configuration.dirs)
        .load()
        .map_err(|error| error.to_string())
}

fn no_calls() -> Result<(), String> {
    on_ui(|shell, _| {
        ensure(
            !shell.agent_pane.borrow().readiness.calls_authorized,
            "settings granted model-call authority",
        )
    })
}

/// The composer selection belongs to the current project. It is not the
/// default model in the application-wide configuration.
fn await_composer_rows(count: usize) -> Result<(), String> {
    wait_for("actual composer model choices", || {
        on_ui(move |_, app| {
            Ok(
                (app.global::<crate::ui::AgentUi>().get_models().row_count() == count)
                    .then_some(()),
            )
        })
    })
}
fn choose_project_model(index: i32, id: &str, model: &str) -> Result<(), String> {
    let expected = serde_json::to_string(&(id, model)).map_err(|error| error.to_string())?;
    on_ui(move |_, app| {
        app.global::<crate::ui::AgentUi>()
            .invoke_model_chosen(index);
        Ok(())
    })?;
    wait_for("actual project model selection", || {
        let expected = expected.clone();
        on_ui(move |shell, app| {
            let studio = shell.studio.borrow();
            let project = studio
                .session
                .as_ref()
                .ok_or("model selection project closed")?
                .project_identity();
            let persisted = studio.prefs.agent_session_models.get(project);
            Ok((persisted == Some(&expected)
                && app.global::<crate::ui::AgentUi>().get_model_index() == index)
                .then_some(()))
        })
    })
}
fn same_idle_owner(
    runtime: &crate::embedded::EmbeddedRuntime,
    bridge: &AgentBridge,
    generation: u64,
) -> Result<(), String> {
    ensure(
        !runtime.view().closed
            && !runtime.view().task_running
            && bridge.status()?.phase == Phase::Ready
            && bridge.status()?.generation == generation,
        "an idle model settings change unnecessarily retired the session",
    )?;
    no_calls()
}

fn actual_runtime() -> Result<(Arc<crate::embedded::EmbeddedRuntime>, Arc<AgentBridge>), String> {
    wait_for("actual settings runtime and native owner", || {
        on_ui(|shell, _| {
            Ok(shell
                .embedded
                .borrow()
                .clone()
                .filter(|runtime| !runtime.view().closed)
                .zip(shell.agent.borrow().clone()))
        })
    })
}

/// A clean isolated project automatically binds in the current product.
/// Do not manufacture interrupted work just to make a settings test wait
/// for an obsolete prompt. Recovery of real interrupted work has its own
/// whole-process matrix. Check the actual ready owner and prohibit calls.
fn ready_without_calls(
    runtime: &crate::embedded::EmbeddedRuntime,
    bridge: &AgentBridge,
    project: &str,
) -> Result<(), String> {
    wait_for("settings page clean-project binding", || {
        let view = runtime.view();
        ensure(view.error.is_empty(), &view.error)?;
        let Some(snapshot) = view.snapshot.as_ref() else {
            return Ok(None);
        };
        ensure(
            snapshot["projectPath"] == project,
            "settings runtime bound another project",
        )?;
        ensure(!view.task_running, "settings started a model task")?;
        ensure(
            snapshot["hasInterruptedWork"] == false,
            "fresh settings project has interrupted work",
        )?;
        Ok((view.loaded && view.phase == "ready").then_some(()))
    })?;
    ensure(
        bridge.status()?.phase == Phase::Ready,
        "settings clean-project binding did not become ready",
    )?;
    no_calls()
}

/// Operates the actual local password item and the actual Slint button callback.
/// No production credential setter or test authorization route is added. The
/// generated shared status and this report never receive the credential value.
fn enter_and_submit_secret(secret: &Secret, port: u16, scope: &'static str) -> Result<(), String> {
    let entered = secret.expose_secret().to_owned();
    on_ui(move |_, app| {
        ensure(
            app.global::<AgentSettingsUi>()
                .get_draft()
                .endpoint
                .as_str()
                == fixture_endpoint(port, scope),
            "credential input is not bound to the isolated loopback fixture",
        )?;
        let root = WindowInner::from_pub(app.window())
            .window_item_rc()
            .ok_or("native item tree absent")?;
        let mut inputs = Vec::new();
        root.visit_descendants::<()>(|item| {
            if item.is_visible() {
                if let Some(input) = item.downcast::<TextInput>() {
                    if TextInput::FIELD_OFFSETS
                        .input_type()
                        .apply_pin(input.as_pin_ref())
                        .get()
                        == InputType::Password
                    {
                        inputs.push(input);
                    }
                }
            }
            ControlFlow::Continue(())
        });
        ensure(
            inputs.len() == 1,
            "settings password input was not uniquely identified",
        )?;
        let input = inputs.pop().unwrap();
        ensure(
            TextInput::FIELD_OFFSETS
                .text()
                .apply_pin(input.as_pin_ref())
                .get()
                .is_empty(),
            "password entry retained previous content",
        )?;
        input.as_pin_ref().text.set(entered.into());

        let mut labels = Vec::new();
        root.visit_descendants::<()>(|item| {
            if item.is_visible() {
                let is_label = item.downcast::<SimpleText>().is_some_and(|text| {
                    SimpleText::FIELD_OFFSETS
                        .text()
                        .apply_pin(text.as_pin_ref())
                        .get()
                        == crate::i18n::t("modelSettings.saveLoad")
                }) || item.downcast::<ComplexText>().is_some_and(|text| {
                    ComplexText::FIELD_OFFSETS
                        .text()
                        .apply_pin(text.as_pin_ref())
                        .get()
                        == crate::i18n::t("modelSettings.saveLoad")
                });
                if is_label {
                    let size = item.geometry().size;
                    labels.push(
                        item.map_to_window(LogicalPoint::new(size.width / 2., size.height / 2.)),
                    );
                }
            }
            ControlFlow::Continue(())
        });
        ensure(
            labels.len() == 1,
            &format!("credential save button label count was {}", labels.len()),
        )?;
        let point = labels[0];
        let mut candidates = Vec::new();
        root.visit_descendants::<()>(|item| {
            if item.is_visible() {
                if let Some(touch) = item.downcast::<TouchArea>() {
                    let bounds = LogicalRect::new(
                        item.map_to_window(LogicalPoint::zero()),
                        item.geometry().size,
                    );
                    if TouchArea::FIELD_OFFSETS
                        .enabled()
                        .apply_pin(touch.as_pin_ref())
                        .get()
                        && bounds.contains(point)
                    {
                        candidates.push((bounds.size.width * bounds.size.height, touch));
                    }
                }
            }
            ControlFlow::Continue(())
        });
        candidates.sort_by(|left, right| left.0.total_cmp(&right.0));
        let (_, button) = candidates
            .first()
            .ok_or("credential save button has no enabled native touch item")?;
        // The smallest observed touch item covering this unique label is its
        // real button, not the sheet-wide event barrier. This is a direct native
        // callback invocation, not a claim of mouse/keyboard interaction.
        button.as_pin_ref().clicked.call(&());
        ensure(
            TextInput::FIELD_OFFSETS
                .text()
                .apply_pin(input.as_pin_ref())
                .get()
                .is_empty(),
            "password was not cleared before the native callback returned",
        )?;
        ensure(
            app.global::<AgentSettingsUi>().get_busy(),
            "credential button did not enter the real native worker",
        )
    })
}

fn password_is_empty() -> Result<(), String> {
    on_ui(|_, app| {
        let root = WindowInner::from_pub(app.window())
            .window_item_rc()
            .ok_or("native item tree absent")?;
        let mut count = 0;
        let mut empty = true;
        root.visit_descendants::<()>(|item| {
            if item.is_visible() {
                if let Some(input) = item.downcast::<TextInput>() {
                    if TextInput::FIELD_OFFSETS
                        .input_type()
                        .apply_pin(input.as_pin_ref())
                        .get()
                        == InputType::Password
                    {
                        count += 1;
                        empty &= TextInput::FIELD_OFFSETS
                            .text()
                            .apply_pin(input.as_pin_ref())
                            .get()
                            .is_empty();
                    }
                }
            }
            ControlFlow::Continue(())
        });
        ensure(
            count == 1 && empty,
            "reopened password input was absent, ambiguous or nonempty",
        )
    })
}

fn snapshot_evidence(configuration: &Configuration, steps: &mut Vec<Value>, name: &str) {
    match window_snapshot(configuration, name) {
        Ok(()) => step(
            steps,
            "native_settings_window_snapshot",
            json!({"file":name,"completeVisualAcceptance":false}),
        ),
        Err(error) => steps.push(
            json!({"name":"native_settings_window_snapshot","passed":false,
            "evidenceOnly":true,"error":error,"completeVisualAcceptance":false}),
        ),
    }
}

pub(super) fn run(configuration: &Configuration, steps: &mut Vec<Value>) -> Result<(), String> {
    let backend = platform_store().map_err(|error| error.to_string())?;
    let mut created = CreatedCredentials {
        store: backend,
        scopes: Vec::new(),
    };
    let result = run_steps(configuration, steps, &mut created);
    let cleaned = created.cleanup();
    if cleaned.is_ok() {
        step(
            steps,
            "only_this_run_created_credentials_removed",
            json!({"scopeCount":created.scopes.len(),"absenceVerified":true}),
        );
    }
    result.and(cleaned)
}

fn run_steps(
    configuration: &Configuration,
    steps: &mut Vec<Value>,
    created: &mut CreatedCredentials,
) -> Result<(), String> {
    let port = std::env::var("BK_CUT_TEST_MODEL_DIRECTORY_PORT")
        .ok()
        .and_then(|value| value.parse::<u16>().ok())
        .filter(|port| *port != 0)
        .ok_or("missing isolated loopback model-directory fixture")?;
    await_probe_project(&configuration.project)?;
    let (first_runtime, first_bridge) = actual_runtime()?;
    ready_without_calls(&first_runtime, &first_bridge, &configuration.project)?;
    idle()?;
    ensure(
        saved(configuration)?.channels().is_empty(),
        "settings probe adopted existing configuration",
    )?;
    let first_generation = first_bridge.status()?.generation;
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_open_requested();
        Ok(())
    })?;
    idle()?;
    let initial = draft(port);
    let proposed = initial.clone();
    on_ui(move |_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ui.set_draft(proposed.clone());
        ui.invoke_save_requested(proposed);
        Ok(())
    })?;
    idle()?;
    let first = saved(configuration)?;
    ensure(
        first.channels().len() == 1 && first.active().is_none(),
        "save implicitly selected a channel",
    )?;
    same_idle_owner(&first_runtime, &first_bridge, first_generation)?;
    let channel = &first.channels()[0];
    let id = channel.id.clone();
    let origin_a = channel
        .service_origin()
        .map_err(|error| error.to_string())?;
    let scope_a =
        CredentialScope::new(id.as_str(), &origin_a).map_err(|error| error.to_string())?;
    ensure(
        created
            .store
            .status(&scope_a)
            .map_err(|error| error.to_string())?
            == CredentialStatus::Missing,
        "new random channel unexpectedly had a credential",
    )?;
    created.scopes.push(scope_a);
    step(
        steps,
        "native_save_readback_preserves_idle_runtime",
        json!({"configurationVersion":first.version(),
        "channelId":id.as_str(),"generation":first_generation,"idleRuntimePreserved":true,
        "modelCalls":false}),
    );

    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_reload_requested();
        Ok(())
    })?;
    idle()?;
    on_ui(move |_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ensure(
            ui.get_draft() == initial,
            "native form reload did not match the saved values",
        )?;
        Ok(())
    })?;
    await_composer_rows(1)?;
    choose_project_model(0, id.as_str(), &channel.model)?;
    ensure(
        saved(configuration)?.active().is_none(),
        "project choice changed application default",
    )?;
    // The separate settings action explicitly changes the default.
    on_ui(|_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ui.invoke_activate_requested(ui.get_draft());
        Ok(())
    })?;
    idle()?;
    ensure(
        saved(configuration)?
            .active()
            .is_some_and(|channel| channel.id == id),
        "explicit default selection was not persisted",
    )?;
    no_calls()?;
    step(
        steps,
        "explicit_channel_selection_persisted_without_fee_authority",
        json!({"configurationVersion":saved(configuration)?.version()}),
    );

    // Exercise switching between two actually saved channels through the
    // same compact selector used by the assistant, without model calls.
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_channel_chosen(0);
        Ok(())
    })?;
    idle()?;
    on_ui(move |_, app| {
        let ui = app.global::<AgentSettingsUi>();
        let mut second = draft(port);
        second.label = "隔离备用渠道".into();
        second.endpoint = fixture_endpoint(port, "secondary").into();
        second.model = "isolated-secondary-model".into();
        ui.set_draft(second.clone());
        ui.invoke_save_requested(second);
        Ok(())
    })?;
    idle()?;
    ensure(
        saved(configuration)?.channels().len() == 2,
        "second probe channel was not saved",
    )?;
    let second = saved(configuration)?.channels()[1].clone();
    await_composer_rows(2)?;
    choose_project_model(1, second.id.as_str(), &second.model)?;
    ensure(
        saved(configuration)?
            .active()
            .is_some_and(|channel| channel.id == id),
        "project channel switch changed application default",
    )?;
    choose_project_model(0, id.as_str(), &channel.model)?;
    ensure(
        saved(configuration)?
            .active()
            .is_some_and(|channel| channel.id == id),
        "return to first project channel changed default",
    )?;
    no_calls()?;
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_channel_chosen(2);
        Ok(())
    })?;
    idle()?;
    on_ui(|_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ui.invoke_delete_requested(ui.get_draft());
        Ok(())
    })?;
    idle()?;
    ensure(
        saved(configuration)?.channels().len() == 1,
        "probe second channel was not deleted",
    )?;
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_channel_chosen(1);
        Ok(())
    })?;
    idle()?;
    step(
        steps,
        "composer_switch_between_saved_channels",
        json!({"twoChannels":true,"modelCalls":false}),
    );

    // The credential controls are below the fold at ordinary window sizes.
    // Send a scroll through the real window before locating its visible items.
    on_ui(|_, app| {
        let window = app.window();
        let size = window.size().to_logical(window.scale_factor());
        window.dispatch_event(slint::platform::WindowEvent::PointerScrolled {
            position: slint::LogicalPosition::new(size.width * 0.5, size.height * 0.5),
            delta_x: 0.0,
            delta_y: -600.0,
        });
        Ok(())
    })?;
    snapshot_evidence(configuration, steps, "settings-before-credential.png");
    let secret =
        Secret::new(crate::embedded::random_capability()?).map_err(|error| error.to_string())?;
    enter_and_submit_secret(&secret, port, "team-a")?;
    idle()?;
    let stored = created
        .store
        .read(&created.scopes[0])
        .map_err(|error| error.to_string())?
        .ok_or("actual system credential missing after UI save")?;
    ensure(
        stored.expose_secret() == secret.expose_secret(),
        "actual system credential differs from native form value",
    )?;
    let bytes = fs::read(
        configuration
            .dirs
            .config
            .join("bk-cat/model-settings")
            .join(CONFIGURATION_FILE),
    )
    .map_err(|error| error.to_string())?;
    ensure(
        !String::from_utf8_lossy(&bytes).contains(secret.expose_secret()),
        "ordinary configuration contains the credential",
    )?;
    wait_for("actual selected credential readiness", || {
        on_ui(|shell, _| {
            Ok(shell
                .agent_pane
                .borrow()
                .readiness
                .credentials_ready
                .then_some(()))
        })
    })?;
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_close_requested();
        Ok(())
    })?;
    on_ui(|_, app| {
        ensure(
            !app.global::<AgentSettingsUi>().get_open(),
            "settings did not close",
        )?;
        app.global::<AgentSettingsUi>().invoke_open_requested();
        Ok(())
    })?;
    idle()?;
    password_is_empty()?;
    no_calls()?;
    snapshot_evidence(configuration, steps, "settings-saved-window.png");
    step(
        steps,
        "real_system_credential_and_actual_password_callback_clear",
        json!({
        "systemReadbackEqual":true,"sharedConfigurationHasNoSecret":true,"passwordClearedBeforeNativeCallbackReturn":true,
        "reopenedPasswordEmpty":true,"interaction":"native item property plus actual button callback; not mouse or keyboard acceptance"}),
    );

    // Reconnection is an explicit user operation, not a side effect of an
    // idle settings save. Preserve the real closed/Released proof.
    let stopping = Arc::clone(&first_runtime);
    on_ui(move |_, _| {
        stopping.stop();
        Ok(())
    })?;
    wait_for(
        "actual settings runtime release before explicit reconnect",
        || {
            Ok(
                (first_runtime.view().closed && first_bridge.status()?.phase == Phase::Released)
                    .then_some(()),
            )
        },
    )?;
    on_ui(|_, _| crate::embedded::connect_from_ui())?;
    let (replacement, second_bridge) = actual_runtime()?;
    ready_without_calls(&replacement, &second_bridge, &configuration.project)?;
    ensure(
        second_bridge.status()?.generation > first_generation,
        "settings reconnect reused its retired generation",
    )?;
    std::thread::sleep(Duration::from_millis(500));
    ready_without_calls(&replacement, &second_bridge, &configuration.project)?;
    no_calls()?;
    let current = ui_view()?;
    ensure(
        clips(&current)?.is_empty(),
        "settings or reconnect changed the isolated project",
    )?;
    step(
        steps,
        "explicit_clean_project_reconnect_without_network_authority",
        json!({"generation":second_bridge.status()?.generation,
        "phase":replacement.view().phase,"originalProjectUnchanged":true}),
    );

    on_ui(move |_, app| {
        let ui = app.global::<AgentSettingsUi>();
        let mut changed = ui.get_draft();
        changed.endpoint = fixture_endpoint(port, "team-b").into();
        ui.set_draft(changed.clone());
        ui.invoke_save_requested(changed);
        Ok(())
    })?;
    idle()?;
    let changed = saved(configuration)?;
    ensure(
        changed.channels().len() == 1 && changed.channels()[0].id == id,
        "destination edit replaced the stable channel identity",
    )?;
    let replacement_generation = second_bridge.status()?.generation;
    ensure(
        replacement_generation > first_generation,
        "reconnected owner generation regressed",
    )?;
    same_idle_owner(&replacement, &second_bridge, replacement_generation)?;
    let origin_b = changed
        .channel(&id)
        .unwrap()
        .service_origin()
        .map_err(|error| error.to_string())?;
    let scope_b =
        CredentialScope::new(id.as_str(), &origin_b).map_err(|error| error.to_string())?;
    ensure(
        scope_b.key_id() != created.scopes[0].key_id(),
        "different base paths reused a credential identity",
    )?;
    ensure(
        created
            .store
            .status(&scope_b)
            .map_err(|error| error.to_string())?
            == CredentialStatus::Missing,
        "new base path reused the old system credential",
    )?;
    ensure(
        created
            .store
            .status(&created.scopes[0])
            .map_err(|error| error.to_string())?
            == CredentialStatus::Present,
        "destination change modified the original credential",
    )?;
    created.scopes.push(scope_b);
    wait_for("new destination publishes missing credential", || {
        on_ui(|shell, _| Ok((!shell.agent_pane.borrow().readiness.credentials_ready).then_some(())))
    })?;
    no_calls()?;
    step(
        steps,
        "changed_base_path_has_distinct_actual_missing_credential",
        json!({"sameChannelId":true,"differentScope":true,
        "originalCredentialStillPresent":true,"newCredentialMissing":true,"idleRuntimePreserved":true}),
    );

    let second_secret =
        Secret::new(crate::embedded::random_capability()?).map_err(|error| error.to_string())?;
    enter_and_submit_secret(&second_secret, port, "team-b")?;
    idle()?;
    let second_stored = created
        .store
        .read(&created.scopes[1])
        .map_err(|error| error.to_string())?
        .ok_or("second isolated credential missing")?;
    ensure(
        second_stored.expose_secret() == second_secret.expose_secret(),
        "second scoped credential readback differs",
    )?;
    on_ui(|_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ui.invoke_credential_delete_requested(ui.get_draft());
        Ok(())
    })?;
    idle()?;
    ensure(
        created
            .store
            .status(&created.scopes[1])
            .map_err(|error| error.to_string())?
            == CredentialStatus::Missing,
        "native credential delete did not remove its own scope",
    )?;
    ensure(
        created
            .store
            .status(&created.scopes[0])
            .map_err(|error| error.to_string())?
            == CredentialStatus::Present,
        "native credential delete touched the other base path",
    )?;
    on_ui(move |_, app| {
        let ui = app.global::<AgentSettingsUi>();
        let mut original = ui.get_draft();
        original.endpoint = fixture_endpoint(port, "team-a").into();
        ui.set_draft(original.clone());
        ui.invoke_save_requested(original);
        Ok(())
    })?;
    idle()?;
    on_ui(|_, app| {
        let ui = app.global::<AgentSettingsUi>();
        ui.invoke_delete_requested(ui.get_draft());
        Ok(())
    })?;
    idle()?;
    let empty = saved(configuration)?;
    ensure(
        empty.channels().is_empty() && empty.active().is_none(),
        "native channel delete retained its selection",
    )?;
    ensure(
        created
            .store
            .status(&created.scopes[0])
            .map_err(|error| error.to_string())?
            == CredentialStatus::Missing,
        "native channel delete left its corresponding credential",
    )?;
    no_calls()?;
    snapshot_evidence(configuration, steps, "settings-cleaned-window.png");
    step(
        steps,
        "native_credential_and_channel_deletion_verified",
        json!({"configurationVersion":empty.version(),
        "remainingChannels":0,"activeChannel":null,"modelCalls":false}),
    );
    on_ui(|_, app| {
        app.global::<AgentSettingsUi>().invoke_close_requested();
        Ok(())
    })?;
    Ok(())
}
