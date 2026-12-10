//! Windows hizmeti kipi (`--hizmet`). Hizmet oturum 0'da çalışır ve ekranı göremez; bu yüzden kendi
//! SYSTEM jetonunu konsol oturumuna taşıyıp ajanı orada başlatır (Sunshine'ın yöntemi). Ajan kapanırsa
//! ya da konsol oturumu değişirse (çıkış/giriş, kullanıcı değişimi) yeniden başlatır.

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

use crate::masaustu::{self, Cikti, Surec};

const AD: &str = "TapDesk";

define_windows_service!(ffi_hizmet_ana, hizmet_ana);

pub fn calistir() {
    if let Err(e) = service_dispatcher::start(AD, ffi_hizmet_ana) {
        crate::yaz!(stderr, "Could not start the service (this mode only runs as a Windows service): {}",
            "Hizmet başlatılamadı (bu kip yalnızca Windows hizmeti olarak çalışır): {}", e);
        std::process::exit(1);
    }
}

fn hizmet_ana(_: Vec<OsString>) {
    let (dur_tx, dur_rx) = mpsc::channel();
    let isleyici = move |olay| match olay {
        ServiceControl::Stop | ServiceControl::Shutdown => {
            let _ = dur_tx.send(());
            ServiceControlHandlerResult::NoError
        }
        ServiceControl::Interrogate => ServiceControlHandlerResult::NoError,
        _ => ServiceControlHandlerResult::NotImplemented,
    };
    let Ok(durum) = service_control_handler::register(AD, isleyici) else { return };
    let bildir = |s: ServiceState| {
        let _ = durum.set_service_status(ServiceStatus {
            service_type: ServiceType::OWN_PROCESS,
            current_state: s,
            controls_accepted: if s == ServiceState::Running { ServiceControlAccept::STOP | ServiceControlAccept::SHUTDOWN } else { ServiceControlAccept::empty() },
            exit_code: ServiceExitCode::Win32(0),
            checkpoint: 0,
            wait_hint: Duration::from_secs(5),
            process_id: None,
        });
    };
    bildir(ServiceState::Running);

    // Ajana hizmetin kendi argümanları (--hizmet hariç) aynen verilir.
    let exe = std::env::current_exe().unwrap_or_default().to_string_lossy().into_owned();
    let mut argumanlar = vec![exe];
    argumanlar.extend(std::env::args().skip(1).filter(|a| a != "--hizmet"));
    let gunluk = gunluk_ac();

    let mut ajan: Option<(Surec, u32)> = None;
    let mut son_deneme: Option<Instant> = None;
    loop {
        let oturum = unsafe { WTSGetActiveConsoleSessionId() };
        let gecerli = oturum != 0xFFFF_FFFF;
        let yenile = match &ajan {
            Some((s, o)) => !s.calisiyor_mu() || (gecerli && *o != oturum),
            None => true,
        };
        // Ajan sürekli kapanıyorsa (ör. port başka programda) 3 sn'de birden sık denenmez.
        if yenile && gecerli && son_deneme.is_none_or(|t| t.elapsed() > Duration::from_secs(3)) {
            if let Some((mut s, _)) = ajan.take() {
                s.kapat();
            }
            son_deneme = Some(Instant::now());
            match ajan_baslat(&argumanlar, oturum, gunluk) {
                Ok(s) => ajan = Some((s, oturum)),
                Err(e) => gunluge_yaz(gunluk, &if crate::turkce() {
                    format!("Ajan {oturum}. oturumda başlatılamadı: {e}\r\n")
                } else {
                    format!("Could not start the agent in session {oturum}: {e}\r\n")
                }),
            }
        }
        if dur_rx.recv_timeout(Duration::from_secs(1)).is_ok() {
            break;
        }
    }
    if let Some((mut s, _)) = ajan.take() {
        s.kapat();
    }
    bildir(ServiceState::Stopped);
}

fn ajan_baslat(argumanlar: &[String], oturum: u32, gunluk: HANDLE) -> std::io::Result<Surec> {
    unsafe {
        let mut kendi: HANDLE = std::ptr::null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_ALL_ACCESS, &mut kendi) == 0 {
            return Err(std::io::Error::last_os_error());
        }
        let mut jeton: HANDLE = std::ptr::null_mut();
        let ok = DuplicateTokenEx(kendi, TOKEN_ALL_ACCESS, std::ptr::null(), SecurityImpersonation, TokenPrimary, &mut jeton);
        CloseHandle(kendi);
        if ok == 0 {
            return Err(std::io::Error::last_os_error());
        }
        let sonuc = if SetTokenInformation(jeton, TokenSessionId, (&oturum as *const u32).cast(), 4) == 0 {
            Err(std::io::Error::last_os_error())
        } else {
            let cikti = if gunluk.is_null() { Cikti::Miras } else { Cikti::Dosya(gunluk) };
            masaustu::baslat(argumanlar, "winsta0\\Default", cikti, Some(jeton)).map(|(s, _)| s)
        };
        CloseHandle(jeton);
        sonuc
    }
}

/// Ajanın ve ffmpeg'in çıktısı C:\ProgramData\TapDesk\tapdesk.log dosyasına yazılır (hizmet her başladığında sıfırlanır).
fn gunluk_ac() -> HANDLE {
    let klasor = std::env::var("ProgramData").unwrap_or_else(|_| "C:\\ProgramData".into()) + "\\TapDesk";
    let _ = std::fs::create_dir_all(&klasor);
    let yol: Vec<u16> = (klasor + "\\tapdesk.log").encode_utf16().chain(Some(0)).collect();
    let sa = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: std::ptr::null_mut(),
        bInheritHandle: 1,
    };
    let h = unsafe {
        CreateFileW(yol.as_ptr(), FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, std::ptr::null_mut())
    };
    if h == INVALID_HANDLE_VALUE { std::ptr::null_mut() } else { h }
}

fn gunluge_yaz(h: HANDLE, metin: &str) {
    if h.is_null() {
        return;
    }
    let mut n = 0u32;
    unsafe { WriteFile(h, metin.as_ptr(), metin.len() as u32, &mut n, std::ptr::null_mut()) };
}
