// SPDX-License-Identifier: AGPL-3.0-or-later
use super::pair::Snapshot;
use super::*;
use std::io::{Read, Seek, SeekFrom, Write};
use std::time::Duration;

pub(super) const CHUNK: u64 = 4 << 20;
pub(super) struct Client<'a> {
    url: String,
    authorization: String,
    agent: ureq::Agent,
    network_allowed: &'a dyn Fn() -> bool,
}

impl<'a> Client<'a> {
    pub fn new(url: &str, token: &str) -> Result<Self> {
        let url = url.trim().trim_end_matches('/');
        let authority = url.strip_prefix("https://");
        #[cfg(test)]
        let authority = authority.or_else(|| {
            url.strip_prefix("http://")
                .filter(|host| host.starts_with("127.0.0.1:"))
        });
        let authority = authority.ok_or("请输入 HTTPS 服务地址")?;
        if authority.is_empty()
            || !authority
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b".-:".contains(&c))
        {
            return Err("请输入 HTTPS 域名，可带端口，不含路径".into());
        }
        let token = token.trim();
        if !hex(token, 64) {
            return Err("请输入服务端签发的 64 位设备码".into());
        }
        Ok(Self {
            network_allowed: &|| true,
            url: format!("{url}/cloud/v1/projects"),
            authorization: format!("Bearer {token}"),
            agent: ureq::AgentBuilder::new()
                .redirects(0)
                .timeout(Duration::from_secs(90))
                .build(),
        })
    }
    pub fn guard(mut self, allowed: &'a dyn Fn() -> bool) -> Self {
        self.network_allowed = allowed;
        self
    }
    fn request(&self, method: &str, path: &str) -> Result<ureq::Request> {
        if !(self.network_allowed)() {
            return Err("网络已变化，同步暂停。请连接 Wi-Fi 或允许计费网络后重试".into());
        }
        Ok(self
            .agent
            .request(method, &format!("{}{path}", self.url))
            .set("Authorization", &self.authorization)
            .set("Accept-Encoding", "identity"))
    }
    fn check(
        response: std::result::Result<ureq::Response, ureq::Error>,
        expected: u16,
    ) -> Result<ureq::Response> {
        let code = match response {
            Ok(r) if r.status() == expected => return Ok(r),
            Ok(r) | Err(ureq::Error::Status(_, r)) => r.status(),
            Err(_) => return Err("连接失败，请检查网络和 HTTPS 证书，稍后重试".into()),
        };
        Err(match code {
            401 | 403 => "设备码无效或权限已撤销",
            409 => "云端版本或上传进度有变化，请重新同步。本机稿已保留",
            410 | 416 => "传输已过期，请重新同步",
            413 => "工程超过服务器限制",
            422 => "素材内容发生变化，请重试",
            507 => "云端空间不足",
            _ => "同步服务未完成请求，请检查服务或重试",
        }
        .into())
    }
    fn json(response: std::result::Result<ureq::Response, ureq::Error>) -> Result<Value> {
        let mut data = Vec::new();
        Self::check(response, 200)?
            .into_reader()
            .take(LIMIT + 1)
            .read_to_end(&mut data)
            .map_err(io)?;
        parse(&data)
    }
    pub fn get(&self, path: &str) -> Result<Value> {
        Self::json(self.request("GET", path)?.call())
    }
    pub fn post(&self, path: &str, value: &Value) -> Result<Value> {
        let bytes = value.to_string();
        if bytes.len() as u64 > LIMIT {
            return Err("工程描述超过 7 MiB".into());
        }
        Self::json(
            self.request("POST", path)?
                .set("Content-Type", "application/json")
                .send_bytes(bytes.as_bytes()),
        )
    }
    pub fn publish(&self, b: &Binding, s: &Snapshot, base_tag: &str) -> Result<(u64, String)> {
        let prefix = format!("/{}", b.id);
        let req = digest(format!("{}:{}:{}:{}", b.id, b.rev, base_tag, s.hash).as_bytes());
        let commit =
            json!({"base":b.rev,"baseTag":base_tag,"requestId":&req[..32],"project":s.payload});
        if commit.to_string().len() as u64 > LIMIT {
            return Err("工程描述超过 7 MiB".into());
        }
        let plan = self.post(
            &format!("{prefix}/prepare"),
            &json!({"base":b.rev,"baseTag":base_tag,"assets":s.payload["assets"],
                "projectBytes":s.payload.to_string().len()}),
        )?;
        if plan["chunkBytes"] != CHUNK {
            return Err(BAD.into());
        }
        for row in plan["missing"].as_array().ok_or(BAD)? {
            let sha = string(&row["sha256"])?;
            let (path, len) = s.files.get(sha).ok_or(BAD)?;
            let mut f = fs::File::open(path).map_err(io)?;
            let mut pos = row["offset"]
                .as_u64()
                .filter(|p| p < len && p % CHUNK == 0)
                .ok_or(BAD)?;
            f.seek(SeekFrom::Start(pos)).map_err(io)?;
            while pos < *len {
                let mut buf = vec![0; CHUNK.min(*len - pos) as usize];
                f.read_exact(&mut buf).map_err(io)?;
                let checksum = digest(&buf);
                if s.chunks
                    .get(sha)
                    .and_then(|v| v.get((pos / CHUNK) as usize))
                    != Some(&checksum)
                {
                    return Err("素材在上传期间发生变化，请重新同步".into());
                }
                let reply = Self::json(
                    self.request("PUT", &format!("{prefix}/uploads/{sha}"))?
                        .set("Upload-Offset", &pos.to_string())
                        .set("Chunk-Sha256", &checksum)
                        .set("Content-Type", "application/octet-stream")
                        .send_bytes(&buf),
                )?;
                pos += buf.len() as u64;
                if reply["offset"] != pos {
                    return Err(BAD.into());
                }
            }
        }
        let result = self.post(&format!("{prefix}/commits"), &commit)?;
        let rev = result["revision"]
            .as_u64()
            .filter(|r| Some(*r) == b.rev.checked_add(1))
            .ok_or(BAD)?;
        Ok((
            rev,
            result["revisionTag"]
                .as_str()
                .unwrap_or_default()
                .to_owned(),
        ))
    }
    pub fn fetch(&self, dir: &Path, id: &str, rev: u64, row: &Value) -> Result<PathBuf> {
        let hash = string(&row["sha256"])?;
        let ext = string(&row["ext"])?;
        let size = row["bytes"].as_u64().ok_or(BAD)?;
        if !hex(hash, 64) {
            return Err(BAD.into());
        }
        check_file(ext, size)?;
        // An existing project may still use a locally edited copy. Never
        // replace its bytes when restoring the original from the relay.
        let mut dest = dir.join(format!("{hash}.{ext}"));
        let mut suffix = 0u32;
        while fs::symlink_metadata(&dest).is_ok() {
            if !plain(&dest) {
                return Err(BAD.into());
            }
            if fs::metadata(&dest).map_err(io)?.len() == size && file_hash(&dest)? == hash {
                return Ok(dest);
            }
            suffix += 1;
            dest = dir.join(format!("{hash}-{suffix}.{ext}"));
        }
        let part = dir.join(format!("{hash}.part"));
        if fs::symlink_metadata(&part).is_ok() && !plain(&part) {
            return Err(BAD.into());
        }
        let (mut f, mut pos) = resume(&part, size)?;
        while pos < size {
            let end = (pos + CHUNK).min(size) - 1;
            let etag = format!("\"{hash}\"");
            let r = Self::check(
                self.request("GET", &format!("/{id}/versions/{rev}/files/{hash}"))?
                    .set("Range", &format!("bytes={pos}-{end}"))
                    .set("If-Range", &etag)
                    .call(),
                206,
            )?;
            if r.header("ETag") != Some(etag.as_str())
                || r.header("Content-Range") != Some(format!("bytes {pos}-{end}/{size}").as_str())
            {
                return Err(BAD.into());
            }
            let mut buf = Vec::new();
            r.into_reader()
                .take(end - pos + 2)
                .read_to_end(&mut buf)
                .map_err(io)?;
            if buf.len() as u64 != end + 1 - pos {
                return Err("下载中断，可重新同步".into());
            }
            f.write_all(&buf).and_then(|_| f.sync_data()).map_err(io)?;
            pos = end + 1;
        }
        drop(f);
        if file_hash(&part)? != hash {
            fs::remove_file(part).map_err(io)?;
            return Err("素材校验失败，请重试".into());
        }
        if concat_media::probe(&part).is_err() {
            fs::remove_file(part).map_err(io)?;
            return Err("素材无法识别".into());
        }
        fs::rename(part, &dest).map_err(io)?;
        Ok(dest)
    }
}

pub(super) fn resume(part: &Path, size: u64) -> Result<(fs::File, u64)> {
    // Append-only handles lack permission to truncate a torn tail on Windows.
    let mut f = fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(false)
        .open(part)
        .map_err(io)?;
    let mut pos = f.metadata().map_err(io)?.len();
    if pos > size || (pos < size && pos % CHUNK != 0) {
        pos = if pos > size { 0 } else { pos - pos % CHUNK };
        f.set_len(pos).map_err(io)?;
    }
    f.seek(SeekFrom::Start(pos)).map_err(io)?;
    Ok((f, pos))
}
