// SPDX-License-Identifier: AGPL-3.0-or-later
//! Immutable bootstrap pins. Only an authenticated manifest may supersede the zipapp.
use super::super::win_guard::{Private, plain, trusted};
use super::*;
use std::io::Cursor;

const PY: &str = "https://www.python.org/ftp/python/3.12.10/python-3.12.10-embed-amd64.zip";
const PY_SHA: &str = "4acbed6dd1c744b0376e3b1cf57ce906f9dc9e95e68824584c8099a63025a3c3";
const SOCKS: &str = "https://files.pythonhosted.org/packages/8d/59/b4572118e098ac8e46e399a1dd0f2d85403ce8bbaad9ec79373ed6badaf9/PySocks-1.7.1-py3-none-any.whl";
const SOCKS_SHA: &str = "2725bd0a9925919b9b51739eea5f9e2bae91e83288108a9ad338b2e3a4435ee5";
const YT_SHA: &str = "64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf";
const VERSION: &str = "2026.12.12";
const MAX_TOOL: u64 = 24 * 1024 * 1024;
const ROOT: Option<&str> = option_env!("BKCUT_YTDLP_ED25519_PUBLIC_KEY");
#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    version: String,
    sha256: String,
    signature: String,
}
fn hex(s: &str, n: usize) -> Option<Vec<u8>> {
    if s.len() != n * 2
        || !s
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
    {
        return None;
    }
    (0..n)
        .map(|i| u8::from_str_radix(&s[2 * i..2 * i + 2], 16).ok())
        .collect()
}
fn authenticated(raw: &[u8], key: &[u8]) -> Option<Manifest> {
    let m: Manifest = serde_json::from_slice(raw).ok()?;
    if !Regex::new(r"^\d{4}\.\d\d\.\d\d$")
        .ok()?
        .is_match(&m.version)
        || m.version.as_str() <= VERSION
    {
        return None;
    }
    hex(&m.sha256, 32)?;
    let message = format!("BKCut-yt-dlp-v1\n{}\n{}\n", m.version, m.sha256);
    ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, key)
        .verify(message.as_bytes(), &hex(&m.signature, 64)?)
        .ok()?;
    Some(m)
}
fn fetch(url: &str) -> Result<Vec<u8>> {
    let mut url = Url::parse(url).map_err(|_| Tools)?;
    for _ in 0..4 {
        check_cancel()?;
        if !https(&url)
            || !matches!(
                url.domain(),
                Some(
                    "www.python.org"
                        | "files.pythonhosted.org"
                        | "github.com"
                        | "release-assets.githubusercontent.com"
                        | "objects.githubusercontent.com"
                )
            )
        {
            return Err(Tools);
        }
        let reply = network::call(
            network::agent(&url, true)?
                .get(url.as_str())
                .set("Accept-Encoding", "identity"),
        )?;
        if matches!(reply.status(), 301 | 302 | 303 | 307 | 308) {
            url = url
                .join(reply.header("Location").ok_or(Tools)?)
                .map_err(|_| Tools)?;
            continue;
        }
        if reply.status() != 200 {
            return Err(Tools);
        }
        let mut bytes = Vec::new();
        network::body(reply)
            .take(MAX_TOOL + 1)
            .read_to_end(&mut bytes)
            .map_err(|_| Tools)?;
        if bytes.len() as u64 > MAX_TOOL {
            return Err(Tools);
        }
        return Ok(bytes);
    }
    Err(Tools)
}
fn hash(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}
fn pinned(root: &Path, name: &str, url: &str, digest: &str) -> Result<Vec<u8>> {
    let path = root.join(name);
    if path.exists() {
        if !plain(&path) {
            return Err(Tools);
        }
        if fs::metadata(&path).is_ok_and(|m| m.len() <= MAX_TOOL)
            && let Ok(bytes) = fs::read(&path)
            && hash(&bytes) == digest
        {
            return Ok(bytes);
        }
    }
    let bytes = fetch(url)?;
    if hash(&bytes) != digest {
        return Err(Tools);
    }
    let tmp = root.join(super::super::short_id("install"));
    let write = (|| -> std::io::Result<()> {
        let mut file = fs::File::create_new(&tmp)?;
        file.write_all(&bytes)?;
        file.sync_all()?;
        drop(file);
        fs::rename(&tmp, &path)
    })();
    if write.is_err() {
        let _ = fs::remove_file(tmp);
        return Err(Tools);
    }
    Ok(bytes)
}
pub(super) struct Runtime(pub PathBuf);
impl Drop for Runtime {
    fn drop(&mut self) {
        if plain(&self.0) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
}
fn extract(bytes: &[u8], folder: &Path, python: bool) -> Result<()> {
    let mut zip = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|_| Tools)?;
    for i in 0..zip.len() {
        let mut item = zip.by_index(i).map_err(|_| Tools)?;
        let name = item.enclosed_name().ok_or(Tools)?;
        if !python
            && !matches!(
                item.name(),
                "socks.py" | "sockshandler.py" | "PySocks-1.7.1.dist-info/LICENSE"
            )
        {
            continue;
        }
        let dest = if python {
            if name.components().count() != 1 {
                return Err(Tools);
            }
            folder.join(name)
        } else if item.name().ends_with("LICENSE") {
            folder.join("PySocks-LICENSE.txt")
        } else {
            folder.join(name)
        };
        let mut file = fs::File::create_new(dest).map_err(|_| Storage)?;
        std::io::copy(&mut item, &mut file).map_err(|_| Storage)?;
    }
    Ok(())
}
pub(super) fn install(data: &Path, report: &mut dyn FnMut(String)) -> Result<Runtime> {
    static INSTALL: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let _install = INSTALL.lock().map_err(|_| Tools)?;
    let root = data.join("tools/yt-dlp");
    fs::create_dir_all(&root).map_err(|_| Storage)?;
    if !plain(&root) {
        return Err(Tools);
    }
    space(&root.join("python.zip"), 0)?;
    report("正在校验下载工具 1/3 · Python".into());
    let python = pinned(&root, "python.zip", PY, PY_SHA)?;
    report("正在校验下载工具 2/3 · PySocks".into());
    let socks = pinned(&root, "socks.whl", SOCKS, SOCKS_SHA)?;
    let manifest = root.join("update.json");
    let (version, digest) = if manifest.exists() {
        if !plain(&manifest) || fs::metadata(&manifest).map_err(|_| Tools)?.len() > 4096 {
            return Err(Tools);
        }
        let key = ROOT.and_then(|s| hex(s, 32)).ok_or(Tools)?;
        let m = authenticated(&fs::read(&manifest).map_err(|_| Tools)?, &key).ok_or(Tools)?;
        (m.version, m.sha256)
    } else {
        (VERSION.into(), YT_SHA.into())
    };
    report("正在校验下载工具 3/3 · yt-dlp".into());
    let yt = pinned(
        &root,
        "yt-dlp",
        &format!("https://github.com/yt-dlp/yt-dlp/releases/download/{version}/yt-dlp"),
        &digest,
    )?;
    let archive = zip::ZipArchive::new(Cursor::new(&yt)).map_err(|_| Tools)?;
    if archive.file_names().any(|name| {
        matches!(
            name.to_ascii_lowercase().rsplit('.').next(),
            Some("pyd" | "dll" | "exe" | "so")
        )
    }) {
        return Err(Tools);
    }
    // Never load DLLs from a previous extraction. No mutable cache is a trust source.
    let dir = root.join(super::super::short_id("run"));
    Private::new()
        .and_then(|p| p.create(&dir))
        .map_err(|_| Storage)?;
    let runtime = Runtime(dir);
    extract(&python, &runtime.0, true)?;
    extract(&socks, &runtime.0, false)?;
    fs::write(runtime.0.join("yt-dlp"), yt).map_err(|_| Storage)?;
    if !["python.exe", "python312.dll"]
        .iter()
        .all(|name| trusted(&runtime.0.join(name)))
    {
        return Err(Tools);
    }
    Ok(runtime)
}
#[test]
fn manifest_rejects_tampering() {
    use ring::signature::{Ed25519KeyPair, KeyPair};
    let key = Ed25519KeyPair::from_seed_unchecked(&[17; 32]).unwrap();
    let sig = key.sign(format!("BKCut-yt-dlp-v1\n2027.01.01\n{YT_SHA}\n").as_bytes());
    let encoded: String = sig.as_ref().iter().map(|b| format!("{b:02x}")).collect();
    let raw =
        serde_json::json!({"version":"2027.01.01","sha256":YT_SHA,"signature":encoded}).to_string();
    assert!(authenticated(raw.as_bytes(), key.public_key().as_ref()).is_some());
    assert!(
        authenticated(
            raw.replace(YT_SHA, PY_SHA).as_bytes(),
            key.public_key().as_ref()
        )
        .is_none()
    );
    assert!(authenticated(raw.as_bytes(), &[0; 32]).is_none());
}
