// SPDX-License-Identifier: AGPL-3.0-or-later
use super::super::{
    material_browser,
    win_guard::{Job, Private, plain},
};
use super::*;
use std::{
    os::windows::io::AsRawHandle,
    process::{Command, Stdio},
    time::{Duration, Instant},
};

fn random() -> Result<String> {
    let mut bytes = [0; 16];
    getrandom::fill(&mut bytes).map_err(|_| Storage)?;
    Ok(format!("{:032x}", u128::from_le_bytes(bytes)))
}
fn wipe(path: &Path) {
    if !plain(path) || !path.is_file() {
        return;
    }
    if let Ok(mut f) = fs::OpenOptions::new().write(true).open(path) {
        use windows_sys::Win32::Storage::FileSystem::{
            BY_HANDLE_FILE_INFORMATION, GetFileInformationByHandle,
        };
        let single = unsafe {
            let mut info: BY_HANDLE_FILE_INFORMATION = std::mem::zeroed();
            GetFileInformationByHandle(f.as_raw_handle() as isize, &mut info) != 0
                && info.nNumberOfLinks == 1
        };
        if let Ok(m) = f.metadata()
            && single
        {
            let _ = std::io::copy(&mut std::io::repeat(0).take(m.len()), &mut f);
            let _ = f.sync_all();
        }
    }
    let _ = fs::remove_file(path);
}
pub(crate) fn cleanup(data: &Path, _writer: &fs::File) {
    let runtime = data.join("tools/yt-dlp");
    if plain(&runtime)
        && let Ok(entries) = fs::read_dir(&runtime)
    {
        let run_name = Regex::new(r"^run-[a-f0-9]{1,16}-[a-f0-9]{8}$").unwrap();
        for entry in entries.flatten() {
            let path = entry.path();
            if run_name.is_match(&entry.file_name().to_string_lossy())
                && plain(&path)
                && path.is_dir()
            {
                drop(tools::Runtime(path));
            }
        }
    }
    let dir = data.join("bkcut-workbench/.ephemeral-cookies");
    if !plain(&dir) {
        return;
    }
    if let Ok(entries) = fs::read_dir(&dir) {
        for entry in entries.flatten() {
            let file = entry.path();
            if file.extension().is_some_and(|s| s == "txt") {
                wipe(&file)
            }
        }
    }
    let _ = fs::remove_dir(dir);
}
struct Secret(PathBuf);
impl Drop for Secret {
    fn drop(&mut self) {
        wipe(&self.0);
        if let Some(parent) = self.0.parent() {
            let _ = fs::remove_dir(parent);
        }
    }
}
fn secret(root: &Path, text: &str) -> Result<Secret> {
    let dir = root.join(".ephemeral-cookies");
    if !plain(root) {
        return Err(Storage);
    }
    let acl = Private::new().map_err(|_| Storage)?;
    if let Err(e) = acl.create(&dir)
        && e.kind() != std::io::ErrorKind::AlreadyExists
    {
        return Err(Storage);
    }
    if !plain(&dir) || !dir.is_dir() {
        return Err(Storage);
    }
    let secret = Secret(dir.join(format!("{}.txt", random()?)));
    let mut file = acl.file(&secret.0).map_err(|_| Storage)?;
    file.write_all(text.as_bytes())
        .and_then(|_| file.sync_all())
        .map_err(|_| Storage)?;
    Ok(secret)
}

pub(in crate::panes::bkcut_workbench) fn prepare(data: &Path) -> &'static str {
    match tools::install(data, &mut |_| {}) {
        Ok(_) => "备用下载工具已安装并通过校验",
        Err(error) => error.message(),
    }
}

const GUARD: &str = include_str!("tier3_guard.py");
fn command(runtime: &Path, site: &str, proxy: &str) -> Command {
    let mut c = Command::new(runtime.join("python.exe"));
    c.current_dir(runtime)
        .env_clear()
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .stdout(Stdio::piped());
    for key in ["SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LOCALAPPDATA"] {
        if let Some(v) = std::env::var_os(key) {
            c.env(key, v);
        }
    }
    c.args(["-I", "-B", "-c", GUARD, site, proxy])
        .args([
            "--ignore-config",
            "--no-exec",
            "--no-plugin-dirs",
            "--no-js-runtimes",
            "--no-remote-components",
            "--no-playlist",
            "--playlist-items",
            "1",
            "--no-cache-dir",
            "--no-write-info-json",
            "--no-part",
            "--socket-timeout",
            "20",
            "--retries",
            "2",
            "--max-filesize",
            "512M",
            "-S",
            "vcodec:h264,acodec:aac,ext:mp4",
            "--fixup",
            "never",
            "--ffmpeg-location",
        ])
        .arg(runtime.join("no-external-tools"));
    c
}
fn run(cmd: &mut Command, seconds: u64) -> Result<Vec<u8>> {
    check_cancel()?;
    let job = Job::new().map_err(|_| Tools)?;
    let mut child = job.start(cmd).map_err(|_| Tools)?;
    let output = child.stdout.take().ok_or(Tools)?;
    let reader = std::thread::spawn(move || {
        let mut buf = vec![];
        output.take(8193).read_to_end(&mut buf).ok()?;
        (buf.len() <= 8192).then_some(buf)
    });
    let start = Instant::now();
    let result = loop {
        if check_cancel().is_err() {
            break Err(Cancelled);
        }
        if start.elapsed().as_secs() >= seconds {
            break Err(Unavailable);
        }
        match child.try_wait() {
            Ok(Some(status)) => {
                break if status.success() {
                    Ok(())
                } else {
                    Err(Unavailable)
                };
            }
            Err(_) => break Err(Tools),
            Ok(None) => std::thread::sleep(Duration::from_millis(40)),
        }
    };
    let stopped = job.finish();
    drop(job);
    child.wait().map_err(|_| Tools)?;
    stopped.map_err(|_| Tools)?;
    let output = reader.join().map_err(|_| Tools)?;
    result?;
    output.ok_or(Tools)
}

