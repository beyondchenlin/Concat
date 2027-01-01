//! BKMT1 is a stream of private records and bounded blobs. Never accept filesystem paths.
use super::*;
use sha2::{Digest, Sha256};
use std::io::{self, BufReader, BufWriter};
type Result<T> = std::io::Result<T>;
const MAGIC: &[u8] = b"BKMT1\n";
fn require(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "个人包格式、大小或文件校验不符",
        ))
    }
}
fn transfer(r: &mut impl Read, w: &mut impl Write, mut n: u64) -> Result<[u8; 32]> {
    let mut sha = Sha256::new();
    let mut buf = [0u8; 65536];
    while n > 0 {
        let part = n.min(buf.len() as u64) as usize;
        r.read_exact(&mut buf[..part])?;
        sha.update(&buf[..part]);
        w.write_all(&buf[..part])?;
        n -= part as u64;
    }
    Ok(sha.finalize().into())
}
fn allow(field: &str) -> bool {
    (WORKTABLE_KEYS.contains(&field) && !matches!(field, "audio" | "cover" | "state"))
        || matches!(
            field,
            "label" | "category" | "note" | "noMedia" | "noCover" | "origins" | "review"
        )
}
pub(in crate::panes::bkcut_workbench) fn safe_meta(
    site: &str,
    fields: &BTreeMap<String, String>,
) -> BTreeMap<String, String> {
    fields
        .iter()
        .filter(|(k, _)| allow(k))
        .filter_map(|(k, v)| {
            let text = match k.as_str() {
                "url" => download::public_link(site, v)?,
                "profile" => {
                    let u = url::Url::parse(v).ok()?;
                    download::profile(site, &u)?;
                    v.split(['?', '#']).next()?.to_owned()
                }
                _ => v.clone(),
            };
            Some((k.clone(), text))
        })
        .collect()
}
pub(super) fn ext_ok(s: &str) -> bool {
    matches!(
        s,
        "mp4"
            | "mkv"
            | "mov"
            | "m4v"
            | "webm"
            | "jpg"
            | "png"
            | "jpeg"
            | "webp"
            | "gif"
            | "heic"
            | "avif"
            | "bmp"
            | "mp3"
            | "wav"
            | "m4a"
            | "flac"
            | "aac"
            | "ogg"
            | "opus"
    )
}
fn check_key(key: &str) -> Result<&str> {
    let (site, id) = key.split_once('-').unwrap_or_default();
    require(
        matches!(site, "DY" | "KS" | "XHS" | "IG" | "LOCAL")
            && (1..=180).contains(&id.len())
            && id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b)),
    )?;
    Ok(site)
}
fn check_limits(count: usize, n: u64, total: &mut u64) -> Result<()> {
    require(count <= 10000 && (1..=2_147_483_648).contains(&n))?;
    *total += n;
    require(*total <= 8_589_934_592)
}
pub(super) fn write(out: &Path, items: &[MaterialRecord]) -> Result<()> {
    require(!items.is_empty() && items.len() <= 10000)?;
    let file = fs::File::create_new(out)?;
    let result = (|| {
        let mut w = BufWriter::new(file);
        w.write_all(MAGIC)?;
        let mut total = 0;
        let mut metadata_bytes = 0usize;
        for m in items {
            if m.study_draft.encode_utf16().count() > 20_000 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "学习稿超过两万字，请缩短后迁移",
                ));
            }
            check_key(&m.key)?;
            let mut paths = vec![];
            let mut parts = vec![];
            for (kind, p) in assets(m) {
                let path = Path::new(&p);
                let n = path.metadata()?.len();
                check_limits(items.len(), n, &mut total)?;
                let ext = if matches!(kind, "cover" | "thumb" | "avatar") {
                    "jpg".into()
                } else {
                    path.extension()
                        .unwrap_or_default()
                        .to_string_lossy()
                        .to_ascii_lowercase()
                };
                require(ext_ok(&ext))?;
                parts.push(json!({"kind":kind,"ext":ext,"size":n}));
                paths.push((p, n));
            }
            let row = serde_json::to_vec(
                &json!({"key":m.key,"fields":safe_meta(&m.site_code,&m.fields),
                "draft":m.study_draft,"star":m.favorite,"parts":parts}),
            )?;
            metadata_bytes += row.len();
            require(row.len() <= 1048576 && metadata_bytes <= 33554432 && paths.len() <= 256)?;
            w.write_all(&(row.len() as u32).to_be_bytes())?;
            w.write_all(&row)?;
            for (p, n) in paths {
                let sum = transfer(&mut fs::File::open(p)?, &mut w, n)?;
                w.write_all(&sum)?;
            }
        }
        w.write_all(&0u32.to_be_bytes())?;
        w.flush()?;
        w.get_ref().sync_all()
    })();
    if result.is_err() {
        let _ = fs::remove_file(out);
    }
    result
}
pub(super) struct Incoming {
    pub rows: Vec<MaterialRecord>,
    pub files: Vec<PathBuf>,
}
impl Drop for Incoming {
    fn drop(&mut self) {
        for f in &self.files {
            let _ = fs::remove_file(f);
        }
    }
}
pub(super) fn read(path: &Path, root: &Path, existing: &BTreeSet<String>) -> Result<Incoming> {
    fs::create_dir_all(root)?;
    let mut input = BufReader::new(fs::File::open(path)?);
    let mut magic = [0; 6];
    input.read_exact(&mut magic)?;
    require(magic == MAGIC)?;
    let mut out = Incoming {
        rows: vec![],
        files: vec![],
    };
    let mut total = 0;
    let mut bytes = 0;
    let mut seen = BTreeSet::new();
    loop {
        let mut len = [0; 4];
        input.read_exact(&mut len)?;
        let n = u32::from_be_bytes(len) as usize;
        if n == 0 {
            break;
        }
        bytes += n;
        require(n <= 1048576 && bytes <= 33554432 && seen.len() < 10000)?;
        let mut buf = vec![0; n];
        input.read_exact(&mut buf)?;
        let data: Value = serde_json::from_slice(&buf)?;
        let key = data["key"].as_str().unwrap_or_default();
        let site = check_key(key)?;
        require(seen.insert(key.to_string()))?;
        let skip = existing.contains(key);
        let mut fields = safe_meta(site, &serde_json::from_value(data["fields"].clone())?);
        fields.insert("id".into(), key[site.len() + 1..].to_string());
        let draft = data["draft"].as_str().unwrap_or("");
        require(draft.encode_utf16().count() <= 20000)?;
        let mut originals = vec![];
        let mut sizes = vec![];
        let parts = data["parts"]
            .as_array()
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "缺少文件表"))?;
        require(parts.len() <= 256)?;
        for part in parts {
            let kind = part["kind"].as_str().unwrap_or("");
            let ext = part["ext"].as_str().unwrap_or("");
            let n = part["size"].as_u64().unwrap_or_default();
            require(
                ext_ok(ext) && matches!(kind, "media" | "audio" | "cover" | "thumb" | "avatar"),
            )?;
            check_limits(seen.len(), n, &mut total)?;
            let sum = if skip {
                transfer(&mut input, &mut io::sink(), n)?
            } else {
                let f = root.join(format!("{}.{ext}", short_id("asset")));
                let mut file = fs::File::create_new(&f)?;
                out.files.push(f.clone());
                let hash = transfer(&mut input, &mut file, n)?;
                file.sync_all()?;
                let name = f.to_string_lossy().into_owned();
                if kind == "media" {
                    originals.push(name);
                    sizes.push(n);
                } else {
                    require(fields.insert(format!("{kind}Path"), name).is_none())?;
                }
                hash
            };
            let mut expected = [0; 32];
            input.read_exact(&mut expected)?;
            require(sum == expected)?;
        }
        if skip {
            continue;
        }
        if !sizes.is_empty() {
            fields.insert("bytes".into(), sizes.iter().sum::<u64>().to_string());
            fields.insert(
                "albumSizes".into(),
                sizes
                    .iter()
                    .map(u64::to_string)
                    .collect::<Vec<_>>()
                    .join(","),
            );
        }
        fields.insert("offline".into(), "1".into());
        let mut iter = originals.into_iter();
        out.rows.push(MaterialRecord {
            key: key.into(),
            site_code: site.into(),
            local_path: iter.next().unwrap_or_default(),
            album_tail: iter.collect(),
            favorite: data["star"].as_bool().unwrap_or(false),
            study_draft: draft.into(),
            fields,
            updated_at: now_ms(),
        });
    }
    require(input.read(&mut [0; 1])? == 0 && !seen.is_empty())?;
    Ok(out)
}

#[test]
fn exported_xhs_fields_never_carry_fetch_credentials() {
    let fields = BTreeMap::from([
        (
            "url".into(),
            "https://www.xiaohongshu.com/explore/0123456789abcdef?xsec_token=secret#frag".into(),
        ),
        (
            "profile".into(),
            "https://www.xiaohongshu.com/user/profile/xyz?xsec_token=secret".into(),
        ),
    ]);
    let clean = safe_meta("XHS", &fields);
    assert_eq!(clean.len(), 2);
    assert!(
        clean
            .values()
            .all(|s| !s.contains(['?', '#']) && !s.contains("secret"))
    );
}
