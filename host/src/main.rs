//! TapDesk PC ajanı: ekranı ffmpeg (ddagrab + h264_nvenc) ile yakalayıp telefona gönderir,
//! telefondan gelen tuş/fare olaylarını SendInput ile scancode olarak uygular.

use std::collections::{HashSet, VecDeque};
use std::io::{BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

mod hizmet;
mod masaustu;

/// Windows arayüz dili Türkçe ise mesajlar Türkçe, değilse İngilizce yazılır.
fn turkce() -> bool {
    static T: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *T.get_or_init(|| unsafe { windows_sys::Win32::Globalization::GetUserDefaultUILanguage() } & 0x3ff == 0x1f)
}

/// `yaz!(stdout|stderr, "English {}", "Türkçe {}", argümanlar...)`
macro_rules! yaz {
    (stdout, $en:literal, $tr:literal $(, $a:expr)* $(,)?) => {
        if crate::turkce() { println!($tr $(, $a)*) } else { println!($en $(, $a)*) }
    };
    (stderr, $en:literal, $tr:literal $(, $a:expr)* $(,)?) => {
        if crate::turkce() { eprintln!($tr $(, $a)*) } else { eprintln!($en $(, $a)*) }
    };
}
pub(crate) use yaz;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::*;
use windows_sys::Win32::UI::Shell::IsUserAnAdmin;

const MSG_CONFIG: u8 = 1;
const MSG_KEYFRAME: u8 = 2;
const MSG_FRAME: u8 = 3;
const MSG_PONG: u8 = 4;
/// Gönderilmeyi bekleyen kare bu sayıyı aşarsa ağ yetişmiyor demektir: kuyruk boşaltılır.
const MAX_QUEUE: usize = 4;

struct Ayarlar {
    adres: String,
    sifre: String,
    fps: u32,
    bitrate_mbit: u32,
    ekran: u32,
    ffmpeg: String,
}

fn ayarlari_oku() -> Ayarlar {
    let mut a = Ayarlar {
        adres: "0.0.0.0:47800".into(),
        sifre: String::new(),
        fps: 60,
        bitrate_mbit: 20,
        ekran: 0,
        ffmpeg: "ffmpeg".into(),
    };
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i + 1 < args.len() {
        let v = args[i + 1].clone();
        match args[i].as_str() {
            "--adres" => a.adres = v,
            "--sifre" => a.sifre = v,
            "--fps" => a.fps = v.parse().expect("--fps sayı olmalı"),
            "--bitrate" => a.bitrate_mbit = v.parse().expect("--bitrate Mbit/s cinsinden sayı olmalı"),
            "--ekran" => a.ekran = v.parse().expect("--ekran sayı olmalı"),
            "--ffmpeg" => a.ffmpeg = v,
            x => panic!("bilinmeyen parametre: {x}"),
        }
        i += 2;
    }
    if a.sifre.is_empty() {
        yaz!(stderr,
            "Usage: tapdesk-host --sifre <password> [--adres 0.0.0.0:47800] [--fps 60] [--bitrate 20] [--ekran 0] [--ffmpeg path] [--hizmet]",
            "Kullanım: tapdesk-host --sifre <şifre> [--adres 0.0.0.0:47800] [--fps 60] [--bitrate 20] [--ekran 0] [--ffmpeg yol] [--hizmet]");
        std::process::exit(2);
    }
    a
}

fn main() {
    if std::env::args().any(|a| a == "--hizmet") {
        hizmet::calistir();
        return;
    }
    let ayar = Arc::new(ayarlari_oku());
    // İmleç konumları ekranın gerçek piksellerine göre olsun (ölçekleme açıkken de).
    unsafe { windows_sys::Win32::UI::WindowsAndMessaging::SetProcessDPIAware() };
    if unsafe { IsUserAnAdmin() } == 0 {
        yaz!(stdout,
            "Warning: not running as administrator. Games started as administrator will ignore the input.",
            "Uyarı: yönetici olarak çalışmıyor. Yönetici olarak açılmış oyunlar (ör. Black Desert) tuşları almaz.");
    }
    let dinleyici = match TcpListener::bind(&ayar.adres) {
        Ok(d) => d,
        Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => {
            yaz!(stderr,
                "{} is already in use. The TapDesk service may already be running; baslat.bat is not needed then.\nRun hizmet_kaldir.bat to remove the service, or hizmet_kur.bat to change its password.",
                "{} adresi kullanımda. TapDesk hizmeti zaten çalışıyor olabilir: hizmet varken baslat.bat gerekmez.\nHizmeti kaldırmak için hizmet_kaldir.bat, şifresini değiştirmek için hizmet_kur.bat çalıştırılır.",
                ayar.adres);
            std::process::exit(1);
        }
        Err(e) => {
            yaz!(stderr, "Cannot listen on {}: {}", "{} dinlenemedi: {}", ayar.adres, e);
            std::process::exit(1);
        }
    };
    yaz!(stdout, "Listening on {} ({} fps, {} Mbit/s)", "Dinleniyor: {} ({} fps, {} Mbit/s)", ayar.adres, ayar.fps, ayar.bitrate_mbit);
    kesif_baslat(&ayar.adres);
    // Aynı anda tek istemci: yeni bağlanan eskisinin bitmesini bekler.
    for baglanti in dinleyici.incoming() {
        let Ok(soket) = baglanti else { continue };
        let karsi = soket.peer_addr().map(|a| a.to_string()).unwrap_or_default();
        yaz!(stdout, "Connection: {}", "Bağlantı: {}", karsi);
        if let Err(e) = istemciye_hizmet(soket, &ayar) {
            yaz!(stdout, "Connection ended ({}): {}", "Bağlantı bitti ({}): {}", karsi, e);
        }
    }
}

/// Yerel ağ keşfi: telefon UDP yayınıyla "TAPDESK?" gönderir; ajan aynı porttan
/// "TAPDESK!" + u16 TCP portu + bilgisayar adı ile cevap verir.
fn kesif_baslat(adres: &str) {
    let Ok(tcp) = adres.parse::<std::net::SocketAddr>() else { return };
    let soket = match std::net::UdpSocket::bind(tcp) {
        Ok(s) => s,
        Err(e) => {
            yaz!(stdout, "LAN discovery disabled: {}", "Yerel ağ keşfi kapalı: {}", e);
            return;
        }
    };
    let ad = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "PC".into());
    let mut cevap = b"TAPDESK!".to_vec();
    cevap.extend_from_slice(&tcp.port().to_be_bytes());
    cevap.extend_from_slice(ad.as_bytes());
    thread::spawn(move || {
        let mut b = [0u8; 64];
        while let Ok((n, kimden)) = soket.recv_from(&mut b) {
            if &b[..n] == b"TAPDESK?" {
                let _ = soket.send_to(&cevap, kimden);
            }
        }
    });
}

