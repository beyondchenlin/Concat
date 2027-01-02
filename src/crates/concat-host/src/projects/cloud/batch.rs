// SPDX-License-Identifier: AGPL-3.0-or-later
//! Freeze an explicit project list at preview time. Reuse each item's confirmation
//! and lock so a later change can only skip the item, never reverse its direction.
use super::*;

pub(super) fn run(
    dirs: &AppDirs,
    request: &Value,
    fonts: &Fonts,
    allowed: &dyn Fn() -> bool,
    mode: &str,
) -> Result<Value> {
    if !matches!(mode, "upload" | "download" | "both") || request.get("batch").is_some() {
        return Err(BAD.into());
    }
    let mut q = request.clone();
    q["key"] = json!("");
    q["confirm"] = json!("");
    let index = run_with_network_check(dirs, &q, fonts, allowed)?;
    if index["canCreate"] != true {
        return Err("批量操作只适用于个人工程".into());
    }
    let proof = request["confirm"].as_str().unwrap_or("");
    let preview = proof.is_empty();
    let rows = index["rows"].as_array().ok_or(BAD)?;
    let mut queue = BTreeMap::<String, String>::new();
    if preview {
        for row in rows {
            if row["canDownload"] == true
                && (mode == "download" && row["base"].is_null()
                    || row["base"].as_u64().unwrap_or(0) > 0)
            {
                queue.insert(string(&row["key"])?.into(), String::new());
            }
        }
    } else {
        queue = serde_json::from_str(proof).map_err(|_| BAD)?;
    }
    if queue.len() > 500 {
        return Err("工程过多，请分次处理".into());
    }
    q["server"] = index["server"].clone();
    q["principal"] = index["principal"].clone();
    q["batch"] = json!(mode);
    let mut plans = BTreeMap::new();
    let mut descriptions = vec![];
    let mut faces = std::collections::BTreeSet::new();
    let mut completed = 0;
    let mut count_up = 0;
    let mut count_down = 0;
    let mut count_baseline = 0;
    for (id, confirm) in queue {
        if !allowed() {
            descriptions.push("网络已变化，剩余项目暂停。请恢复后重新预览。".into());
            break;
        }
        if !hex(&id, 32) || (!preview && confirm.is_empty()) {
            return Err(BAD.into());
        }
        let Some(row) = rows.iter().find(|v| v["key"] == id) else {
            descriptions.push("工程已不可见，跳过".into());
            continue;
        };
        let name = string(&row["label"])?;
        q["key"] = json!(format!("{mode}:{id}"));
        q["confirm"] = json!(confirm);
        match run_with_network_check(dirs, &q, fonts, allowed) {
            Err(e) => descriptions.push(format!("{name} · {e}")),
            Ok(result) if result["confirm"].is_string() && preview => {
                if result["action"] == "upload" {
                    count_up += 1;
                } else if result["action"] == "baseline" {
                    count_baseline += 1;
                } else {
                    count_down += 1;
                }
                plans.insert(id, result["confirm"].clone());
                descriptions.push(string(&result["message"])?.to_owned());
                if let Some(fonts) = result["fonts"].as_array() {
                    for family in fonts {
                        faces.insert(string(family)?.to_owned());
                    }
                }
            }
            Ok(result) if result["confirm"].is_string() => {
                descriptions.push(format!("{name} · 已变化，跳过"))
            }
            Ok(result) => {
                if !preview {
                    completed += 1;
                }
                descriptions.push(format!("{name} · {}", string(&result["message"])?));
            }
        }
    }
    let header = if preview {
        format!(
            "上传 {count_up} 项，下载 {count_down} 项，仅更新基准 {count_baseline} 项。未绑定本机稿不会上传。"
        )
    } else {
        format!("已处理 {completed} 项，请核对逐项结果。")
    };
    let mut response = json!({"message":format!("{header}\n{}",descriptions.join("\n"))});
    if preview && !plans.is_empty() {
        response["confirm"] = json!(serde_json::to_string(&plans).map_err(|_| BAD)?);
        response["fonts"] = json!(faces);
    }
    Ok(response)
}
