//! TapDesk PC agent: captures the screen with ffmpeg (ddagrab + h264_nvenc), streams it to the phone,
//! and applies the phone's key and mouse events with SendInput as scancodes.

use std::collections::{HashSet, VecDeque};
use std::io::{BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

mod desktop;
mod service;

/// Messages are printed in Turkish when the Windows display language is Turkish, otherwise in English.
fn turkish() -> bool {
    static T: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *T.get_or_init(|| unsafe { windows_sys::Win32::Globalization::GetUserDefaultUILanguage() } & 0x3ff == 0x1f)
}

/// `say!(stdout|stderr, "English {}", "Turkish {}", args...)`
macro_rules! say {
    (stdout, $en:literal, $tr:literal $(, $a:expr)* $(,)?) => {
        if crate::turkish() { println!($tr $(, $a)*) } else { println!($en $(, $a)*) }
    };
    (stderr, $en:literal, $tr:literal $(, $a:expr)* $(,)?) => {
        if crate::turkish() { eprintln!($tr $(, $a)*) } else { eprintln!($en $(, $a)*) }
    };
}
pub(crate) use say;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::*;
use windows_sys::Win32::UI::Shell::IsUserAnAdmin;

/// Handshake magic: "TPD1" + u8 length + password + u8 Mbit/s + u8 fps + u16 height.
const MAGIC: &[u8; 4] = b"TPD1";

// Agent -> phone message types
const MSG_CONFIG: u8 = 1;
const MSG_KEYFRAME: u8 = 2;
const MSG_FRAME: u8 = 3;
const MSG_PONG: u8 = 4;

// Phone -> agent message types
const IN_KEY: u8 = 1;
const IN_MOUSE_MOVE: u8 = 2;
const IN_MOUSE_BUTTON: u8 = 3;
const IN_WHEEL: u8 = 4;
const IN_TEXT: u8 = 5;
const IN_PING: u8 = 6;
const IN_QUALITY: u8 = 7;
const IN_NEXT_MONITOR: u8 = 8;

/// When more frames than this are waiting to be sent, the network cannot keep up and the queue is flushed.
const MAX_QUEUE: usize = 4;

struct Settings {
    listen: String,
    password: String,
    fps: u32,
    bitrate_mbit: u32,
    monitor: u32,
    ffmpeg: String,
}

fn read_settings() -> Settings {
    let mut s = Settings {
        listen: "0.0.0.0:47800".into(),
        password: String::new(),
        fps: 60,
        bitrate_mbit: 20,
        monitor: 0,
        ffmpeg: "ffmpeg".into(),
    };
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i + 1 < args.len() {
        let v = args[i + 1].clone();
        match args[i].as_str() {
            "--listen" => s.listen = v,
            "--password" => s.password = v,
            "--fps" => s.fps = v.parse().expect("--fps must be a number"),
            "--bitrate" => s.bitrate_mbit = v.parse().expect("--bitrate must be a number in Mbit/s"),
            "--monitor" => s.monitor = v.parse().expect("--monitor must be a number"),
            "--ffmpeg" => s.ffmpeg = v,
            x => panic!("unknown option: {x}"),
        }
        i += 2;
    }
    if s.password.is_empty() {
        say!(stderr,
            "Usage: tapdesk-host --password <password> [--listen 0.0.0.0:47800] [--fps 60] [--bitrate 20] [--monitor 0] [--ffmpeg path] [--service]",
            "Kullanım: tapdesk-host --password <şifre> [--listen 0.0.0.0:47800] [--fps 60] [--bitrate 20] [--monitor 0] [--ffmpeg yol] [--service]");
        std::process::exit(2);
    }
    s
}

fn main() {
    if std::env::args().any(|a| a == "--service") {
        service::run();
        return;
    }
    let settings = Arc::new(read_settings());
    // Cursor positions are in physical pixels, also with display scaling.
    unsafe { windows_sys::Win32::UI::WindowsAndMessaging::SetProcessDPIAware() };
    if unsafe { IsUserAnAdmin() } == 0 {
        say!(stdout,
            "Warning: not running as administrator. Games started as administrator will ignore the input.",
            "Uyarı: yönetici olarak çalışmıyor. Yönetici olarak açılmış oyunlar (ör. Black Desert) tuşları almaz.");
    }
    let listener = match TcpListener::bind(&settings.listen) {
        Ok(l) => l,
        Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => {
            say!(stderr,
                "{} is already in use. The TapDesk service may already be running; start.bat is not needed then.\nRun uninstall-service.bat to remove the service, or install-service.bat to change its password.",
                "{} adresi kullanımda. TapDesk hizmeti zaten çalışıyor olabilir: hizmet varken start.bat gerekmez.\nHizmeti kaldırmak için uninstall-service.bat, şifresini değiştirmek için install-service.bat çalıştırılır.",
                settings.listen);
            std::process::exit(1);
        }
        Err(e) => {
            say!(stderr, "Cannot listen on {}: {}", "{} dinlenemedi: {}", settings.listen, e);
            std::process::exit(1);
        }
    };
    say!(stdout, "Listening on {} ({} fps, {} Mbit/s)", "Dinleniyor: {} ({} fps, {} Mbit/s)",
        settings.listen, settings.fps, settings.bitrate_mbit);
    start_discovery(&settings.listen);
    // One client at a time: a new connection waits until the previous one ends.
    for conn in listener.incoming() {
        let Ok(socket) = conn else { continue };
        let peer = socket.peer_addr().map(|a| a.to_string()).unwrap_or_default();
        say!(stdout, "Connection: {}", "Bağlantı: {}", peer);
        if let Err(e) = serve_client(socket, &settings) {
            say!(stdout, "Connection ended ({}): {}", "Bağlantı bitti ({}): {}", peer, e);
        }
    }
}

/// LAN discovery: the phone broadcasts "TAPDESK?" over UDP; the agent answers from the same port with
/// "TAPDESK!" + u16 TCP port + computer name.
fn start_discovery(listen: &str) {
    let Ok(tcp) = listen.parse::<std::net::SocketAddr>() else { return };
    let socket = match std::net::UdpSocket::bind(tcp) {
        Ok(s) => s,
        Err(e) => {
            say!(stdout, "LAN discovery disabled: {}", "Yerel ağ keşfi kapalı: {}", e);
            return;
        }
    };
    let name = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "PC".into());
    let mut reply = b"TAPDESK!".to_vec();
    reply.extend_from_slice(&tcp.port().to_be_bytes());
    reply.extend_from_slice(name.as_bytes());
    thread::spawn(move || {
        let mut b = [0u8; 64];
        while let Ok((n, from)) = socket.recv_from(&mut b) {
            if &b[..n] == b"TAPDESK?" {
                let _ = socket.send_to(&reply, from);
            }
        }
    });
}