fn istemciye_hizmet(mut soket: TcpStream, ayar: &Arc<Ayarlar>) -> std::io::Result<()> {
    soket.set_nodelay(true)?;
    // Windows gönderme tamponunu kendiliğinden büyütür; yavaş hatta saniyelerce görüntü çekirdekte birikir
    // ve kare atma devreye girmez. 256 KB, 10 Mbit/s'de ~200 ms'lik görüntüye denk gelir.
    socket2::SockRef::from(&soket).set_send_buffer_size(256 * 1024)?;
    // El sıkışma: "UZM2" + u8 uzunluk + şifre + u8 Mbit/s + u8 fps + u16 yükseklik (0 = ajanın varsayılanı)
    let mut baslik = [0u8; 5];
    soket.read_exact(&mut baslik)?;
    let mut sifre = vec![0u8; baslik[4] as usize];
    soket.read_exact(&mut sifre)?;
    let mut istek = [0u8; 4];
    soket.read_exact(&mut istek)?;
    if &baslik[..4] != b"UZM2" || sifre != ayar.sifre.as_bytes() {
        let _ = soket.write_all(&[0]);
        return Err(std::io::Error::other("şifre ya da protokol hatalı"));
    }
    soket.write_all(&[1])?;
    let kuyruk = Arc::new((Mutex::new(Kuyruk::default()), Condvar::new()));
    let kod = Arc::new(Mutex::new(Kodlayici { ekran: ayar.ekran, ..Default::default() }));
    kodlayici_baslat(ayar, &kalite_coz(&istek, ayar), &kod, &kuyruk)?;

    // Kalite ve ekran değişikliği ffmpeg'i yeniden başlatır (yüzlerce ms sürebilir). Ayrı iş parçacığında
    // yapılır ki bu sırada tuş ve fare olayları beklemesin. Some: kalite isteği, None: sıradaki ekran.
    let (is_tx, is_rx) = std::sync::mpsc::channel::<Option<[u8; 4]>>();
    {
        let (kuyruk, kod, ayar) = (kuyruk.clone(), kod.clone(), ayar.clone());
        thread::spawn(move || {
            for is in is_rx {
                let kalite = match is {
                    Some(b) => Some(kalite_coz(&b, &ayar)),
                    None => {
                        let ekranlar = masaustu::ekranlar();
                        if ekranlar.len() < 2 {
                            continue;
                        }
                        let (yeni, kalite) = {
                            let mut kd = kod.lock().unwrap();
                            kd.ekran = (kd.ekran + 1) % ekranlar.len() as u32;
                            (kd.ekran, kd.kalite.clone())
                        };
                        // İmleç yeni ekranın ortasına taşınır.
                        let (x, y, g, y2) = ekranlar[yeni as usize];
                        masaustu::is_parcacigini_esitle();
                        unsafe { windows_sys::Win32::UI::WindowsAndMessaging::SetCursorPos(x + g / 2, y + y2 / 2) };
                        kalite
                    }
                };
                if let Some(k) = kalite {
                    if let Err(e) = kodlayici_baslat(&ayar, &k, &kod, &kuyruk) {
                        yaz!(stdout, "Could not restart the encoder: {}", "Kodlayıcı yeniden başlatılamadı: {}", e);
                    }
                }
            }
        });
    }

    {
        let okuma = soket.try_clone()?;
        let kuyruk = kuyruk.clone();
        thread::spawn(move || {
            masaustu::is_parcacigini_esitle();
            let mut girdi = Girdi::default();
            let _ = girdi_dongusu(okuma, &mut girdi, &kuyruk, &is_tx);
            masaustu::is_parcacigini_esitle();
            girdi.hepsini_birak();
            let (m, c) = &*kuyruk;
            m.lock().unwrap().bitti = true;
            c.notify_all();
        });
    }

    {
        let (kuyruk, kod, ayar) = (kuyruk.clone(), kod.clone(), ayar.clone());
        thread::spawn(move || kodlayici_gozcusu(&ayar, &kod, &kuyruk));
    }

    let sonuc = kareleri_gonder(&mut soket, &kuyruk);
    {
        let (m, c) = &*kuyruk;
        m.lock().unwrap().bitti = true;
        c.notify_all();
    }
    if let Some(mut c) = kod.lock().unwrap().child.take() {
        c.kapat();
    }
    let _ = soket.shutdown(std::net::Shutdown::Both);
    sonuc
}

