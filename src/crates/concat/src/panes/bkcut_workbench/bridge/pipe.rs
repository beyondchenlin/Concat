// SPDX-License-Identifier: AGPL-3.0-or-later
use super::super::win_guard::{Private, wide};
use super::*;
use std::{
    io::{BufRead, BufReader},
    os::windows::io::{AsRawHandle, FromRawHandle},
};
use windows_sys::Win32::{Foundation::*, Storage::FileSystem::*, System::Pipes::*};
pub(super) fn create(name: &str) -> io::Result<fs::File> {
    let path = wide(Path::new(&format!(r"\\.\pipe\{name}")));
    let acl = Private::new()?;
    // SAFETY: path and descriptor outlive creation. File owns the returned handle.
    unsafe {
        let handle = CreateNamedPipeW(
            path.as_ptr(),
            PIPE_ACCESS_DUPLEX | FILE_FLAG_FIRST_PIPE_INSTANCE,
            PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT | PIPE_REJECT_REMOTE_CLIENTS,
            1,
            65536,
            65536,
            0,
            &acl.attributes(),
        );
        if handle == INVALID_HANDLE_VALUE {
            return Err(io::Error::last_os_error());
        }
        Ok(fs::File::from_raw_handle(handle as _))
    }
}
type Work = (String, Value, mpsc::SyncSender<Reply>);

fn serve(
    mut file: &fs::File,
    b: &Bridge,
    secret: &str,
    jobs: &mpsc::SyncSender<Work>,
) -> io::Result<()> {
    // Results are connection-local. The worker never owns a pipe handle and
    // cannot reply into the next authenticated connection after EOF.
    let mut pending = BTreeMap::<String, (Instant, mpsc::Receiver<Reply>)>::new();
    let mut reader = BufReader::new(file);
    loop {
        let mut line = vec![];
        if reader
            .by_ref()
            .take(FRAME + 1)
            .read_until(b'\n', &mut line)?
            == 0
            || line.len() > FRAME as usize
            || !line.ends_with(b"\n")
        {
            return Ok(());
        }
        let v: Value = serde_json::from_slice(&line)?;
        if v["token"].as_str() != Some(secret) {
            return Ok(());
        }
        let cmd = v["cmd"].as_str().unwrap_or("");
        let args = &v["args"];
        pending.retain(|_, (start, _)| start.elapsed() < Duration::from_secs(190));
        let response = match cmd {
            "sync.status" | "sync.lease_acquire" | "sync.lease_renew" | "sync.lease_release"
            | "sync.close" => Some(b.request(cmd, args)),
            "bridge.poll" => {
                let id = args["ticket"].as_str().unwrap_or("");
                match pending.get(id).map(|(_, rx)| rx.try_recv()) {
                    Some(Err(mpsc::TryRecvError::Empty)) => None,
                    other => {
                        pending.remove(id);
                        Some(other.and_then(Result::ok).unwrap_or(Err("busy")))
                    }
                }
            }
            _ => {
                let id = v["reqId"].as_str().unwrap_or("");
                let (tx, rx) = mpsc::sync_channel(1);
                if id.is_empty()
                    || id.len() > 64
                    || pending.len() >= 8
                    || pending.contains_key(id)
                    || jobs.try_send((cmd.into(), args.clone(), tx)).is_err()
                {
                    Some(Err("busy"))
                } else {
                    pending.insert(id.into(), (Instant::now(), rx));
                    None
                }
            }
        };
        let reply = match response {
            Some(Ok(data)) => json!({"reqId":v["reqId"],"data":data}),
            Some(Err(code)) => json!({"reqId":v["reqId"],"error":code}),
            None => json!({"reqId":v["reqId"],"pending":true}),
        };
        let mut bytes = serde_json::to_vec(&reply)?;
        bytes.push(b'\n');
        if bytes.len() > FRAME as usize {
            return Ok(());
        }
        file.write_all(&bytes)?;
    }
}
pub(super) fn listen(file: fs::File, b: Arc<Bridge>, token: &str) {
    let (jobs, next) = mpsc::sync_channel::<Work>(4);
    let worker = b.clone();
    std::thread::spawn(move || {
        while let Ok((cmd, args, reply)) = next.recv() {
            let _ = reply.send(worker.request(&cmd, &args));
        }
    });
    let h = file.as_raw_handle() as isize;
    loop {
        // SAFETY: this thread exclusively owns the one synchronous server instance.
        unsafe {
            if ConnectNamedPipe(h, std::ptr::null_mut()) == 0
                && GetLastError() != ERROR_PIPE_CONNECTED
            {
                return;
            }
        }
        let _ = serve(&file, &b, token, &jobs);
        if let Ok(mut l) = b.leases.0.lock() {
            l.clear()
        }
        unsafe {
            DisconnectNamedPipe(h);
        }
    }
}
