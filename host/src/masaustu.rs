//! Masaüstü ve süreç yardımcıları. SYSTEM olarak çalışırken Kullanıcı Hesabı Denetimi ve kilit ekranı
//! ayrı bir masaüstünde ("Winlogon") açılır; görüntü almak ve tuş göndermek için o masaüstüne geçmek gerekir.

use std::cell::Cell;
use std::fs::File;
use std::os::windows::io::FromRawHandle;
use std::ptr::{null, null_mut};

use windows_sys::Win32::Foundation::*;
use windows_sys::Win32::Security::SECURITY_ATTRIBUTES;
use windows_sys::Win32::System::Pipes::CreatePipe;
use windows_sys::Win32::System::StationsAndDesktops::*;
use windows_sys::Win32::System::Threading::*;

const MAKSIMUM_IZIN: u32 = 0x0200_0000; // MAXIMUM_ALLOWED

fn ad_oku(h: HDESK) -> Option<String> {
    let mut buf = [0u16; 128];
    let mut n = 0u32;
    let ok = unsafe { GetUserObjectInformationW(h as HANDLE, UOI_NAME, buf.as_mut_ptr().cast(), 256, &mut n) };
    if ok == 0 {
        return None;
    }
    let son = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    Some(String::from_utf16_lossy(&buf[..son]))
}

/// Şu an klavye/fare girdisini alan masaüstünün adı ("Default", "Winlogon"...).
/// SYSTEM değilken Winlogon'a erişilemez; o zaman None döner.
pub fn giris_masaustu_adi() -> Option<String> {
    unsafe {
        let h = OpenInputDesktop(0, 0, DESKTOP_READOBJECTS);
        if h.is_null() {
            return None;
        }
        let ad = ad_oku(h);
        CloseDesktop(h);
        ad
    }
}

thread_local! {
    static BAGLI: Cell<HDESK> = const { Cell::new(null_mut()) };
}

/// Çağıran iş parçacığını girdi alan masaüstüne bağlar; böylece SendInput Kullanıcı Hesabı Denetimi
/// ve kilit ekranına da ulaşır. Masaüstü değişmemişse bir şey yapmaz.
pub fn is_parcacigini_esitle() {
    unsafe {
        let yeni = OpenInputDesktop(0, 0, MAKSIMUM_IZIN);
        if yeni.is_null() {
            return;
        }
        let eski = BAGLI.with(|b| b.get());
        if !eski.is_null() && ad_oku(eski) == ad_oku(yeni) {
            CloseDesktop(yeni);
            return;
        }
        if SetThreadDesktop(yeni) != 0 {
            if !eski.is_null() {
                CloseDesktop(eski);
            }
            BAGLI.with(|b| b.set(yeni));
        } else {
            CloseDesktop(yeni);
        }
    }
}

/// Windows komut satırı kuralına göre tırnaklama (yalnızca boşluk/tırnak içeren argümanlar).
fn komut_satiri(argumanlar: &[String]) -> Vec<u16> {
    let mut s = String::new();
    for a in argumanlar {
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

pub struct Surec {
    h: HANDLE,
}

// Süreç tanıtıcısı iş parçacıkları arasında taşınabilir.
unsafe impl Send for Surec {}

impl Surec {
    pub fn kapat(&mut self) {
        unsafe {
            TerminateProcess(self.h, 1);
            WaitForSingleObject(self.h, 5000);
        }
    }

    pub fn calisiyor_mu(&self) -> bool {
        unsafe { WaitForSingleObject(self.h, 0) == WAIT_TIMEOUT }
    }
}

impl Drop for Surec {
    fn drop(&mut self) {
        unsafe { CloseHandle(self.h) };
    }
}

pub enum Cikti {
    /// Standart çıktı bir boruya bağlanır, okuma ucu döndürülür.
    Boru,
    /// Standart çıktı ve hata bu (kalıtılabilir) dosyaya yazılır.
    Dosya(HANDLE),
    /// Ajanın kendi standart hata çıktısı kalıtılır.
    Miras,
}

/// Süreci verilen masaüstünde ("winsta0\\Default" gibi) başlatır. `jeton` verilirse o kullanıcı
/// jetonuyla (ör. başka oturuma taşınmış SYSTEM jetonu) başlatılır.
pub fn baslat(
    argumanlar: &[String],
    masaustu: &str,
    cikti: Cikti,
    jeton: Option<HANDLE>,
) -> std::io::Result<(Surec, Option<File>)> {
    unsafe {
        let mut okuma: HANDLE = null_mut();
        let mut yazma: HANDLE = null_mut();
        let (cikis, hata) = match cikti {
            Cikti::Boru => {
                let sa = SECURITY_ATTRIBUTES {
                    nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
                    lpSecurityDescriptor: null_mut(),
                    bInheritHandle: 1,
                };
                if CreatePipe(&mut okuma, &mut yazma, &sa, 1 << 20) == 0 {
                    return Err(std::io::Error::last_os_error());
                }
                SetHandleInformation(okuma, HANDLE_FLAG_INHERIT, 0);
                let hata = windows_sys::Win32::System::Console::GetStdHandle(
                    windows_sys::Win32::System::Console::STD_ERROR_HANDLE,
                );
                (yazma, hata)
            }
            Cikti::Dosya(d) => (d, d),
            Cikti::Miras => {
                let h = windows_sys::Win32::System::Console::GetStdHandle(
                    windows_sys::Win32::System::Console::STD_ERROR_HANDLE,
                );
                (h, h)
            }
        };
        let mut masaustu_w: Vec<u16> = masaustu.encode_utf16().chain(Some(0)).collect();
        let mut si: STARTUPINFOW = std::mem::zeroed();
        si.cb = size_of::<STARTUPINFOW>() as u32;
        si.lpDesktop = masaustu_w.as_mut_ptr();
        si.dwFlags = STARTF_USESTDHANDLES;
        si.hStdInput = null_mut();
        si.hStdOutput = cikis;
        si.hStdError = hata;
        let mut pi: PROCESS_INFORMATION = std::mem::zeroed();
        let mut komut = komut_satiri(argumanlar);
        let bayrak = CREATE_NO_WINDOW;
        let ok = match jeton {
            Some(j) => CreateProcessAsUserW(j, null(), komut.as_mut_ptr(), null(), null(), 1, bayrak, null(), null(), &si, &mut pi),
            None => CreateProcessW(null(), komut.as_mut_ptr(), null(), null(), 1, bayrak, null(), null(), &si, &mut pi),
        };
        let hata_kodu = std::io::Error::last_os_error();
        if !yazma.is_null() {
            CloseHandle(yazma);
        }
        if ok == 0 {
            if !okuma.is_null() {
                CloseHandle(okuma);
            }
            return Err(hata_kodu);
        }
        CloseHandle(pi.hThread);
        let dosya = if okuma.is_null() { None } else { Some(File::from_raw_handle(okuma)) };
        Ok((Surec { h: pi.hProcess }, dosya))
    }
}

/// Masaüstüne bağlı ekranlar (x, y, genişlik, yükseklik), Windows'un sırasıyla (DISPLAY1, DISPLAY2...).
/// ddagrab'ın output_idx sırası da bu sıraya denk gelir.
pub fn ekranlar() -> Vec<(i32, i32, i32, i32)> {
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