/// İstemcinin 4 baytlık kalite isteği: u8 Mbit/s, u8 fps, u16 yükseklik (0 değerler: ajanın varsayılanı / tam çözünürlük).
fn kalite_coz(b: &[u8], ayar: &Ayarlar) -> Kalite {
    Kalite {
        bitrate_mbit: if b[0] == 0 { ayar.bitrate_mbit } else { (b[0] as u32).min(100) },
        fps: if b[1] == 0 { ayar.fps } else { (b[1] as u32).clamp(10, 120) },
        yukseklik: u16::from_be_bytes([b[2], b[3]]) as u32,
    }
}

#[derive(Default)]
struct Kodlayici {
    child: Option<masaustu::Surec>,
    nesil: u64,
    kalite: Option<Kalite>,
    /// ffmpeg'in çalıştığı masaüstü ("Default", Kullanıcı Hesabı Denetimi ve kilit ekranında "Winlogon")
    masaustu: String,
    baslangic: Option<Instant>,
    /// Yakalanan ekran (ddagrab output_idx)
    ekran: u32,
}

/// ffmpeg'i izler: girdi alan masaüstü değişirse (Kullanıcı Hesabı Denetimi, kilit ekranı) ya da ffmpeg
/// kapanırsa (masaüstü değişiminde ekran yakalama kesilir) aynı kaliteyle yeniden başlatır.
fn kodlayici_gozcusu(ayar: &Ayarlar, kod: &Arc<Mutex<Kodlayici>>, kuyruk: &Arc<(Mutex<Kuyruk>, Condvar)>) {
    let mut ust_uste_hata = 0;
    loop {
        thread::sleep(Duration::from_millis(250));
        if kuyruk.0.lock().unwrap().bitti {
            return;
        }
        let (yenile, kalite, erken_kapandi) = {
            let kd = kod.lock().unwrap();
            let olu = kd.child.as_ref().is_none_or(|c| !c.calisiyor_mu());
            let degisti = masaustu::giris_masaustu_adi().is_some_and(|a| a != kd.masaustu);
            let gecen = kd.baslangic.map_or(Duration::MAX, |t| t.elapsed());
            // Art arda çöken ffmpeg saniyede birden sık başlatılmaz.
            let yenile = degisti || (olu && gecen > Duration::from_secs(1));
            (yenile, kd.kalite.clone(), olu && gecen < Duration::from_secs(3))
        };
        if !yenile {
            continue;
        }
        ust_uste_hata = if erken_kapandi { ust_uste_hata + 1 } else { 0 };
        let sonuc = match kalite {
            Some(k) if ust_uste_hata < 10 => kodlayici_baslat(ayar, &k, kod, kuyruk),
            _ => Err(std::io::Error::other("ffmpeg art arda kapandı")),
        };
        if let Err(e) = sonuc {
            yaz!(stdout, "Video stream stopped: {}", "Görüntü akışı durdu: {}", e);
            let (m, c) = &**kuyruk;
            m.lock().unwrap().bitti = true;
            c.notify_all();
            return;
        }
    }
}

