// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use std::io::BufRead;
use std::process::{Child, Command, Stdio};

struct Relay(Child);
impl Drop for Relay {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

#[test]
fn reject_insecure_remote_and_unsafe_file_names() {
    for url in [
        "http://example.org",
        "https://example.org/prefix",
        "https://a@b",
        "https://a?key=x",
    ] {
        assert!(Client::new(url, &"0".repeat(64)).is_err());
    }
    assert!(check_file("../bad", 512).is_err());
    assert!(check_file("jpeg", 49 << 20).is_err());
    assert!(check_file("mp4", 512 << 20).is_ok());
}

#[test]
fn cloud_upload_requires_a_regular_file_without_parent_traversal() {
    let tmp = tempfile::tempdir().unwrap();
    let media = tmp.path().join("media");
    fs::create_dir(&media).unwrap();
    fs::write(media.join("clip.mp4"), b"fixture").unwrap();
    assert!(plain(&media.join("clip.mp4")));
    assert!(!plain(&media));
    assert!(!plain(&media.join("../media/clip.mp4")));
    assert!(!plain(&media.join("missing.mp4")));
    #[cfg(unix)]
    {
        let alias = tmp.path().join("alias");
        std::os::unix::fs::symlink(&media, &alias).unwrap();
        assert!(!plain(&alias.join("clip.mp4")));
    }
}

#[test]
fn android_album_pages_resolve_only_supported_local_image_signatures() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("p1.img");
    for (header, expected) in [
        (&b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01"[..], "jpg"),
        (&b"\x89PNG\r\n\x1a\n\x00\x00\x00\r"[..], "png"),
        (&b"RIFF\x20\x00\x00\x00WEBP"[..], "webp"),
    ] {
        fs::write(&path, header).unwrap();
        assert_eq!(local_extension(&path).unwrap(), expected);
        assert_eq!(fs::read(&path).unwrap(), header);
    }
    for invalid in [
        &b"RIFF\x20\x00\x00\x00WAVE"[..],
        &b"\xff\xd8"[..],
        &b"not an image"[..],
    ] {
        fs::write(&path, invalid).unwrap();
        assert!(local_extension(&path).is_err());
    }
    assert!(check_file("img", 100).is_err());
}

#[test]
fn resume_keeps_only_complete_blocks_and_writes_at_the_correct_offset() {
    use std::io::Write;
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("torn.part");
    let block = http::CHUNK as usize;
    fs::write(&path, vec![7; block + 5]).unwrap();
    let (mut f, start) = http::resume(&path, http::CHUNK + 6).unwrap();
    assert_eq!(start, http::CHUNK);
    assert_eq!(f.metadata().unwrap().len(), start);
    f.write_all(b"ending").unwrap();
    drop(f);
    let contents = fs::read(&path).unwrap();
    assert!(contents[..block].iter().all(|n| *n == 7));
    assert_eq!(&contents[block..], b"ending");
    assert_eq!(http::resume(&path, 5).unwrap().1, 0);
    assert_eq!(fs::metadata(&path).unwrap().len(), 0);
}

#[test]
fn network_permission_is_rechecked_before_every_request() {
    let permit = std::cell::Cell::new(false);
    let allowed = || permit.get();
    let client = Client::new("https://example.org", &"a".repeat(64))
        .unwrap()
        .guard(&allowed);
    for _ in 0..2 {
        assert!(client.get("").unwrap_err().contains("计费网络"));
    }
}

#[test]
#[ignore = "requires Python 3 with sqlite3 and the native media runtime"]
fn cloud_loopback() {
    let temp = tempfile::tempdir().unwrap();
    let server_root = temp.path().join("server");
    let mut proc = Relay(
        Command::new(if cfg!(windows) { "python" } else { "python3" })
            .args([
                "-B",
                "-u",
                "-c",
                r#"
from relay import *
from wsgiref.simple_server import make_server
import sys
path=Path(sys.argv[1])
initialize(path)
server=make_server("127.0.0.1",0,relay(path))
print(server.server_port,issue(path,"phone"),issue(path,"pc"))
server.serve_forever()
"#,
            ])
            .arg(&server_root)
            .current_dir(Path::new(env!("CARGO_MANIFEST_DIR")).join("../../cloud"))
            .stdout(Stdio::piped())
            .spawn()
            .unwrap(),
    );
    let mut config = String::new();
    std::io::BufReader::new(proc.0.stdout.take().unwrap())
        .read_line(&mut config)
        .unwrap();
    let fields = config.split_whitespace().collect::<Vec<_>>();
    let url = format!("http://127.0.0.1:{}", fields[0]);
    let phone = AppDirs::under(&temp.path().join("phone"));
    let pc = AppDirs::under(&temp.path().join("pc"));
    let root = phone.data.join("demo");
    fs::create_dir_all(&root).unwrap();
    fs::create_dir_all(&phone.config).unwrap();
    let media = root.join("video.mp4");
    fs::write(
        &media,
        include_bytes!("../../../../../../assets/quickcut/shot-1.mp4"),
    )
    .unwrap();
    let id = project_identity::new().unwrap();
    let m = json!({"name":"接力","concat":"0.2.15","video":{"width":1920,"height":1080,"rateNum":30,"rateDen":1},"bkCutNativeDocument":1,"bkCatProjectId":id});
    let d = json!({"concat-project":1,"mint":{"0":7},"view":{"showing":"tl1","tabs":["tl1"]},"bkCatProjectId":id,
        "media":{"m6":{"path":media,"name":"video.mp4","length":1058400000,"rate":{"num":10,"den":1},"size":{"width":32,"height":32},"video_codec":"h264"}},
        "sequences":{"tl1":{"name":"Timeline 1","frame":{"width":1920,"height":1080,"rate":{"num":30,"den":1}}}},
        "lanes":{"t2":{"sequence":"tl1","order":"i"}},"items":{"c7":{"lane":"t2","start":0,"len":1058400000,"content":{"media":{"media":"m6"}},"name":"video.mp4"}},
        "fonts":[{"family":"BK Heavy","path":"original-font"}]});
    fs::write(root.join("concat.json"), m.to_string()).unwrap();
    fs::write(root.join("project.concat"), d.to_string()).unwrap();
    let info = super::super::open(root.to_str().unwrap()).unwrap();
    super::super::remember(&phone.config, &info).unwrap();
    let fonts = Fonts::from([(
        "BK Heavy".into(),
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../assets/quickcut/black.otf"),
    )]);
    let request = |dirs: &AppDirs, token: &str, key: &str| {
        let mut q = json!({"url":url,"token":token,"key":key});
        let res = run(dirs, &q, &fonts).unwrap();
        if res["confirm"].is_string() {
            q["confirm"] = res["confirm"].clone();
            let commit = run(dirs, &q, &fonts).unwrap();
            assert!(commit.get("confirm").is_none(), "{commit}");
            commit
        } else {
            res
        }
    };
    let edit = |path: &Path, name: &str| {
        let path = path.join("project.concat");
        let mut d = parse(&fs::read(&path).unwrap()).unwrap();
        d["items"]["c7"]["name"] = json!(name);
        fs::write(path, d.to_string()).unwrap();
    };
    let title = |path: &Path| {
        super::super::read_native_pair_evidence(path)
            .unwrap()
            .unwrap()
            .1["items"]["c7"]["name"]
            .clone()
    };
    let preview = run(
        &phone,
        &json!({"url":url,"token":fields[1],"key":id}),
        &fonts,
    )
    .unwrap();
    assert!(preview["confirm"].is_string());
    assert_eq!(preview["mediaBytes"], fs::metadata(&media).unwrap().len());
    assert!(
        !fs::read_dir(phone.config.join("cloud-sync"))
            .unwrap()
            .flatten()
            .any(|e| e.path().extension().is_some_and(|x| x == "json"))
    );
    let explicit = |dirs: &AppDirs, token: &str, key: &str| {
        run(dirs, &json!({"url":url,"key":key,"token":token}), &fonts)
    };
    assert!(explicit(&phone, fields[1], &format!("download:{id}")).is_err());
    assert!(explicit(&phone, fields[1], "batch:both").unwrap()["confirm"].is_null());
    assert_eq!(request(&pc, fields[2], "")["rows"], json!([]));
    edit(&root, "确认后有改动");
    let stale = run(
        &phone,
        &json!({"url":url,"token":fields[1],"key":id,
        "confirm":preview["confirm"]}),
        &fonts,
    )
    .unwrap();
    assert_ne!(preview["confirm"], stale["confirm"]);
    assert_eq!(request(&pc, fields[2], "")["rows"], json!([]));
    request(&phone, fields[1], &id);
    let list = request(&pc, fields[2], "");
    let remote = string(&list["rows"][0]["key"]).unwrap();
    let payload = Client::new(&url, fields[2])
        .unwrap()
        .get(&format!("/{remote}/versions/1"))
        .unwrap();
    assert_eq!(payload["nativeDoc"]["media"]["m6"]["path"], "m6");
    assert!(!payload.to_string().contains(&id));
    assert!(!payload.to_string().contains(fields[1]));
    assert!(explicit(&pc, fields[2], &format!("upload:{remote}")).is_err());
    let wav = phone.data.join("silence.wav");
    let mut bytes=b"RIFF\xA4\x3E\0\0WAVEfmt \x10\0\0\0\x01\0\x01\0\x40\x1F\0\0\x80\x3E\0\0\x02\0\x10\0data\x80\x3E\0\0".to_vec();
    bytes.resize(16044, 0);
    fs::create_dir_all(&phone.data).unwrap();
    fs::write(&wav, &bytes).unwrap();
    let page = phone.data.join("p2.img");
    let image = include_bytes!("../../../assets/card-still.jpg");
    fs::write(&page, image).unwrap();
    let mut up = json!({"url":url,"token":fields[1],"key":"full:pcbmo:upload","inventory":{
        "c":[{"text":"正文","group":"测试","episode":1}],
        "b":[{"name":"静音","volume":0.25,"fade":1.5,"favorite":false,"path":wav}],
        "m":[{"key":"LOCAL-sample","fields":{"title":"片段","token":"excluded"},"files":[media,page]}]
    }});
    up["confirm"] = run(&phone, &up, &fonts).unwrap()["confirm"].clone();
    assert!(up["confirm"].is_string());
    let mut changed = up.clone();
    changed["inventory"]["c"][0]["text"] = json!("变化");
    assert!(run(&phone, &changed, &fonts).unwrap()["confirm"].is_string());
    let sent = run(&phone, &up, &fonts).unwrap();
    assert_eq!(
        string(&sent["message"]).unwrap().matches("已上传").count(),
        3,
        "{sent}"
    );
    let mut down = json!({"url":url,"token":fields[2],"key":"full:pcbmo:download","inventory":{"c":[],"b":[],"m":[]}});
    let plan = run(&pc, &down, &fonts).unwrap();
    assert!(plan["confirm"].is_string());
    assert!(super::super::list(&pc.config).is_empty());
    down["confirm"] = plan["confirm"].clone();
    let result = run(&pc, &down, &fonts).unwrap();
    let items = result["imports"].as_array().unwrap();
    assert_eq!(items.len(), 3, "{result}");
    assert_eq!(items[0]["data"]["text"], "正文");
    let mut music = up.clone();
    music["key"] = json!("library:b");
    music["inventory"]["b"][0]["favorite"] = json!(true);
    music["inventory"]["b"][0]["trackId"] =
        json!(format!("cloud-{}", items[1]["id"].as_str().unwrap()));
    let choices = run(&phone, &music, &fonts).unwrap();
    assert_eq!(choices["rows"].as_array().unwrap().len(), 1);
    assert_eq!(choices["rows"][0]["canUpload"], true);
    assert_eq!(
        fs::read(string(&items[1]["files"][0]).unwrap()).unwrap(),
        bytes
    );
    assert_eq!(items[2]["data"]["fields"], json!({"title":"片段"}));
    let received = Path::new(string(&items[2]["files"][1]).unwrap());
    assert!(received.extension().is_some_and(|ext| ext == "jpg"));
    assert_eq!(fs::read(received).unwrap(), image);
    assert_eq!(
        fs::read(string(&items[2]["files"][0]).unwrap()).unwrap(),
        fs::read(&media).unwrap()
    );
    assert!(result["message"].as_str().unwrap().contains("已处理 1 项"));
    let mut supplement = json!({"url":url,"token":fields[2],"key":"full:mo:download",
        "inventory":{"m":[{"key":"LOCAL-sample","fields":{"title":"片段"},"files":[]}]}});
    supplement["confirm"] = run(&pc, &supplement, &fonts).unwrap()["confirm"].clone();
    let extra = run(&pc, &supplement, &fonts).unwrap();
    assert_eq!(extra["imports"][0]["supplement"], true, "{extra}");
    assert_eq!(
        fs::read(string(&extra["imports"][0]["files"][0]).unwrap()).unwrap(),
        fs::read(&media).unwrap()
    );
    let copy = PathBuf::from(&super::super::list(&pc.config)[0].path);
    // Simulate process death after directory publication, before the binding save.
    let binding_file = fs::read_dir(pc.config.join("cloud-sync"))
        .unwrap()
        .flatten()
        .map(|e| e.path())
        .find(|p| p.extension().is_some_and(|s| s == "json"))
        .unwrap();
    let journal = binding_file.with_extension("receiving");
    fs::rename(&binding_file, &journal).unwrap();
    request(&pc, fields[2], remote);
    assert!(binding_file.is_file() && !journal.exists());
    assert_eq!(super::super::list(&pc.config).len(), 1);
    assert_eq!(PathBuf::from(&super::super::list(&pc.config)[0].path), copy);
    let missing = Binding::new_download(&pc, &"e".repeat(32)).unwrap();
    save(&journal, &Bindings::from([(missing.id.clone(), missing)])).unwrap();
    request(&pc, fields[2], "");
    assert!(!journal.exists());
    assert_eq!(read(&binding_file).unwrap().len(), 1);
    let mut blocked = supplement.clone();
    blocked["inventory"] = json!({"m":[],"blockedMaterials":["LOCAL-sample"]});
    blocked["confirm"] = json!("");
    assert!(run(&pc, &blocked, &fonts).unwrap().get("confirm").is_none());
    let mut missing_files = supplement.clone();
    missing_files["inventory"]["m"][0]["files"] = json!([temp.path().join("lost.mp4")]);
    missing_files["confirm"] = json!("");
    assert!(run(&pc, &missing_files, &fonts).unwrap()["confirm"].is_string());
    missing_files["inventory"]["m"][0]["files"] = json!([media, temp.path().join("lost.mp4")]);
    assert!(
        run(&pc, &missing_files, &fonts)
            .unwrap()
            .get("confirm")
            .is_none()
    );
    let doc = super::super::read_native_pair_evidence(&copy)
        .unwrap()
        .unwrap()
        .1;
    assert_ne!(doc["bkCatProjectId"], id);
    assert_eq!(doc["fonts"][0]["path"], json!(fonts["BK Heavy"]));
    assert_eq!(
        fs::read(doc["media"]["m6"]["path"].as_str().unwrap()).unwrap(),
        fs::read(&media).unwrap()
    );
    assert!(
        request(&pc, fields[2], remote)["message"]
            .as_str()
            .unwrap()
            .contains("第 1 版")
    );
    fs::write(root.join(".concat-thumb.png"), b"old").unwrap();
    fs::write(root.join(".concat-card.json"), b"old").unwrap();
    edit(&copy, "电脑编辑");
    assert!(explicit(&pc, fields[2], &format!("download:{remote}")).is_err());
    let upload = format!("upload:{remote}");
    let planned = explicit(&pc, fields[2], &upload).unwrap();
    assert_eq!(planned["mediaBytes"], 0);
    assert_eq!(planned["action"], "upload");
    request(&pc, fields[2], &upload);
    assert!(explicit(&phone, fields[1], &upload).is_err());
    assert_eq!(title(&root), "确认后有改动");
    let phone_binding = phone
        .config
        .join("cloud-sync")
        .join(binding_file.file_name().unwrap());
    let before = fs::read(&phone_binding).unwrap();
    request(&phone, fields[1], &format!("download:{remote}"));
    assert_eq!(title(&root), "电脑编辑");
    // Both devices reached the same content, but this one's baseline is v1.
    fs::write(&phone_binding, &before).unwrap();
    let baseline = explicit(&phone, fields[1], "batch:both").unwrap();
    assert!(baseline["confirm"].is_string(), "{baseline}");
    assert_eq!(fs::read(&phone_binding).unwrap(), before);
    request(&phone, fields[1], "batch:both");
    assert_eq!(read(&phone_binding).unwrap()[remote].rev, 2);
    assert!(!root.join(".concat-thumb.png").exists());
    assert!(!root.join(".concat-card.json").exists());
    assert_eq!(super::super::list(&phone.config).len(), 1);
    edit(&root, "手机编辑");
    edit(&copy, "离线编辑");
    let edited_media = PathBuf::from(doc["media"]["m6"]["path"].as_str().unwrap());
    let other = include_bytes!("../../../../../../assets/quickcut/shot-2.mp4");
    fs::write(&edited_media, other).unwrap();
    request(&phone, fields[1], remote);
    assert!(explicit(&pc, fields[2], &upload).is_err());
    assert!(explicit(&pc, fields[2], "batch:both").unwrap()["confirm"].is_null());
    assert_eq!(title(&copy), "离线编辑");
    let mut q = json!({"url":url,"token":fields[2],"key":remote});
    q["confirm"] = run(&pc, &q, &fonts).unwrap()["confirm"].clone();
    let requests = std::cell::Cell::new(0);
    let stop_before_file = || {
        requests.set(requests.get() + 1);
        requests.get() <= 2
    };
    assert!(
        run_with_network_check(&pc, &q, &fonts, &stop_before_file)
            .unwrap_err()
            .contains("计费网络")
    );
    assert_eq!(super::super::list(&pc.config).len(), 1);
    assert_eq!(title(&copy), "离线编辑");
    let result = request(&pc, fields[2], remote);
    assert!(result["copy"].is_string());
    assert_eq!(title(&copy), "手机编辑");
    let backup = super::super::list(&pc.config)
        .into_iter()
        .find(|x| x.name == result["copy"])
        .unwrap();
    assert_eq!(title(Path::new(&backup.path)), "离线编辑");
    assert!(fs::read(&edited_media).unwrap() == other);
    let restored = super::super::read_native_pair_evidence(&copy)
        .unwrap()
        .unwrap()
        .1;
    let restored_path = PathBuf::from(restored["media"]["m6"]["path"].as_str().unwrap());
    assert_ne!(restored_path, edited_media);
    assert!(fs::read(&restored_path).unwrap() == fs::read(&media).unwrap());
    let _held = ProjectLock::acquire(&copy, "test").unwrap();
    assert!(
        run(
            &pc,
            &json!({"url":url,"key":remote,"token":fields[2]}),
            &fonts
        )
        .is_err()
    );
    drop(_held);
    let current = || PathBuf::from(&super::super::list(&pc.config)[0].path);
    // A missing file must not prevent a fresh download or destroy unsaved local edits.
    edit(&copy, "待修复的本机剪辑");
    fs::remove_file(restored_path).unwrap();
    let recovery = run(
        &pc,
        &json!({"url":url,"key":remote,"token":fields[2]}),
        &fonts,
    )
    .unwrap();
    assert!(recovery["message"].as_str().unwrap().contains("新目录"));
    assert_eq!(current(), copy);
    request(&pc, fields[2], remote);
    let downloaded = current();
    assert_ne!(downloaded, copy);
    assert_eq!(title(&downloaded), "手机编辑");
    assert_eq!(title(&copy), "待修复的本机剪辑");
    // Simulate removal, a fresh process, and a different file at the old location.
    fs::rename(&downloaded, temp.path().join("offline")).unwrap();
    assert!(
        request(&pc, fields[2], "")["rows"][0]["label"]
            .as_str()
            .unwrap()
            .contains("重新下载")
    );
    fs::create_dir(&downloaded).unwrap();
    fs::write(downloaded.join("unrelated"), "keep").unwrap();
    request(&pc, fields[2], remote);
    let fresh = current();
    assert_ne!(fresh, downloaded);
    assert_eq!(fs::read(downloaded.join("unrelated")).unwrap(), b"keep");
    assert_eq!(title(&fresh), "手机编辑");
    assert!(
        request(&pc, fields[2], remote)["message"]
            .as_str()
            .unwrap()
            .contains("第 3 版")
    );

    // A restored database can reuse v3. Simulate an unchanged local branch
    // whose previous v3 is no longer the one served by this relay.
    edit(&fresh, "旧分支的第 3 版");
    let file = fs::read_dir(pc.config.join("cloud-sync"))
        .unwrap()
        .flatten()
        .map(|e| e.path())
        .find(|p| p.extension().is_some_and(|x| x == "json"))
        .unwrap();
    let mut state = read(&file).unwrap();
    let b = state.get_mut(remote).unwrap();
    b.hash = pair::capture(&fresh, b, &fonts).unwrap().unwrap().hash;
    b.tag = "0".repeat(64);
    save(&file, &state).unwrap();
    let download = format!("download:{remote}");
    assert!(
        explicit(&pc, fields[2], &download)
            .unwrap_err()
            .contains("历史")
    );
    // A later head cannot conceal a different ancestor when both sides edited.
    state.get_mut(remote).unwrap().rev = 2;
    save(&file, &state).unwrap();
    edit(&fresh, "旧分支又编辑");
    assert!(
        explicit(&pc, fields[2], &download)
            .unwrap_err()
            .contains("历史")
    );
    assert_eq!(title(&fresh), "旧分支又编辑");
    state.get_mut(remote).unwrap().rev = 3;
    save(&file, &state).unwrap();
    edit(&fresh, "旧分支的第 3 版");
    let divergent = request(&pc, fields[2], remote);
    assert!(divergent["copy"].is_string());
    assert_eq!(title(&fresh), "手机编辑");
    let preserved = super::super::list(&pc.config)
        .into_iter()
        .find(|x| x.name == divergent["copy"])
        .unwrap();
    assert_eq!(title(Path::new(&preserved.path)), "旧分支的第 3 版");

    // A byte-identical image that changed extension must round-trip with
    // the new extension. Checking a second time must not create a revision.
    for (ext, revision) in [("img", 4), ("jpg", 4), ("jpeg", 5)] {
        let path = root.join(format!("photo.{ext}"));
        fs::write(&path, image).unwrap();
        let mut d = parse(&fs::read(root.join("project.concat")).unwrap()).unwrap();
        d["media"]["m6"]["path"] = json!(path);
        fs::write(root.join("project.concat"), d.to_string()).unwrap();
        request(&phone, fields[1], remote);
        request(&pc, fields[2], remote);
        let after = run(
            &pc,
            &json!({"url":url,"token":fields[2],"key":remote}),
            &fonts,
        )
        .unwrap();
        assert!(after["confirm"].is_null());
        assert!(
            after["message"]
                .as_str()
                .unwrap()
                .contains(&format!("第 {revision} 版"))
        );
    }
}