fn eligible(record: &MaterialRecord) -> Option<(String, String)> {
    let site = record.site_code.as_str();
    if !matches!(site, "XHS" | "IG" | "DY")
        || record
            .fields
            .get("mediaType")
            .is_some_and(|v| v.contains("图集"))
    {
        return None;
    }
    let raw = internal_fetch_link(site, record.fields.get("url")?)?;
    let id = page_id(site, &raw)?;
    if record.key != format!("{site}-{id}") || raw.contains("/note/") || raw.contains("/slides/") {
        return None;
    }
    Some((id, raw))
}
pub(super) fn transfer(
    record: &MaterialRecord,
    root: &Path,
    ticket: &str,
    report: &mut dyn FnMut(String),
) -> Result<Batch> {
    let (id, raw) = eligible(record).ok_or(Unavailable)?;
    let workbench = root.parent().ok_or(Storage)?;
    let data = workbench.parent().ok_or(Storage)?;
    let runtime = tools::install(data, report)?;
    let url = Url::parse(&raw).map_err(|_| Identity)?;
    let proxy = network::proxy(&url)
        .map(|p| {
            format!(
                "{}://{}",
                if p.scheme == "socks5" {
                    "socks5h"
                } else {
                    p.scheme
                },
                p.addr
            )
        })
        .unwrap_or_default();
    let (dir, target) = folders(root, ticket)?;
    fs::create_dir_all(root).map_err(|_| Storage)?;
    if !plain(root) {
        return Err(Storage);
    }
    fs::create_dir(&dir).map_err(|_| Storage)?;
    let mut batch = Batch {
        id,
        paths: vec![],
        bytes: 0,
        width: 0,
        height: 0,
        ms: 0,
        dir,
        committed: false,
    };
    let temp = material_browser::export(&record.site_code, workbench.join("platform-window"))
        .map_err(|_| Tools)?
        .map(|s| secret(workbench, &s))
        .transpose()?;
    let base = || {
        let mut c = command(&runtime.0, &record.site_code, &proxy);
        c.arg("-P")
            .arg(&batch.dir)
            .args(["-o", "%(autonumber)03d-%(format_id)s.%(ext)s"]);
        if let Some(cookie) = &temp {
            c.arg("--cookies").arg(&cookie.0);
        }
        c
    };
    report("下载工具正在选择 HTTPS 音视频轨".into());
    // yt-dlp has no --proto flag. Filter both the candidate and the final formats.
    let selection = run(
        base().args([
            "--simulate",
            "--print",
            "%(format_id)s",
            "-f",
            "b[protocol=https]/bv[protocol=https]+ba[protocol=https]/bv[protocol=https]",
            "--",
            &raw,
        ]),
        60,
    )?;
    let formats = std::str::from_utf8(&selection).map_err(|_| Invalid)?.trim();
    if !Regex::new(r"^[a-zA-Z0-9_.-]{1,100}(\+[a-zA-Z0-9_.-]{1,100})?$")
        .unwrap()
        .is_match(formats)
    {
        return Err(Invalid);
    }
    let selector = formats
        .split('+')
        .map(|id| format!("{id}[protocol=https]"))
        .collect::<Vec<_>>()
        .join(",");
    report("下载工具正在获取原片".into());
    run(base().args(["--quiet", "-f", &selector, "--", &raw]), 180)?;
    drop(temp);
    let mut video = None;
    let mut audio = None;
    let mut total = 0;
    for entry in fs::read_dir(&batch.dir).map_err(|_| Storage)? {
        let path = entry.map_err(|_| Storage)?.path();
        if !plain(&path)
            || !path.is_file()
            || !matches!(
                path.extension().and_then(|v| v.to_str()),
                Some("mp4" | "m4a" | "webm" | "opus")
            )
        {
            return Err(Invalid);
        }
        total += fs::metadata(&path).map_err(|_| Storage)?.len();
        if total > MAX {
            return Err(Invalid);
        }
        let mut head = [0; 12];
        fs::File::open(&path)
            .and_then(|mut f| f.read_exact(&mut head))
            .map_err(|_| Invalid)?;
        if &head[4..8] != b"ftyp" && !head.starts_with(&[0x1a, 0x45, 0xdf, 0xa3]) {
            return Err(Invalid);
        }
        let info = concat_media::probe(&path).map_err(|_| Invalid)?;
        let slot = if info.video.is_some() {
            &mut video
        } else if info.audio.is_some() {
            &mut audio
        } else {
            return Err(Invalid);
        };
        if slot.replace(path).is_some() {
            return Err(Invalid);
        }
    }
    let mut source = video.ok_or(Invalid)?;
    require_tracks(formats, audio.is_some())?;
    if let Some(sound) = audio {
        let mux = batch.dir.join("mux.part");
        concat_media::audio::mux_dash(&source, Some(&sound), &mux).map_err(|_| Invalid)?;
        for file in [source, sound] {
            fs::remove_file(file).map_err(|_| Storage)?;
        }
        source = mux;
    }
    check_cancel()?;
    let info = dash::verified_file(&source, MAX)?;
    let path = batch.dir.join(format!("001.{}", info.ext));
    if source != path {
        fs::rename(source, &path).map_err(|_| Storage)?;
    }
    batch.paths.push(path.to_string_lossy().into());
    batch.width = info.w;
    batch.height = info.h;
    batch.bytes = info.bytes;
    batch.ms = info.ms;
    batch.seal(&record.key)?;
    batch.publish(&target)?;
    Ok(batch)
}
fn require_tracks(formats: &str, audio: bool) -> Result<()> {
    if formats.contains('+') && !audio {
        return Err(Invalid);
    }
    Ok(())
}