/// ffmpeg'i verilen kaliteyle (yeniden) başlatır. Eski ffmpeg kapatılır, kuyrukta kalan eski kareler atılır;
/// yeni akış yeni yapılandırma ve anahtar kareyle başlar.
fn kodlayici_baslat(
    ayar: &Ayarlar,
    k: &Kalite,
    kod: &Arc<Mutex<Kodlayici>>,
    kuyruk: &Arc<(Mutex<Kuyruk>, Condvar)>,
) -> std::io::Result<()> {
    let mut kd = kod.lock().unwrap();
    kd.nesil += 1;
    let nesil = kd.nesil;
    // Önce yeni oturum numarası yazılır: kapatılan eski ffmpeg'in okuyucusu bağlantıyı bitirmesin.
    {
        let mut q = kuyruk.0.lock().unwrap();
        q.nesil = nesil;
        q.kareler.retain(|(t, _)| *t == MSG_PONG);
        q.anahtar_bekle = false;
    }
    if let Some(mut eski) = kd.child.take() {
        eski.kapat();
    }
    let masaustu = masaustu::giris_masaustu_adi().unwrap_or_else(|| "Default".into());
    let cozunurluk = if k.yukseklik != 0 { format!("{}p", k.yukseklik) } else if turkce() { "tam çözünürlük".into() } else { "native".into() };
    yaz!(stdout, "Quality: {} Mbit/s, {} fps, {} · screen {} · desktop: {}", "Kalite: {} Mbit/s, {} fps, {} · ekran {} · masaüstü: {}",
        k.bitrate_mbit, k.fps, cozunurluk, kd.ekran, masaustu);
    kd.kalite = Some(k.clone());
    kd.masaustu = masaustu.clone();
    kd.baslangic = Some(Instant::now());
    let (surec, cikis) = ffmpeg_baslat(ayar, k, kd.ekran, &masaustu)?;
    kd.child = Some(surec);
    let kuyruk = kuyruk.clone();
    // ffmpeg kapanınca okuyucu biter; yeniden başlatmayı kodlayici_gozcusu yapar.
    thread::spawn(move || {
        if let Err(e) = flv_oku(BufReader::new(cikis.unwrap()), &kuyruk, nesil) {
            if kuyruk.0.lock().unwrap().nesil == nesil {
                yaz!(stdout, "ffmpeg stream ended: {}", "ffmpeg akışı kesildi: {}", e);
            }
        }
    });
    Ok(())
}

#[derive(Clone)]
struct Kalite {
    bitrate_mbit: u32,
    fps: u32,
    /// 0: ekranın kendi çözünürlüğü
    yukseklik: u32,
}