type SharedQueue = Arc<(Mutex<Queue>, Condvar)>;

fn serve_client(mut socket: TcpStream, settings: &Arc<Settings>) -> std::io::Result<()> {
    socket.set_nodelay(true)?;
    // Windows grows the send buffer by itself; on a slow link seconds of video then pile up in the kernel
    // and frame dropping never kicks in. 256 KB is about 200 ms of video at 10 Mbit/s.
    socket2::SockRef::from(&socket).set_send_buffer_size(256 * 1024)?;
    let mut header = [0u8; 5];
    socket.read_exact(&mut header)?;
    let mut password = vec![0u8; header[4] as usize];
    socket.read_exact(&mut password)?;
    let mut request = [0u8; 4];
    socket.read_exact(&mut request)?;
    if &header[..4] != MAGIC || password != settings.password.as_bytes() {
        let _ = socket.write_all(&[0]);
        return Err(std::io::Error::other("wrong password or protocol"));
    }
    socket.write_all(&[1])?;
    let queue: SharedQueue = Arc::new((Mutex::new(Queue::default()), Condvar::new()));
    let enc = Arc::new(Mutex::new(Encoder { monitor: settings.monitor, ..Default::default() }));
    start_encoder(settings, &parse_quality(&request, settings), &enc, &queue)?;

    // Quality and monitor changes restart ffmpeg, which can take hundreds of milliseconds. They run on their
    // own thread so key and mouse events do not wait. Some: quality request, None: next monitor.
    let (jobs_tx, jobs_rx) = std::sync::mpsc::channel::<Option<[u8; 4]>>();
    {
        let (queue, enc, settings) = (queue.clone(), enc.clone(), settings.clone());
        thread::spawn(move || {
            for job in jobs_rx {
                let quality = match job {
                    Some(b) => Some(parse_quality(&b, &settings)),
                    None => {
                        let monitors = desktop::monitors();
                        if monitors.len() < 2 {
                            continue;
                        }
                        let (next, quality) = {
                            let mut e = enc.lock().unwrap();
                            e.monitor = (e.monitor + 1) % monitors.len() as u32;
                            (e.monitor, e.quality.clone())
                        };
                        // Move the cursor to the middle of the new monitor.
                        let (x, y, w, h) = monitors[next as usize];
                        desktop::sync_thread_desktop();
                        unsafe { windows_sys::Win32::UI::WindowsAndMessaging::SetCursorPos(x + w / 2, y + h / 2) };
                        quality
                    }
                };
                if let Some(q) = quality {
                    if let Err(e) = start_encoder(&settings, &q, &enc, &queue) {
                        say!(stdout, "Could not restart the encoder: {}", "Kodlayıcı yeniden başlatılamadı: {}", e);
                    }
                }
            }
        });
    }

    {
        let reader = socket.try_clone()?;
        let queue = queue.clone();
        thread::spawn(move || {
            desktop::sync_thread_desktop();
            let mut input = Input::default();
            let _ = input_loop(reader, &mut input, &queue, &jobs_tx);
            desktop::sync_thread_desktop();
            input.release_all();
            let (m, c) = &*queue;
            m.lock().unwrap().done = true;
            c.notify_all();
        });
    }

    {
        let (queue, enc, settings) = (queue.clone(), enc.clone(), settings.clone());
        thread::spawn(move || watch_encoder(&settings, &enc, &queue));
    }

    let result = send_frames(&mut socket, &queue);
    {
        let (m, c) = &*queue;
        m.lock().unwrap().done = true;
        c.notify_all();
    }
    if let Some(mut p) = enc.lock().unwrap().process.take() {
        p.kill();
    }
    let _ = socket.shutdown(std::net::Shutdown::Both);
    result
}

