// SPDX-License-Identifier: AGPL-3.0-or-later
//! The UI holds the credential only until the modal is dismissed.
use crate::panes::bkcut_workbench::cloud_library;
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
            let mut q = json!({
                "url": url.as_str(), "token": token.as_str(),
                "key": key.as_str(), "confirm": confirm.as_str(),
                "localPath":ui.get_local_path().as_str()
            });
            if key.starts_with("full:") || key.starts_with("library:") || key.contains(":lib:") {
                match cloud_library::inventory(key.as_str()) {
                    Ok(data) => q["inventory"] = data,
                    Err(e) => {
                        ui.set_busy(false);
                        ui.set_message(e.into());
                        return;
                    }
                }
            }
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
    ui.set_pending_id("".into());
    let mut response = match result {
        Ok(response) => response,
        Err(e) => {
            ui.set_message(e.into());
            return false;
        }
    };
    if let Some(items) = response["imports"].as_array().filter(|v| !v.is_empty()) {
        let outcome = cloud_library::apply(app, items).unwrap_or_else(|e| e);
        response["message"] = json!(format!(
            "{}\n{}",
            response["message"].as_str().unwrap_or(""),
            outcome
        ));
    }
    let rows = response["rows"].as_array();
    if let (Some(id), Some(label), Some(check)) = (
        response["pendingDevice"]["request"].as_str(),
        response["pendingDevice"]["label"].as_str(),
        response["pendingDevice"]["check"].as_str(),
    ) {
        ui.set_pending_id(id.into());
        ui.set_pending_hint(
            format!("新设备 {label} · 核对码 {check} · 批准将允许读写全部个人工程，请先核对手机。")
                .into(),
        );
    }
    let path = ui.get_local_path();
    if let Some(rows) = rows {
        ui.set_batch(path.is_empty() && response["canCreate"] == true);
        let list: Vec<_> = rows
            .iter()
            .filter(|v| path.is_empty() || v["path"].as_str() == Some(path.as_str()))
            .filter_map(|v| {
                Some(CloudRow {
                    label: v["label"].as_str()?.into(),
                    key: v["key"].as_str()?.into(),
                    can_upload: v["canUpload"] == true,
                    can_download: v["canDownload"] == true,
                })
            })
            .collect();
        if list.is_empty() && !path.is_empty() && response.get("message").is_none() {
            ui.set_message("此工程不可用或设备未获授权，请先保存为原生工程并核对连接。".into());
            ui.set_rows(ModelRc::default());
            return false;
        }
        ui.set_rows(ModelRc::new(VecModel::from(list)));
    }
    ui.set_confirmation(response["confirm"].as_str().unwrap_or("").into());
    let hint = if rows.is_some_and(Vec::is_empty) {
        "暂无可用工程。请先在编辑器中保存工程。"
    } else {
        "选择上传或下载，核对版本和素材后再确认。"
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
            for field in ["rows", "canCreate", "pendingDevice"] {
                result[field] = index[field].clone();
            }
        }
    }
    Ok(result)
}