fn ffmpeg_baslat(a: &Ayarlar, k: &Kalite, ekran: u32, masaustu: &str) -> std::io::Result<(masaustu::Surec, Option<std::fs::File>)> {
    let bitrate = format!("{}M", k.bitrate_mbit);
    // Tampon yaklaşık iki kare: kodlayıcı gecikmeyi biriktirmez.
    let tampon = format!("{}", k.bitrate_mbit as u64 * 1_000_000 * 2 / k.fps as u64);
    let kaynak = format!("ddagrab=output_idx={}:framerate={}:draw_mouse=1", ekran, k.fps);
    // Yarım saniyede bir anahtar kare: kare atılırsa görüntü en geç bu kadar sürede düzelir.
    let gop = (k.fps / 2).max(1).to_string();
    // Küçültme: bu ffmpeg'de GPU ölçekleyici (scale_d3d11) ddagrab çıktısını kabul etmiyor,
    // bu yüzden kare işlemciye alınıp küçültülür (yalnızca düşük çözünürlük seçilince).
    let olcek = format!("hwdownload,format=bgra,scale=-2:{}:flags=bilinear,format=nv12", k.yukseklik);
    let mut args: Vec<&str> = vec!["-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", &kaynak];
    if k.yukseklik != 0 {
        args.extend(["-vf", &olcek]);
    }
    #[rustfmt::skip]
    args.extend([
        "-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull", "-zerolatency", "1",
        "-rc", "cbr", "-b:v", &bitrate, "-maxrate", &bitrate, "-bufsize", &tampon,
        "-g", &gop, "-bf", "0", "-delay", "0", "-profile:v", "high",
        "-an", "-flush_packets", "1", "-f", "flv", "-flvflags", "no_duration_filesize", "pipe:1",
    ]);
    let mut tum = vec![a.ffmpeg.clone()];
    tum.extend(args.iter().map(|s| s.to_string()));
    masaustu::baslat(&tum, &format!("winsta0\\{masaustu}"), masaustu::Cikti::Boru, None)
}

#[derive(Default)]
struct Kuyruk {
    /// (mesaj türü, içerik)
    kareler: VecDeque<(u8, Vec<u8>)>,
    anahtar_bekle: bool,
    /// Kuyruğa yazmasına izin verilen ffmpeg oturumu (eski oturumun geç kalan kareleri atılır)
    nesil: u64,
    /// Ağ yetişmediği için atılan kare sayısı (istemciye istatistik olarak gider)
    atilan: u32,
    bitti: bool,
}

fn kare_mi(tur: u8) -> bool {
    tur == MSG_FRAME || tur == MSG_KEYFRAME
}

/// ffmpeg'in FLV çıktısını okur, her kareyi Annex B H.264'e çevirip kuyruğa koyar.
fn flv_oku(mut r: impl Read, kuyruk: &(Mutex<Kuyruk>, Condvar), nesil: u64) -> std::io::Result<()> {
    let mut b = [0u8; 13];
    r.read_exact(&mut b)?; // FLV başlığı (9) + PreviousTagSize0 (4)
    if &b[..3] != b"FLV" {
        return Err(std::io::Error::other("ffmpeg FLV üretmedi"));
    }
    let mut uzunluk_boyu = 4usize;
    let (m, c) = kuyruk;
    loop {
        let mut th = [0u8; 11];
        r.read_exact(&mut th)?;
        let boy = u32::from_be_bytes([0, th[1], th[2], th[3]]) as usize;
        let mut veri = vec![0u8; boy + 4]; // + PreviousTagSize
        r.read_exact(&mut veri)?;
        let veri = &veri[..boy];
        if th[0] & 0x1f != 9 || veri.len() < 5 || veri[0] & 0x0f != 7 {
            continue; // yalnızca AVC video etiketleri
        }
        let anahtar = veri[0] >> 4 == 1;
        let govde = &veri[5..];
        match veri[1] {
            0 => {
                let (cfg, lsz) = avcc_config(govde)?;
                uzunluk_boyu = lsz;
                let mut k = m.lock().unwrap();
                if k.nesil != nesil {
                    return Ok(());
                }
                k.kareler.push_back((MSG_CONFIG, cfg));
                drop(k);
                c.notify_all();
            }
            1 => {
                let kare = annexb(govde, uzunluk_boyu);
                let mut k = m.lock().unwrap();
                if k.nesil != nesil {
                    return Ok(());
                }
                let bekleyen = k.kareler.iter().filter(|(t, _)| kare_mi(*t)).count();
                if bekleyen >= MAX_QUEUE {
                    k.kareler.retain(|(t, _)| !kare_mi(*t));
                    k.atilan += bekleyen as u32;
                    k.anahtar_bekle = true;
                }
                if k.anahtar_bekle && !anahtar {
                    k.atilan += 1;
                    continue;
                }
                k.anahtar_bekle = false;
                k.kareler.push_back((if anahtar { MSG_KEYFRAME } else { MSG_FRAME }, kare));
                drop(k);
                c.notify_all();
            }
            _ => {}
        }
    }
}