/// The client's 4-byte quality request: u8 Mbit/s, u8 fps, u16 height (0 means the agent's default / native resolution).
fn parse_quality(b: &[u8], settings: &Settings) -> Quality {
    Quality {
        bitrate_mbit: if b[0] == 0 { settings.bitrate_mbit } else { (b[0] as u32).min(100) },
        fps: if b[1] == 0 { settings.fps } else { (b[1] as u32).clamp(10, 120) },
        height: u16::from_be_bytes([b[2], b[3]]) as u32,
    }
}

#[derive(Default)]
struct Encoder {
    process: Option<desktop::Process>,
    generation: u64,
    quality: Option<Quality>,
    /// Desktop ffmpeg runs on ("Default"; "Winlogon" for UAC on the secure desktop and the lock screen)
    desktop: String,
    started: Option<Instant>,
    /// Captured monitor (ddagrab output_idx)
    monitor: u32,
}

/// Watches ffmpeg: when the input desktop changes (UAC, lock screen) or ffmpeg exits (capture stops when the
/// desktop changes), it restarts ffmpeg with the same quality.
fn watch_encoder(settings: &Settings, enc: &Arc<Mutex<Encoder>>, queue: &SharedQueue) {
    let mut failures_in_a_row = 0;
    loop {
        thread::sleep(Duration::from_millis(250));
        if queue.0.lock().unwrap().done {
            return;
        }
        let (restart, quality, died_early) = {
            let e = enc.lock().unwrap();
            let dead = e.process.as_ref().is_none_or(|p| !p.is_running());
            let changed = desktop::input_desktop_name().is_some_and(|d| d != e.desktop);
            let age = e.started.map_or(Duration::MAX, |t| t.elapsed());
            // A crashing ffmpeg is not restarted more than once a second.
            let restart = changed || (dead && age > Duration::from_secs(1));
            (restart, e.quality.clone(), dead && age < Duration::from_secs(3))
        };
        if !restart {
            continue;
        }
        failures_in_a_row = if died_early { failures_in_a_row + 1 } else { 0 };
        let result = match quality {
            Some(q) if failures_in_a_row < 10 => start_encoder(settings, &q, enc, queue),
            _ => Err(std::io::Error::other("ffmpeg keeps exiting")),
        };
        if let Err(e) = result {
            say!(stdout, "Video stream stopped: {}", "Görüntü akışı durdu: {}", e);
            let (m, c) = &**queue;
            m.lock().unwrap().done = true;
            c.notify_all();
            return;
        }
    }
}