#[test]
fn split_selection_cannot_become_a_silent_clip() {
    assert!(require_tracks("v+a", true).is_ok());
    assert_eq!(require_tracks("v+a", false), Err(Invalid));
    assert!(require_tracks("silent", false).is_ok());
}
#[test]
fn secondary_writer_does_not_clean_active_secret() {
    let root = std::env::temp_dir().join(super::super::short_id("lock"));
    let writer = super::super::storage::writer(&root).unwrap();
    let first = secret(&root.join("bkcut-workbench"), "first").unwrap();
    let secret = secret(&root.join("bkcut-workbench"), "fake").unwrap();
    drop(first);
    let run = root.join("tools/yt-dlp/run-1-abcdef12");
    fs::create_dir_all(&run).unwrap();
    let keep = run.with_file_name("run-user");
    fs::create_dir(&keep).unwrap();
    assert!(super::super::storage::writer(&root).is_err());
    assert!(secret.0.exists());
    cleanup(&root, &writer);
    assert!(!secret.0.exists());
    assert!(!run.exists() && keep.exists());
    drop(writer);
    fs::remove_dir_all(root).unwrap();
}
#[test]
#[ignore = "requires official pinned archives in BKCUT_TOOL_FIXTURES"]
fn offline_runtime() {
    let data = std::env::temp_dir().join(super::super::short_id("tools"));
    let dir = data.join("tools/yt-dlp");
    fs::create_dir_all(&dir).unwrap();
    let fixtures = PathBuf::from(std::env::var_os("BKCUT_TOOL_FIXTURES").unwrap());
    for name in ["python.zip", "yt-dlp", "socks.whl"] {
        fs::copy(fixtures.join(name), dir.join(name)).unwrap();
    }
    let runtime = tools::install(&data, &mut |_| {}).unwrap();
    let version = run(command(&runtime.0, "IG", "").arg("--version"), 15).unwrap();
    assert_eq!(std::str::from_utf8(&version).unwrap().trim(), "2026.12.12");
    let mut check = Command::new(runtime.0.join("python.exe"));
    let code = format!(
        "__name__ = 'offline'\n{GUARD}\n{}",
        include_str!("tier3_check.py")
    );
    check
        .current_dir(&runtime.0)
        .stdout(Stdio::piped())
        .args(["-I", "-B", "-c", &code]);
    assert_eq!(
        std::str::from_utf8(&run(&mut check, 25).unwrap())
            .unwrap()
            .trim(),
        "ok"
    );
    let mut c = command(&runtime.0, "IG", "");
    let mut python = Command::new(runtime.0.join("python.exe"));
    python.current_dir(&runtime.0).stdout(Stdio::piped()).args([
        "-I",
        "-B",
        "-c",
        "import socks; print(socks.__version__)",
    ]);
    assert_eq!(
        std::str::from_utf8(&run(&mut python, 10).unwrap())
            .unwrap()
            .trim(),
        "1.7.1"
    );
    assert!(matches!(
        run(c.args(["--simulate", "--", "invalid:"]), 5),
        Err(Unavailable)
    ));
    assert!(!super::super::win_guard::trusted(&dir.join("yt-dlp")));
    drop(runtime);
    fs::remove_dir_all(data).unwrap();
}