fn avcc_config(d: &[u8]) -> std::io::Result<(Vec<u8>, usize)> {
    let hata = || std::io::Error::other("AVC yapılandırması bozuk");
    if d.len() < 7 {
        return Err(hata());
    }
    let lsz = (d[4] & 3) as usize + 1;
    let mut out = Vec::new();
    let mut i = 5;
    for grup in 0..2 {
        let adet = if grup == 0 { d[i] & 0x1f } else { d[i] } as usize;
        i += 1;
        for _ in 0..adet {
            let n = u16::from_be_bytes([*d.get(i).ok_or_else(hata)?, *d.get(i + 1).ok_or_else(hata)?]) as usize;
            i += 2;
            out.extend_from_slice(&[0, 0, 0, 1]);
            out.extend_from_slice(d.get(i..i + n).ok_or_else(hata)?);
            i += n;
        }
    }
    Ok((out, lsz))
}

fn annexb(d: &[u8], lsz: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(d.len() + 16);
    let mut i = 0;
    while i + lsz <= d.len() {
        let n = d[i..i + lsz].iter().fold(0usize, |a, &b| a << 8 | b as usize);
        i += lsz;
        let son = (i + n).min(d.len());
        out.extend_from_slice(&[0, 0, 0, 1]);
        out.extend_from_slice(&d[i..son]);
        i = son;
    }
    out
}

fn kareleri_gonder(soket: &mut TcpStream, kuyruk: &(Mutex<Kuyruk>, Condvar)) -> std::io::Result<()> {
    let (m, c) = kuyruk;
    loop {
        let (tur, veri) = {
            let mut k = m.lock().unwrap();
            loop {
                if k.bitti {
                    return Ok(());
                }
                if let Some(x) = k.kareler.pop_front() {
                    break x;
                }
                k = c.wait(k).unwrap();
            }
        };
        let mut paket = Vec::with_capacity(veri.len() + 5);
        paket.push(tur);
        paket.extend_from_slice(&(veri.len() as u32).to_be_bytes());
        paket.extend_from_slice(&veri);
        soket.write_all(&paket)?;
    }
}

/// Bağlantı koptuğunda basılı kalan tuşları bırakmak için basılı olanları tutar.
#[derive(Default)]
struct Girdi {
    tuslar: HashSet<u16>,
    dugmeler: HashSet<u8>,
}

impl Girdi {
    fn hepsini_birak(&mut self) {
        for sc in std::mem::take(&mut self.tuslar) {
            tus(sc, false);
        }
        for d in std::mem::take(&mut self.dugmeler) {
            fare_dugme(d, false);
        }
    }
}