/// (Re)starts ffmpeg with the given quality. The old ffmpeg is stopped and frames still queued from it are
/// dropped; the new stream starts with a new configuration and a keyframe.
fn start_encoder(settings: &Settings, q: &Quality, enc: &Arc<Mutex<Encoder>>, queue: &SharedQueue) -> std::io::Result<()> {
    let mut e = enc.lock().unwrap();
    e.generation += 1;
    let generation = e.generation;
    // Bump the generation first, so the reader of the ffmpeg being stopped does not end the session.
    {
        let mut qu = queue.0.lock().unwrap();
        qu.generation = generation;
        qu.items.retain(|(t, _)| *t == MSG_PONG);
        qu.wait_for_keyframe = false;
    }
    if let Some(mut old) = e.process.take() {
        old.kill();
    }
    let desk = desktop::input_desktop_name().unwrap_or_else(|| "Default".into());
    let resolution = if q.height != 0 {
        format!("{}p", q.height)
    } else if turkish() {
        "tam çözünürlük".into()
    } else {
        "native".into()
    };
    say!(stdout, "Quality: {} Mbit/s, {} fps, {} · monitor {} · desktop: {}", "Kalite: {} Mbit/s, {} fps, {} · ekran {} · masaüstü: {}",
        q.bitrate_mbit, q.fps, resolution, e.monitor, desk);
    e.quality = Some(q.clone());
    e.desktop = desk.clone();
    e.started = Some(Instant::now());
    let (process, stdout) = start_ffmpeg(settings, q, e.monitor, &desk)?;
    e.process = Some(process);
    let queue = queue.clone();
    // The reader ends when ffmpeg exits; watch_encoder takes care of restarting it.
    thread::spawn(move || {
        if let Err(err) = read_flv(BufReader::new(stdout.unwrap()), &queue, generation) {
            if queue.0.lock().unwrap().generation == generation {
                say!(stdout, "ffmpeg stream ended: {}", "ffmpeg akışı kesildi: {}", err);
            }
        }
    });
    Ok(())
}

#[derive(Clone)]
struct Quality {
    bitrate_mbit: u32,
    fps: u32,
    /// 0: the monitor's native resolution
    height: u32,
}

fn start_ffmpeg(s: &Settings, q: &Quality, monitor: u32, desk: &str) -> std::io::Result<(desktop::Process, Option<std::fs::File>)> {
    let bitrate = format!("{}M", q.bitrate_mbit);
    // About two frames of buffer, so the encoder does not build up latency.
    let bufsize = format!("{}", q.bitrate_mbit as u64 * 1_000_000 * 2 / q.fps as u64);
    let source = format!("ddagrab=output_idx={}:framerate={}:draw_mouse=1", monitor, q.fps);
    // A keyframe every half second: after dropped frames the picture recovers within that time.
    let gop = (q.fps / 2).max(1).to_string();
    // Downscaling: the GPU scaler (scale_d3d11) does not accept ddagrab output in this ffmpeg build,
    // so the frame is downloaded and scaled on the CPU (only when a lower resolution is requested).
    let scale = format!("hwdownload,format=bgra,scale=-2:{}:flags=bilinear,format=nv12", q.height);
    let mut args: Vec<&str> = vec!["-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", &source];
    if q.height != 0 {
        args.extend(["-vf", &scale]);
    }
    #[rustfmt::skip]
    args.extend([
        "-c:v", "h264_nvenc", "-preset", "p1", "-tune", "ull", "-zerolatency", "1",
        "-rc", "cbr", "-b:v", &bitrate, "-maxrate", &bitrate, "-bufsize", &bufsize,
        "-g", &gop, "-bf", "0", "-delay", "0", "-profile:v", "high",
        "-an", "-flush_packets", "1", "-f", "flv", "-flvflags", "no_duration_filesize", "pipe:1",
    ]);
    let mut cmd = vec![s.ffmpeg.clone()];
    cmd.extend(args.iter().map(|a| a.to_string()));
    desktop::spawn(&cmd, &format!("winsta0\\{desk}"), desktop::Output::Pipe, None)
}

#[derive(Default)]
struct Queue {
    /// (message type, payload)
    items: VecDeque<(u8, Vec<u8>)>,
    wait_for_keyframe: bool,
    /// The ffmpeg run allowed to write to the queue (late frames from an older run are dropped)
    generation: u64,
    /// Frames dropped because the network could not keep up (sent to the client as a statistic)
    dropped: u32,
    done: bool,
}

fn is_frame(t: u8) -> bool {
    t == MSG_FRAME || t == MSG_KEYFRAME
}

