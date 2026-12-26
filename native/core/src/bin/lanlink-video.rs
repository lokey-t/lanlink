//! FFmpeg inherits the parent's compressed stdin. Only a pid and slot indices
//! cross stdout. Each decoder generation has a new, local pair of slots.
#[cfg(not(windows))]
fn main() {}

#[cfg(windows)]
fn main() -> std::io::Result<()> {
    use std::{
        env,
        fs::File,
        io::{self, Read, Write},
        mem,
        os::windows::{
            io::{FromRawHandle, OwnedHandle},
            process::CommandExt,
        },
        process::{Command, Stdio},
        ptr,
    };
    use windows_sys::Win32::System::{JobObjects::*, Memory::*, Pipes::CreatePipe, Threading::*};
    let mut args = env::args().skip(1);
    let id = args.next().unwrap_or_default();
    if id == "--direct" {
        let id = args.next().unwrap_or_default();
        let w = args.next().and_then(|s|s.parse::<u32>().ok()).unwrap_or(0);
        let h = args.next().and_then(|s|s.parse::<u32>().ok()).unwrap_or(0);
        if id.len()!=32 || !id.bytes().all(|b|b.is_ascii_hexdigit()) ||
            !(2..=4096).contains(&w) || !(2..=4096).contains(&h) || w*h>8388608 {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        extern "C" { fn ll_direct(id:*const i8,w:u32,h:u32)->i32; }
        let name=std::ffi::CString::new(id).unwrap();
        let code=unsafe { ll_direct(name.as_ptr(),w,h) };
        return if code==0 { Ok(()) } else { Err(io::Error::other(format!("DXVA failure {code}"))) };
    }
    let n = args
        .next()
        .and_then(|s| s.parse::<usize>().ok())
        .unwrap_or(0);
    let exe = args.next().unwrap_or_default();
    if id.len() != 32
        || !id.bytes().all(|b| b.is_ascii_hexdigit())
        || !(4..=33554432).contains(&n)
        || n % 4 != 0
        || !std::path::Path::new(&exe).is_absolute()
    {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let name = |suffix: &str| {
        format!("Local\\LanLinkDecode-{id}{suffix}\0")
            .encode_utf16()
            .collect::<Vec<_>>()
    };
    let null = ptr::null_mut();
    // Handles are private to this short-lived process, except for the pipe
    // passed explicitly to FFmpeg. A forced shutdown must reap FFmpeg too.
    unsafe {
        let job = CreateJobObjectW(null, ptr::null());
        let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = mem::zeroed();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        if job.is_null()
            || SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                &info as *const _ as _,
                mem::size_of_val(&info) as u32,
            ) == 0
            || AssignProcessToJobObject(job, GetCurrentProcess()) == 0
        {
            return Err(io::Error::last_os_error());
        }
        let mapping = OpenFileMappingW(FILE_MAP_WRITE, 0, name("").as_ptr());
        if mapping.is_null() {
            return Err(io::Error::last_os_error());
        }
        let base = MapViewOfFile(mapping, FILE_MAP_WRITE, 0, 0, n * 2)
            .Value
            .cast::<u8>();
        let slots = ["-0", "-1"].map(|s| OpenSemaphoreW(0x100000, 0, name(s).as_ptr()));
        if base.is_null() || slots.iter().any(|h| h.is_null()) {
            return Err(io::Error::last_os_error());
        }
        let (mut r, mut w) = (ptr::null_mut(), ptr::null_mut());
        if CreatePipe(&mut r, &mut w, null, 1024 * 1024) == 0 {
            return Err(io::Error::last_os_error());
        }
        let mut reader = File::from_raw_handle(r);
        let writer = OwnedHandle::from_raw_handle(w);
        let mut child = Command::new(exe)
            .args(args)
            .creation_flags(CREATE_NO_WINDOW)
            .stdin(Stdio::inherit())
            .stdout(Stdio::from(writer))
            .spawn()?;
        let mut out = io::stdout().lock();
        out.write_all(&child.id().to_le_bytes())?;
        out.flush()?;
        for index in (0..2usize).cycle() {
            // Only the current reader releases the slot, after replacing it.
            if WaitForSingleObject(slots[index], 10000) != 0 {
                return Err(io::ErrorKind::TimedOut.into());
            }
            let data = std::slice::from_raw_parts_mut(base.add(index * n), n);
            if let Err(e) = reader.read_exact(data) {
                if e.kind() == io::ErrorKind::UnexpectedEof {
                    break;
                }
                return Err(e);
            }
            out.write_all(&[index as u8])?;
            out.flush()?;
        }
        if !child.wait()?.success() {
            return Err(io::Error::other("decoder exited"));
        }
    }
    Ok(())
}
