// SPDX-License-Identifier: AGPL-3.0-or-later
//! Explicit, live smoke test against an empty personal relay. Leaves one synthetic
//! project in the relay so it can also be opened manually from a different device.
use concat_host::{
    AppDirs,
    projects::{self, cloud},
};
use serde_json::{Value, json};
use std::{collections::BTreeMap, fs, io::Read, path::Path, process::Command, time::Instant};

#[test]
#[ignore = "writes three revisions to a real HTTPS relay; requires FFmpeg and credentials on stdin"]
fn personal_relay() {
    assert_eq!(
        std::env::var("BKCUT_PILOT_TEST").as_deref(),
        Ok("synthetic-only")
    );
    let mut input = String::new();
    std::io::stdin()
        .take(2048)
        .read_to_string(&mut input)
        .unwrap();
    let mut values = input.split_whitespace();
    let url = values.next().unwrap();
    let phone_code = values.next().unwrap();
    let pc_code = values.next().unwrap();
    assert!(url.starts_with("https://") && phone_code != pc_code && values.next().is_none());
    let tmp = tempfile::tempdir().unwrap();
    let phone = AppDirs::under(&tmp.path().join("phone"));
    let pc = AppDirs::under(&tmp.path().join("pc"));
    let fonts = BTreeMap::from([(
        "BK Heavy".to_owned(),
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../assets/quickcut/black.otf"),
    )]);
    let sync = |dirs: &AppDirs, token: &str, key: &str| {
        let mut q = json!({"url":url, "token":token, "key":key});
        let preview = cloud::run(dirs, &q, &fonts).unwrap();
        if preview["confirm"].is_null() {
            return preview;
        }
        q["confirm"] = preview["confirm"].clone();
        let out = cloud::run(dirs, &q, &fonts).unwrap();
        assert!(out["confirm"].is_null() && out["message"].is_string());
        out
    };
    for (dirs, token) in [(&pc, pc_code), (&phone, phone_code)] {
        assert!(
            sync(dirs, token, "")["rows"].as_array().unwrap().is_empty(),
            "pilot requires an empty relay"
        );
    }
    let root = phone.data.join("synthetic");
    fs::create_dir_all(&root).unwrap();
    let media = root.join("synthetic.mp4");
    let status = Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=1280x720:rate=30",
            "-t",
            "10",
            "-an",
            "-c:v",
            "libx264",
            "-threads",
            "2",
            "-preset",
            "veryfast",
            "-b:v",
            "8M",
            "-minrate",
            "8M",
            "-maxrate",
            "8M",
            "-bufsize",
            "8M",
            "-x264-params",
            "nal-hrd=cbr",
        ])
        .arg(&media)
        .status()
        .unwrap();
    assert!(status.success());
    let bytes = fs::metadata(&media).unwrap().len();
    assert!((8 * 1024 * 1024..12 * 1024 * 1024).contains(&bytes));
    let mut unique = [0; 16];
    getrandom::fill(&mut unique).unwrap();
    let id = format!("bkcat-project:{:032x}", u128::from_be_bytes(unique));
    let manifest = json!({"name":"云同步测试 · 合成视频","concat":env!("CARGO_PKG_VERSION"),"video":{"width":1280,"height":720,"rateNum":30,"rateDen":1},"bkCutNativeDocument":1,"bkCatProjectId":id});
    let doc = json!({"concat-project":1,"mint":{"0":7},"view":{"showing":"tl1","tabs":["tl1"]},"bkCatProjectId":id,
        "media":{"m6":{"path":media,"name":"synthetic.mp4","length":7056000000_u64,"rate":{"num":30,"den":1},"size":{"width":1280,"height":720},"video_codec":"h264"}},
        "sequences":{"tl1":{"name":"Timeline 1","frame":{"width":1280,"height":720,"rate":{"num":30,"den":1}}}},
        "lanes":{"t2":{"sequence":"tl1","order":"i"}},"items":{"c7":{"lane":"t2","start":0,"len":7056000000_u64,"content":{"media":{"media":"m6"}},"name":"合成视频"}},"fonts":[{"family":"BK Heavy","path":"original-font"}]});
    fs::write(root.join("concat.json"), manifest.to_string()).unwrap();
    fs::write(root.join("project.concat"), doc.to_string()).unwrap();
    projects::remember(
        &phone.config,
        &projects::open(root.to_str().unwrap()).unwrap(),
    )
    .unwrap();
    let clock = Instant::now();
    sync(&phone, phone_code, &id);
    println!(
        "published {bytes} bytes in {:.2}s",
        clock.elapsed().as_secs_f64()
    );
    let list = sync(&pc, pc_code, "");
    let key = list["rows"][0]["key"].as_str().unwrap();
    let clock = Instant::now();
    sync(&pc, pc_code, key);
    println!("restored in {:.2}s", clock.elapsed().as_secs_f64());
    let copy = std::path::PathBuf::from(&projects::list(&pc.config)[0].path);
    let read = |p: &Path| projects::read_native_pair_evidence(p).unwrap().unwrap().1;
    let restored = read(&copy);
    assert_ne!(restored["bkCatProjectId"], id);
    assert_eq!(restored["fonts"][0]["path"], json!(fonts["BK Heavy"]));
    assert!(
        fs::read(restored["media"]["m6"]["path"].as_str().unwrap()).unwrap()
            == fs::read(media).unwrap()
    );
    let edit = |p: &Path, title: &str| {
        let mut d: Value = read(p);
        d["items"]["c7"]["name"] = json!(title);
        fs::write(p.join("project.concat"), d.to_string()).unwrap();
    };
    edit(&copy, "电脑修改");
    let clock = Instant::now();
    sync(&pc, pc_code, key);
    println!("metadata update in {:.2}s", clock.elapsed().as_secs_f64());
    sync(&phone, phone_code, key);
    assert_eq!(read(&root)["items"]["c7"]["name"], "电脑修改");
    assert_eq!(projects::list(&phone.config).len(), 1);
    edit(&root, "移动端修改");
    edit(&copy, "电脑离线稿");
    sync(&phone, phone_code, key);
    let conflict = sync(&pc, pc_code, key);
    let backup = projects::list(&pc.config)
        .into_iter()
        .find(|p| p.name == conflict["copy"])
        .unwrap();
    assert_eq!(
        read(Path::new(&backup.path))["items"]["c7"]["name"],
        "电脑离线稿"
    );
    assert_eq!(read(&copy)["items"]["c7"]["name"], "移动端修改");
    assert!(
        sync(&pc, pc_code, key)["message"]
            .as_str()
            .unwrap()
            .contains("第 3 版")
    );
}