/// Reads ffmpeg's FLV output, converts each frame to Annex B H.264 and queues it.
fn read_flv(mut r: impl Read, queue: &(Mutex<Queue>, Condvar), generation: u64) -> std::io::Result<()> {
    let mut b = [0u8; 13];
    r.read_exact(&mut b)?; // FLV header (9) + PreviousTagSize0 (4)
    if &b[..3] != b"FLV" {
        return Err(std::io::Error::other("ffmpeg did not produce FLV"));
    }
    let mut length_size = 4usize;
    let (m, c) = queue;
    loop {
        let mut th = [0u8; 11];
        r.read_exact(&mut th)?;
        let size = u32::from_be_bytes([0, th[1], th[2], th[3]]) as usize;
        let mut data = vec![0u8; size + 4]; // + PreviousTagSize
        r.read_exact(&mut data)?;
        let data = &data[..size];
        if th[0] & 0x1f != 9 || data.len() < 5 || data[0] & 0x0f != 7 {
            continue; // AVC video tags only
        }
        let key = data[0] >> 4 == 1;
        let body = &data[5..];
        match data[1] {
            0 => {
                let (cfg, lsz) = avcc_config(body)?;
                length_size = lsz;
                let mut q = m.lock().unwrap();
                if q.generation != generation {
                    return Ok(());
                }
                q.items.push_back((MSG_CONFIG, cfg));
                drop(q);
                c.notify_all();
            }
            1 => {
                let frame = annexb(body, length_size);
                let mut q = m.lock().unwrap();
                if q.generation != generation {
                    return Ok(());
                }
                let waiting = q.items.iter().filter(|(t, _)| is_frame(*t)).count();
                if waiting >= MAX_QUEUE {
                    q.items.retain(|(t, _)| !is_frame(*t));
                    q.dropped += waiting as u32;
                    q.wait_for_keyframe = true;
                }
                if q.wait_for_keyframe && !key {
                    q.dropped += 1;
                    continue;
                }
                q.wait_for_keyframe = false;
                q.items.push_back((if key { MSG_KEYFRAME } else { MSG_FRAME }, frame));
                drop(q);
                c.notify_all();
            }
            _ => {}
        }
    }
}

