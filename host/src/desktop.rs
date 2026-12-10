//! Desktop and process helpers. When running as SYSTEM, UAC prompts on the secure desktop and the lock screen
//! open on a separate desktop ("Winlogon"); capturing and sending input there requires switching to it.

use std::cell::Cell;
use std::fs::File;
use std::os::windows::io::FromRawHandle;
use std::ptr::{null, null_mut};

use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::Security::SECURITY_ATTRIBUTES;
use windows_sys::Win32::System::Pipes::CreatePipe;
use windows_sys::Win32::System::StationsAndDesktops::*;
use windows_sys::Win32::System::Threading::*;

const MAXIMUM_ALLOWED: u32 = 0x0200_0000;

fn desktop_name(h: HDESK) -> Option<String> {
    let mut buf = [0u16; 128];
    let mut n = 0u32;
    let ok = unsafe { GetUserObjectInformationW(h as HANDLE, UOI_NAME, buf.as_mut_ptr().cast(), 256, &mut n) };
    if ok == 0 {
        return None;
    }
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    Some(String::from_utf16_lossy(&buf[..end]))
}

/// Name of the desktop that currently receives keyboard and mouse input ("Default", "Winlogon"...).
/// Without SYSTEM rights Winlogon cannot be opened; then this returns None.
pub fn input_desktop_name() -> Option<String> {
    unsafe {
        let h = OpenInputDesktop(0, 0, DESKTOP_READOBJECTS);
        if h.is_null() {
            return None;
        }
        let name = desktop_name(h);
        CloseDesktop(h);
        name
    }
}

thread_local! {
    static ATTACHED: Cell<HDESK> = const { Cell::new(null_mut()) };
}

/// Attaches the calling thread to the input desktop, so SendInput also reaches UAC prompts and the
/// lock screen. Does nothing if the desktop has not changed.
pub fn sync_thread_desktop() {
    unsafe {
        let new = OpenInputDesktop(0, 0, MAXIMUM_ALLOWED);
        if new.is_null() {
            return;
        }
        let old = ATTACHED.with(|a| a.get());
        if !old.is_null() && desktop_name(old) == desktop_name(new) {
            CloseDesktop(new);
            return;
        }
        if SetThreadDesktop(new) != 0 {
            if !old.is_null() {
                CloseDesktop(old);
            }
            ATTACHED.with(|a| a.set(new));
        } else {
            CloseDesktop(new);
        }
    }
}

/// Quotes arguments by the Windows command-line rules (only those containing spaces or quotes).
fn command_line(args: &[String]) -> Vec<u16> {
    let mut s = String::new();
    for a in args {
        if !s.is_empty() {
            s.push(' ');
        }
        if a.is_empty() || a.contains([' ', '\t', '"']) {
            s.push('"');
            s.push_str(&a.replace('"', "\\\""));
            s.push('"');
        } else {
            s.push_str(a);
        }
    }
    s.encode_utf16().chain(Some(0)).collect()
}

pub struct Process {
    h: HANDLE,
}

// A process handle can be moved between threads.
unsafe impl Send for Process {}

impl Process {
    pub fn kill(&mut self) {
        unsafe {
            TerminateProcess(self.h, 1);
            WaitForSingleObject(self.h, 5000);
        }
    }

    pub fn is_running(&self) -> bool {
        unsafe { WaitForSingleObject(self.h, 0) == WAIT_TIMEOUT }
    }
}

impl Drop for Process {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.h) };
    }
}

pub enum Output {
    /// Standard output goes to a pipe; its read end is returned.
    Pipe,
    /// Standard output and error go to this (inheritable) file.
    File(HANDLE),
    /// The agent's own standard error is inherited.
    Inherit,
}

/// Starts a process on the given desktop (such as "winsta0\\Default"). With `token`, it runs with that
/// user token (for example a SYSTEM token moved to another session).
pub fn spawn(args: &[String], desktop: &str, output: Output, token: Option<HANDLE>) -> std::io::Result<(Process, Option<File>)> {
    unsafe {
        let mut read: HANDLE = null_mut();
        let mut write: HANDLE = null_mut();
        let stderr = || windows_sys::Win32::System::Console::GetStdHandle(windows_sys::Win32::System::Console::STD_ERROR_HANDLE);
        let (out, err) = match output {
            Output::Pipe => {
                let sa = SECURITY_ATTRIBUTES {
                    nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
                    lpSecurityDescriptor: null_mut(),
                    bInheritHandle: 1,
                };
                if CreatePipe(&mut read, &mut write, &sa, 1 << 20) == 0 {
                    return Err(std::io::Error::last_os_error());
                }
                SetHandleInformation(read, HANDLE_FLAG_INHERIT, 0);
                (write, stderr())
            }
            Output::File(f) => (f, f),
            Output::Inherit => (stderr(), stderr()),
        };
        let mut desktop_w: Vec<u16> = desktop.encode_utf16().chain(Some(0)).collect();
        let mut si: STARTUPINFOW = std::mem::zeroed();
        si.cb = size_of::<STARTUPINFOW>() as u32;
        si.lpDesktop = desktop_w.as_mut_ptr();
        si.dwFlags = STARTF_USESTDHANDLES;
        si.hStdInput = null_mut();
        si.hStdOutput = out;
        si.hStdError = err;
        let mut pi: PROCESS_INFORMATION = std::mem::zeroed();
        let mut cmd = command_line(args);
        let flags = CREATE_NO_WINDOW;
        let ok = match token {
            Some(t) => CreateProcessAsUserW(t, null(), cmd.as_mut_ptr(), null(), null(), 1, flags, null(), null(), &si, &mut pi),
            None => CreateProcessW(null(), cmd.as_mut_ptr(), null(), null(), 1, flags, null(), null(), &si, &mut pi),
        };
        let error = std::io::Error::last_os_error();
        if !write.is_null() {
            CloseHandle(write);
        }
        if ok == 0 {
            if !read.is_null() {
                CloseHandle(read);
            }
            return Err(error);
        }
        CloseHandle(pi.hThread);
        let file = if read.is_null() { None } else { Some(File::from_raw_handle(read)) };
        Ok((Process { h: pi.hProcess }, file))
    }
}

/// Monitors attached to the desktop (x, y, width, height), in Windows order (DISPLAY1, DISPLAY2...).
/// ddagrab's output_idx follows the same order.
pub fn monitors() -> Vec<(i32, i32, i32, i32)> {
    use windows_sys::Win32::Graphics::Gdi::*;
    let mut v = Vec::new();
    for i in 0.. {
        let mut dd: DISPLAY_DEVICEW = unsafe { std::mem::zeroed() };
        dd.cb = size_of::<DISPLAY_DEVICEW>() as u32;
        if unsafe { EnumDisplayDevicesW(null(), i, &mut dd, 0) } == 0 {
            break;
        }
        if dd.StateFlags & DISPLAY_DEVICE_ATTACHED_TO_DESKTOP == 0 {
            continue;
        }
        let mut dm: DEVMODEW = unsafe { std::mem::zeroed() };
        dm.dmSize = size_of::<DEVMODEW>() as u16;
        if unsafe { EnumDisplaySettingsW(dd.DeviceName.as_ptr(), ENUM_CURRENT_SETTINGS, &mut dm) } != 0 {
            let p = unsafe { dm.Anonymous1.Anonymous2.dmPosition };
            v.push((p.x, p.y, dm.dmPelsWidth as i32, dm.dmPelsHeight as i32));
        }
    }
    v
}
