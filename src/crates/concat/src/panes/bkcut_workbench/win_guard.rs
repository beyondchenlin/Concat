// SPDX-License-Identifier: AGPL-3.0-or-later
//! Windows resources shared by the workbench's local-only helpers.
use std::{
    fs, io,
    mem::{size_of, zeroed},
    os::windows::ffi::OsStrExt,
    path::Path,
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::*,
    Security::{Authorization::*, WinTrust::*, *},
    Storage::FileSystem::CreateDirectoryW,
    System::{Diagnostics::ToolHelp::*, JobObjects::*, Memory::LocalFree, Threading::*},
};

pub(super) fn wide(path: &Path) -> Vec<u16> {
    path.as_os_str().encode_wide().chain([0]).collect()
}
pub(super) struct Handle(pub HANDLE);
impl Drop for Handle {
    fn drop(&mut self) {
        unsafe {
            CloseHandle(self.0);
        }
    }
}
fn handle(h: HANDLE) -> io::Result<Handle> {
    if h == 0 || h == INVALID_HANDLE_VALUE {
        Err(io::Error::last_os_error())
    } else {
        Ok(Handle(h))
    }
}
fn ok(value: i32) -> io::Result<()> {
    if value == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}
struct Local(isize);
impl Drop for Local {
    fn drop(&mut self) {
        unsafe {
            LocalFree(self.0);
        }
    }
}
pub(super) struct Private(Local);
impl Private {
    pub fn new() -> io::Result<Self> {
        // SAFETY: all token buffers live through SID conversion, and the resulting
        // independent self-relative descriptor lives as long as the Private guard.
        unsafe {
            let mut token = 0;
            ok(OpenProcessToken(
                GetCurrentProcess(),
                TOKEN_QUERY,
                &mut token,
            ))?;
            let token = handle(token)?;
            let mut needed = 0;
            GetTokenInformation(token.0, TokenUser, null_mut(), 0, &mut needed);
            if needed == 0 || needed > 65536 {
                return Err(io::Error::last_os_error());
            }
            let mut data = vec![0usize; (needed as usize).div_ceil(size_of::<usize>())];
            ok(GetTokenInformation(
                token.0,
                TokenUser,
                data.as_mut_ptr().cast(),
                needed,
                &mut needed,
            ))?;
            let user = &*data.as_ptr().cast::<TOKEN_USER>();
            let mut sid = null_mut();
            ok(ConvertSidToStringSidW(user.User.Sid, &mut sid))?;
            let _sid = Local(sid as isize);
            let sid = windows::core::PCWSTR(sid)
                .to_string()
                .map_err(io::Error::other)?;
            let sddl = wide(Path::new(&format!("D:P(A;OICI;GA;;;{sid})")));
            let mut descriptor = null_mut();
            ok(ConvertStringSecurityDescriptorToSecurityDescriptorW(
                sddl.as_ptr(),
                1,
                &mut descriptor,
                null_mut(),
            ))?;
            Ok(Self(Local(descriptor as isize)))
        }
    }
    pub fn attributes(&self) -> SECURITY_ATTRIBUTES {
        SECURITY_ATTRIBUTES {
            nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: self.0.0 as _,
            bInheritHandle: 0,
        }
    }
    pub fn file(&self, path: &Path) -> io::Result<fs::File> {
        use std::os::windows::io::FromRawHandle;
        use windows_sys::Win32::Storage::FileSystem::{
            CREATE_NEW, CreateFileW, FILE_ATTRIBUTE_NORMAL,
        };
        // Independently protect the file when a previous run left its directory behind.
        unsafe {
            let h = CreateFileW(
                wide(path).as_ptr(),
                GENERIC_WRITE,
                0,
                &self.attributes(),
                CREATE_NEW,
                FILE_ATTRIBUTE_NORMAL,
                0,
            );
            if h == INVALID_HANDLE_VALUE {
                return Err(io::Error::last_os_error());
            }
            Ok(fs::File::from_raw_handle(h as _))
        }
    }
    pub fn create(&self, path: &Path) -> io::Result<()> {
        unsafe { ok(CreateDirectoryW(wide(path).as_ptr(), &self.attributes())) }
    }
}
pub(super) fn trusted(path: &Path) -> bool {
    // The archive pin binds the publisher and contents. Also require Windows
    // to validate the PE's Authenticode chain without interactive UI.
    let name = wide(path);
    unsafe {
        let mut file = WINTRUST_FILE_INFO {
            cbStruct: size_of::<WINTRUST_FILE_INFO>() as u32,
            pcwszFilePath: name.as_ptr(),
            hFile: 0,
            pgKnownSubject: null_mut(),
        };
        let mut data: WINTRUST_DATA = zeroed();
        data.cbStruct = size_of::<WINTRUST_DATA>() as u32;
        data.dwUIChoice = WTD_UI_NONE;
        data.dwUnionChoice = WTD_CHOICE_FILE;
        data.Anonymous.pFile = &mut file;
        data.dwProvFlags = WTD_CACHE_ONLY_URL_RETRIEVAL;
        data.dwStateAction = WTD_STATEACTION_VERIFY;
        let mut action = WINTRUST_ACTION_GENERIC_VERIFY_V2;
        let ptr = std::ptr::addr_of_mut!(data).cast();
        let code = WinVerifyTrust(-1, &mut action, ptr);
        data.dwStateAction = WTD_STATEACTION_CLOSE;
        let _ = WinVerifyTrust(-1, &mut action, std::ptr::addr_of_mut!(data).cast());
        code == 0
    }
}
pub(super) fn plain(path: &Path) -> bool {
    use std::os::windows::fs::MetadataExt;
    path.ancestors()
        .all(|p| fs::symlink_metadata(p).is_ok_and(|m| m.file_attributes() & 0x400 == 0))
}
pub(super) struct Job(Handle);
impl Job {
    pub fn new() -> io::Result<Self> {
        unsafe {
            let job = handle(CreateJobObjectW(null(), null()))?;
            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = zeroed();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            ok(SetInformationJobObject(
                job.0,
                JobObjectExtendedLimitInformation,
                std::ptr::addr_of!(info).cast(),
                size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            ))?;
            Ok(Self(job))
        }
    }
    pub fn start(&self, cmd: &mut std::process::Command) -> io::Result<std::process::Child> {
        use std::os::windows::{io::AsRawHandle, process::CommandExt};
        let mut child = cmd
            .creation_flags(CREATE_SUSPENDED | CREATE_NO_WINDOW)
            .spawn()?;
        // No user code can run or create descendants before assignment.
        let start = (|| unsafe {
            ok(AssignProcessToJobObject(
                self.0.0,
                child.as_raw_handle() as isize,
            ))?;
            let snap = handle(CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0))?;
            let mut thread: THREADENTRY32 = zeroed();
            thread.dwSize = size_of::<THREADENTRY32>() as u32;
            ok(Thread32First(snap.0, &mut thread))?;
            loop {
                if thread.th32OwnerProcessID == child.id() {
                    let thread = handle(OpenThread(THREAD_SUSPEND_RESUME, 0, thread.th32ThreadID))?;
                    if ResumeThread(thread.0) == u32::MAX {
                        return Err(io::Error::last_os_error());
                    }
                    return Ok(());
                }
                ok(Thread32Next(snap.0, &mut thread))?;
            }
        })();
        if let Err(e) = start {
            let _ = child.kill();
            let _ = child.wait();
            return Err(e);
        }
        Ok(child)
    }
    pub fn finish(&self) -> io::Result<()> {
        unsafe {
            ok(TerminateJobObject(self.0.0, 1))?;
            let start = std::time::Instant::now();
            loop {
                let mut info: JOBOBJECT_BASIC_ACCOUNTING_INFORMATION = zeroed();
                ok(QueryInformationJobObject(
                    self.0.0,
                    JobObjectBasicAccountingInformation,
                    std::ptr::addr_of_mut!(info).cast(),
                    size_of::<JOBOBJECT_BASIC_ACCOUNTING_INFORMATION>() as u32,
                    null_mut(),
                ))?;
                if info.ActiveProcesses == 0 {
                    return Ok(());
                }
                if start.elapsed().as_secs() >= 5 {
                    return Err(io::Error::other("Job shutdown timeout"));
                }
                std::thread::sleep(std::time::Duration::from_millis(10));
            }
        }
    }
}
#[test]
fn job_close_kills_suspended_then_started_child() {
    let job = Job::new().unwrap();
    let mut cmd = std::process::Command::new(std::env::current_exe().unwrap());
    cmd.args([
        "--ignored",
        "--exact",
        "panes::bkcut_workbench::win_guard::job_sleeper",
    ])
    .env("BKCUT_TEST_SLEEP", "1");
    let mut child = job.start(&mut cmd).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(150));
    assert!(child.try_wait().unwrap().is_none());
    let started = std::time::Instant::now();
    drop(job);
    child.wait().unwrap();
    assert!(started.elapsed() < std::time::Duration::from_secs(2));
}
#[test]
#[ignore = "Job Object test child only"]
fn job_sleeper() {
    if std::env::var_os("BKCUT_TEST_SLEEP").is_some() {
        std::thread::sleep(std::time::Duration::from_secs(30))
    }
}
