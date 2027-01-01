// SPDX-License-Identifier: AGPL-3.0-or-later
//! The UI holds the credential only until the modal is dismissed.
use crate::ui::{App, CloudRow, CloudUi};
use serde_json::{Value, json};
use slint::{ComponentHandle, ModelRc, VecModel};

pub(crate) fn bind(app: &App) {
    let weak = app.as_weak();
    app.global::<CloudUi>()
        .on_request(move |url, token, key, confirm| {
            let Some(app) = weak.upgrade() else { return };
            let ui = app.global::<CloudUi>();
            if ui.get_busy() {
                return;
            }
            ui.set_busy(true);
            ui.set_message("正在核对工程和素材…".into());
            let q = json!({
                "url": url.as_str(), "token": token.as_str(),
                "key": key.as_str(), "confirm": confirm.as_str()
            });
            crate::host::spawn_long(
                move || request(q),
                |studio, app, _, result| {
                    if present(app, result) {
                        studio.refresh_workbench_recents();
                    }
                },
            );
        });
}

fn present(app: &App, result: Result<Value, String>) -> bool {
    let ui = app.global::<CloudUi>();
    ui.set_busy(false);
    ui.set_confirmation("".into());
    let response = match result {
        Ok(response) => response,
        Err(e) => {
            ui.set_message(e.into());
            return false;
        }
    };
    let rows = response["rows"].as_array();
    if let Some(rows) = rows {
        let list: Vec<_> = rows
            .iter()
            .filter_map(|v| {
                Some(CloudRow {
                    label: v["label"].as_str()?.into(),
                    key: v["key"].as_str()?.into(),
                })
            })
            .collect();
        ui.set_rows(ModelRc::new(VecModel::from(list)));
    }
    ui.set_confirmation(response["confirm"].as_str().unwrap_or("").into());
    let hint = if rows.is_some_and(Vec::is_empty) {
        "暂无可用工程。请先在编辑器中保存工程。"
    } else {
        "选择一个工程，核对后再传输。"
    };
    ui.set_message(response["message"].as_str().unwrap_or(hint).into());
    response["done"] == true
}

fn request(mut q: Value) -> Result<Value, String> {
    let dirs = concat_host::AppDirs::locate()?;
    let fonts = crate::fonts::quick::FACES
        .iter()
        .map(|f| (f.family.to_string(), dirs.config.join("fonts").join(f.file)))
        .collect();
    let mut result = concat_host::projects::cloud::run(&dirs, &q, &fonts)?;
    if result.get("rows").is_none() && result.get("confirm").is_none() {
        result["done"] = json!(true);
        q["key"] = json!("");
        if let Ok(index) = concat_host::projects::cloud::run(&dirs, &q, &fonts) {
            result["rows"] = index["rows"].clone();
        }
    }
    Ok(result)
}
