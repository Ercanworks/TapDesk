//! Windows service mode (`--service`). A service runs in session 0 and cannot see the screen, so it moves a
//! copy of its SYSTEM token to the console session and starts the agent there (the approach Sunshine uses).
//! The agent is restarted if it exits or the console session changes (sign-out/sign-in, user switch).

use std::ffi::OsString;
use std::sync::mpsc;
use std::time::{Duration, Instant};

use windows_service::service::{
    ServiceControl, ServiceControlAccept, ServiceExitCode, ServiceState, ServiceStatus, ServiceType,
};
use windows_service::service_control_handler::{self, ServiceControlHandlerResult};
use windows_service::{define_windows_service, service_dispatcher};
use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::Security::*;
use windows_sys::Win32::Storage::FileSystem::*;
use windows_sys::Win32::System::RemoteDesktop::WTSGetActiveConsoleSessionId;
use windows_sys::Win32::System::Threading::{GetCurrentProcess, OpenProcessToken};

use crate::desktop::{self, Output, Process};

const NAME: &str = "TapDesk";

define_windows_service!(ffi_service_main, service_main);

pub fn run() {
    if let Err(e) = service_dispatcher::start(NAME, ffi_service_main) {
        crate::say!(stderr, "Could not start the service (this mode only runs as a Windows service): {}",
            "Hizmet başlatılamadı (bu kip yalnızca Windows hizmeti olarak çalışır): {}", e);
        std::process::exit(1);
    }
}

fn service_main(_: Vec<OsString>) {
    let (stop_tx, stop_rx) = mpsc::channel();
    let handler = move |event| match event {
        ServiceControl::Stop | ServiceControl::Shutdown => {
            let _ = stop_tx.send(());
            ServiceControlHandlerResult::NoError
        }
        ServiceControl::Interrogate => ServiceControlHandlerResult::NoError,
        _ => ServiceControlHandlerResult::NotImplemented,
    };
    let Ok(status) = service_control_handler::register(NAME, handler) else { return };
    let report = |s: ServiceState| {
        let _ = status.set_service_status(ServiceStatus {
            service_type: ServiceType::OWN_PROCESS,
            current_state: s,
            controls_accepted: if s == ServiceState::Running { ServiceControlAccept::STOP | ServiceControlAccept::SHUTDOWN } else { ServiceControlAccept::empty() },
            exit_code: ServiceExitCode::Win32(0),
            checkpoint: 0,
            wait_hint: Duration::from_secs(5),
            process_id: None,
        });
    };
    report(ServiceState::Running);

    // The agent gets the service's own arguments (without --service).
    let exe = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
    let mut args = vec![exe];
    args.extend(std::env::args().skip(1).filter(|a| a != "--service"));
    let log = open_log();

    let mut agent: Option<(Process, u32)> = None;
    let mut last_try: Option<Instant> = None;
    loop {
        let session = unsafe { WTSGetActiveConsoleSessionId() };
        let valid = session != 0xFFFF_FFFF;
        let restart = match &agent {
            Some((p, s)) => !p.is_running() || (valid && *s != session),
            None => true,
        };
        // If the agent keeps exiting (for example, the port is taken), it is retried at most every 3 seconds.
        if restart && valid && last_try.is_none_or(|t| t.elapsed() > Duration::from_secs(3)) {
            if let Some((mut p, _)) = agent.take() {
                p.kill();
            }
            last_try = Some(Instant::now());
            match start_agent(&args, session, log) {
                Ok(p) => agent = Some((p, session)),
                Err(e) => write_log(log, &if crate::turkish() {
                    format!("Ajan {session}. oturumda başlatılamadı: {e}\r\n")
                } else {
                    format!("Could not start the agent in session {session}: {e}\r\n")
                }),
            }
        }
        if stop_rx.recv_timeout(Duration::from_secs(1)).is_ok() {
            break;
        }
    }
    if let Some((mut p, _)) = agent.take() {
        p.kill();
    }
    report(ServiceState::Stopped);
}

fn start_agent(args: &[String], session: u32, log: HANDLE) -> std::io::Result<Process> {
    unsafe {
        let mut own: HANDLE = std::ptr::null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut own) == 0 {
            return Err(std::io::Error::last_os_error());
        }
        let mut token: HANDLE = std::ptr::null_mut();
        let ok = DuplicateTokenEx(own, TOKEN_ALL_ACCESS, std::ptr::null(), SecurityImpersonation, TokenPrimary, &mut token);
        CloseHandle(own);
        if ok == 0 {
            return Err(std::io::Error::last_os_error());
        }
        let result = if SetTokenInformation(token, TokenSessionId, (&session as *const u32).cast(), 4) == 0 {
            Err(std::io::Error::last_os_error())
        } else {
            let output = if log.is_null() { Output::Inherit } else { Output::File(log) };
            desktop::spawn(args, "winsta0\\Default", output, Some(token)).map(|(p, _)| p)
        };
        CloseHandle(token);
        result
    }
}

/// Output of the agent and ffmpeg goes to C:\ProgramData\TapDesk\tapdesk.log (cleared each time the service starts).
fn open_log() -> HANDLE {
    let dir = std::env::var("ProgramData").unwrap_or_else(|_| "C:\\ProgramData".into()) + "\\TapDesk";
    let _ = std::fs::create_dir_all(&dir);
    let path: Vec<u16> = (dir + "\\tapdesk.log").encode_utf16().chain(Some(0)).collect();
    let sa = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: std::ptr::null_mut(),
        bInheritHandle: 1,
    };
    let h = unsafe {
        CreateFileW(path.as_ptr(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, std::ptr::null_mut())
    };
    if h == INVALID_HANDLE_VALUE { std::ptr::null_mut() } else { h }
}

fn write_log(h: HANDLE, text: &str) {
    if h.is_null() {
        return;
    }
    let mut n = 0u32;
    unsafe { WriteFile(h, text.as_ptr(), text.len() as u32, &mut n, std::ptr::null_mut()) };
}