fn girdi_dongusu(
    soket: TcpStream,
    g: &mut Girdi,
    kuyruk: &(Mutex<Kuyruk>, Condvar),
    isler: &std::sync::mpsc::Sender<Option<[u8; 4]>>,
) -> std::io::Result<()> {
    let mut r = BufReader::new(soket);
    let mut oku = |n: usize| -> std::io::Result<Vec<u8>> {
        let mut b = vec![0u8; n];
        r.read_exact(&mut b)?;
        Ok(b)
    };
    loop {
        let tur = oku(1)?[0];
        // Kullanıcı Hesabı Denetimi ya da kilit ekranı açıldıysa girdi o masaüstüne gider.
        masaustu::is_parcacigini_esitle();
        match tur {
            1 => {
                let b = oku(3)?;
                let sc = u16::from_be_bytes([b[0], b[1]]);
                let basili = b[2] != 0;
                if basili { g.tuslar.insert(sc) } else { g.tuslar.remove(&sc) };
                tus(sc, basili);
            }
            2 => {
                let b = oku(4)?;
                let dx = i16::from_be_bytes([b[0], b[1]]) as i32;
                let dy = i16::from_be_bytes([b[2], b[3]]) as i32;
                fare(dx, dy, 0, MOUSEEVENTF_MOVE);
            }
            3 => {
                let b = oku(2)?;
                let basili = b[1] != 0;
                if basili { g.dugmeler.insert(b[0]) } else { g.dugmeler.remove(&b[0]) };
                fare_dugme(b[0], basili);
            }
            4 => {
                let b = oku(2)?;
                fare(0, 0, i16::from_be_bytes([b[0], b[1]]) as i32, MOUSEEVENTF_WHEEL);
            }
            5 => {
                let b = oku(2)?;
                let metin = oku(u16::from_be_bytes([b[0], b[1]]) as usize)?;
                yazi(&String::from_utf8_lossy(&metin));
            }
            6 => {
                // Ping: istemcinin zaman damgası, atılan kare sayısıyla birlikte görüntü kuyruğundan geri gider
                // (böylece ölçülen süre kuyrukta bekleme süresini de içerir).
                let mut cevap = oku(8)?;
                let (m, c) = kuyruk;
                let mut k = m.lock().unwrap();
                cevap.extend_from_slice(&k.atilan.to_be_bytes());
                k.kareler.push_back((MSG_PONG, cevap));
                drop(k);
                c.notify_all();
            }
            8 => {
                let _ = isler.send(None);
            }
            7 => {
                // Kalite değişikliği (istemcinin otomatik kalite denetleyicisi ya da elle seçim)
                let b = oku(4)?;
                let _ = isler.send(Some([b[0], b[1], b[2], b[3]]));
            }
            x => return Err(std::io::Error::other(format!("bilinmeyen mesaj {x}"))),
        }
    }
}

fn gonder(girdiler: &[INPUT]) {
    unsafe { SendInput(girdiler.len() as u32, girdiler.as_ptr(), size_of::<INPUT>() as i32) };
}

fn klavye_girdisi(vk: u16, scan: u16, bayrak: u32) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 { ki: KEYBDINPUT { wVk: vk, wScan: scan, dwFlags: bayrak, time: 0, dwExtraInfo: 0 } },
    }
}

/// `sc`: set-1 scancode; 0xE0xx biçimindekiler genişletilmiş tuştur (oklar, sağ Ctrl vb.).
fn tus(sc: u16, basili: bool) {
    let mut bayrak = KEYEVENTF_SCANCODE;
    if sc & 0xff00 == 0xe000 {
        bayrak |= KEYEVENTF_EXTENDEDKEY;
    }
    if !basili {
        bayrak |= KEYEVENTF_KEYUP;
    }
    gonder(&[klavye_girdisi(0, sc & 0xff, bayrak)]);
}

fn yazi(metin: &str) {
    let mut v = Vec::new();
    for birim in metin.encode_utf16() {
        v.push(klavye_girdisi(0, birim, KEYEVENTF_UNICODE));
        v.push(klavye_girdisi(0, birim, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
    }
    gonder(&v);
}

fn fare(dx: i32, dy: i32, veri: i32, bayrak: u32) {
    gonder(&[INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 { mi: MOUSEINPUT { dx, dy, mouseData: veri as u32, dwFlags: bayrak, time: 0, dwExtraInfo: 0 } },
    }]);
}

fn fare_dugme(d: u8, basili: bool) {
    let bayrak = match (d, basili) {
        (0, true) => MOUSEEVENTF_LEFTDOWN,
        (0, false) => MOUSEEVENTF_LEFTUP,
        (1, true) => MOUSEEVENTF_RIGHTDOWN,
        (1, false) => MOUSEEVENTF_RIGHTUP,
        (2, true) => MOUSEEVENTF_MIDDLEDOWN,
        (2, false) => MOUSEEVENTF_MIDDLEUP,
        _ => return,
    };
    fare(0, 0, 0, bayrak);
}