fn avcc_config(d: &[u8]) -> std::io::Result<(Vec<u8>, usize)> {
    let bad = || std::io::Error::other("corrupt AVC configuration");
    if d.len() < 7 {
        return Err(bad());
    }
    let lsz = (d[4] & 3) as usize + 1;
    let mut out = Vec::new();
    let mut i = 5;
    for group in 0..2 {
        let count = if group == 0 { d[i] & 0x1f } else { d[i] } as usize;
        i += 1;
        for _ in 0..count {
            let n = u16::from_be_bytes([*d.get(i).ok_or_else(bad)?, *d.get(i + 1).ok_or_else(bad)?]) as usize;
            i += 2;
            out.extend_from_slice(&[0, 0, 0, 1]);
            out.extend_from_slice(d.get(i..i + n).ok_or_else(bad)?);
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
        let end = (i + n).min(d.len());
        out.extend_from_slice(&[0, 0, 0, 1]);
        out.extend_from_slice(&d[i..end]);
        i = end;
    }
    out
}

fn send_frames(socket: &mut TcpStream, queue: &(Mutex<Queue>, Condvar)) -> std::io::Result<()> {
    let (m, c) = queue;
    loop {
        let (kind, data) = {
            let mut q = m.lock().unwrap();
            loop {
                if q.done {
                    return Ok(());
                }
                if let Some(x) = q.items.pop_front() {
                    break x;
                }
                q = c.wait(q).unwrap();
            }
        };
        let mut packet = Vec::with_capacity(data.len() + 5);
        packet.push(kind);
        packet.extend_from_slice(&(data.len() as u32).to_be_bytes());
        packet.extend_from_slice(&data);
        socket.write_all(&packet)?;
    }
}

/// Remembers what is held down, so keys are released when the connection drops.
#[derive(Default)]
struct Input {
    keys: HashSet<u16>,
    buttons: HashSet<u8>,
}

impl Input {
    fn release_all(&mut self) {
        for sc in std::mem::take(&mut self.keys) {
            key(sc, false);
        }
        for b in std::mem::take(&mut self.buttons) {
            mouse_button(b, false);
        }
    }
}

fn input_loop(
    socket: TcpStream,
    input: &mut Input,
    queue: &(Mutex<Queue>, Condvar),
    jobs: &std::sync::mpsc::Sender<Option<[u8; 4]>>,
) -> std::io::Result<()> {
    let mut r = BufReader::new(socket);
    let mut read = |n: usize| -> std::io::Result<Vec<u8>> {
        let mut b = vec![0u8; n];
        r.read_exact(&mut b)?;
        Ok(b)
    };
    loop {
        let kind = read(1)?[0];
        // If a UAC prompt or the lock screen came up, input goes to that desktop.
        desktop::sync_thread_desktop();
        match kind {
            IN_KEY => {
                let b = read(3)?;
                let sc = u16::from_be_bytes([b[0], b[1]]);
                let down = b[2] != 0;
                if down { input.keys.insert(sc) } else { input.keys.remove(&sc) };
                key(sc, down);
            }
            IN_MOUSE_MOVE => {
                let b = read(4)?;
                let dx = i16::from_be_bytes([b[0], b[1]]) as i32;
                let dy = i16::from_be_bytes([b[2], b[3]]) as i32;
                mouse(dx, dy, 0, MOUSEEVENTF_MOVE);
            }
            IN_MOUSE_BUTTON => {
                let b = read(2)?;
                let down = b[1] != 0;
                if down { input.buttons.insert(b[0]) } else { input.buttons.remove(&b[0]) };
                mouse_button(b[0], down);
            }
            IN_WHEEL => {
                let b = read(2)?;
                mouse(0, 0, i16::from_be_bytes([b[0], b[1]]) as i32, MOUSEEVENTF_WHEEL);
            }
            IN_TEXT => {
                let b = read(2)?;
                let text = read(u16::from_be_bytes([b[0], b[1]]) as usize)?;
                type_text(&String::from_utf8_lossy(&text));
            }
            IN_PING => {
                // Ping: the client's timestamp goes back through the video queue together with the dropped-frame
                // count, so the measured time includes queueing.
                let mut reply = read(8)?;
                let (m, c) = queue;
                let mut q = m.lock().unwrap();
                reply.extend_from_slice(&q.dropped.to_be_bytes());
                q.items.push_back((MSG_PONG, reply));
                drop(q);
                c.notify_all();
            }
            IN_QUALITY => {
                // Quality change (the client's automatic quality controller or a manual choice)
                let b = read(4)?;
                let _ = jobs.send(Some([b[0], b[1], b[2], b[3]]));
            }
            IN_NEXT_MONITOR => {
                let _ = jobs.send(None);
            }
            x => return Err(std::io::Error::other(format!("unknown message {x}"))),
        }
    }
}

fn send_input(inputs: &[INPUT]) {
    unsafe { SendInput(inputs.len() as u32, inputs.as_ptr(), size_of::<INPUT>() as i32) };
}

fn keyboard_input(vk: u16, scan: u16, flags: u32) -> INPUT {
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 { ki: KEYBDINPUT { wVk: vk, wScan: scan, dwFlags: flags, time: 0, dwExtraInfo: 0 } },
    }
}

/// `sc`: set-1 scancode; values of the form 0xE0xx are extended keys (arrows, right Ctrl and so on).
fn key(sc: u16, down: bool) {
    let mut flags = KEYEVENTF_SCANCODE;
    if sc & 0xff00 == 0xe000 {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    if !down {
        flags |= KEYEVENTF_KEYUP;
    }
    send_input(&[keyboard_input(0, sc & 0xff, flags)]);
}

fn type_text(text: &str) {
    let mut v = Vec::new();
    for unit in text.encode_utf16() {
        v.push(keyboard_input(0, unit, KEYEVENTF_UNICODE));
        v.push(keyboard_input(0, unit, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP));
    }
    send_input(&v);
}

fn mouse(dx: i32, dy: i32, data: i32, flags: u32) {
    send_input(&[INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 { mi: MOUSEINPUT { dx, dy, mouseData: data as u32, dwFlags: flags, time: 0, dwExtraInfo: 0 } },
    }]);
}

fn mouse_button(b: u8, down: bool) {
    let flags = match (b, down) {
        (0, true) => MOUSEEVENTF_LEFTDOWN,
        (0, false) => MOUSEEVENTF_LEFTUP,
        (1, true) => MOUSEEVENTF_RIGHTDOWN,
        (1, false) => MOUSEEVENTF_RIGHTUP,
        (2, true) => MOUSEEVENTF_MIDDLEDOWN,
        (2, false) => MOUSEEVENTF_MIDDLEUP,
        _ => return,
    };
    mouse(0, 0, 0, flags);
}
