# TapDesk

Control your Windows PC from an Android phone, with input that games actually accept.

Most mobile remote-desktop clients send keys as Unicode characters. Windows turns those into a virtual
`VK_PACKET` key that games ignore, and every key is pressed and released at once, so you cannot hold `W`
to walk. TapDesk sends real **scancodes** with separate press and release events, the same way a
desktop RDP client or a physical keyboard does.

## Features

- **Low-latency video:** the screen is captured with DXGI Desktop Duplication and encoded with NVENC
  (H.264), then decoded in hardware on the phone (MediaCodec, low-latency mode).
- **Game-friendly input:** on-screen keys (WASD, Shift, Ctrl, Space, Q/E/R/F/Z, 1-4, Esc, Tab, Enter, Alt)
  stay pressed as long as your finger is down, with keyboard-style auto-repeat. Mouse clicks are held
  long enough for games that poll input once per frame.
- **Laptop-style touchpad:** one finger moves the cursor, tap to click, double-tap to double-click,
  tap then tap-and-hold to drag or select text, two-finger tap for right click, two-finger scroll.
- **Adaptive quality:** the app measures ping and dropped frames and steps between five quality levels
  (2-20 Mbit/s, 720p or native, 30/60 fps). On mobile data it starts lower and stays at or below 10 Mbit/s.
- **Embedded Tailscale (optional):** the phone joins your tailnet by itself, so the Tailscale app is not
  needed on the phone. It does not use Android's VPN slot, so it works next to another VPN.
- **Runs as a Windows service:** the agent can run as SYSTEM, so you can click UAC prompts remotely, and it
  starts with Windows. It also switches to the secure desktop (UAC on the secure desktop, lock screen),
  but that path is still experimental.
- **Multiple monitors:** the "Screen" button cycles through monitors and moves the cursor there.
- **Direct LAN connection:** "Search network" finds PCs running TapDesk on the same Wi-Fi, no Tailscale needed.
- **English and Turkish:** the app, the agent and the install script follow the device or Windows display language.

## Requirements

- **PC:** Windows 10/11, an NVIDIA GPU (NVENC), and [ffmpeg](https://ffmpeg.org/) 6.0 or newer on `PATH`
  (it needs the `ddagrab` filter and `h264_nvenc`).
- **Phone:** Android 11 or newer, arm64.
- **Network:** [Tailscale](https://tailscale.com/) (recommended) or any network where the phone can reach the PC
  on TCP port 47800.

## Setup

### PC

Download `TapDesk-PC.zip` from [Releases](../../releases) and extract it, or build from source (below).

**As a service (recommended):** run `hizmet_kur.bat`. It asks for administrator rights and for the
password the phone will use, installs the `TapDesk` service and starts it. The log is written to
`%ProgramData%\TapDesk\tapdesk.log`. `hizmet_kaldir.bat` removes the service.

**Manually:** replace `DEGISTIR` in `baslat.bat` with a password and run it. It runs the agent as
administrator, which is needed to send input to games that run elevated.

Allow the agent through Windows Firewall on **private** networks (the Tailscale interface is private).
For direct connections on your home network, that network has to be private too, or you can allow
`tapdesk-host.exe` from the local subnet only (`New-NetFirewallRule -Direction Inbound -Program <path> -Action Allow -Profile Public -RemoteAddress LocalSubnet`).

### Phone

1. Install `TapDesk.apk` from [Releases](../../releases).
2. Enter the PC's address and the password. On the same Wi-Fi, **Search network** lists the PCs it finds;
   tap one to connect to it directly (your saved settings stay as they are). Otherwise use the PC's Tailscale IP (`100.x.y.z`).
3. To use embedded Tailscale, tick **"Connect with embedded Tailscale"** and sign in once with
   **"Sign in with Tailscale"**. The phone appears in your tailnet as `tapdesk-phone`.
4. Pick a quality level (**Auto** adapts to the connection) and tap **Connect**.

### Leaving an RDP session

If you were connected with Remote Desktop, run `konsola_gec.bat` before you disconnect. It moves the
session back to the physical console, so the screen stays unlocked and TapDesk can capture it.

## Security

- The stream itself is **not encrypted**; it relies on Tailscale (WireGuard) for that. Do not expose
  port 47800 to the internet.
- The password protects the connection against other devices on the same network. LAN discovery
  answers on UDP port 47800 with the PC's name and the TCP port. When installed as a
  service, the password is stored in the service's command line, which local users can read.

## How it works

```
Phone (Kotlin)                                PC (Rust agent)
 MediaCodec decoder  <── H.264 over TCP ──  ffmpeg ddagrab + h264_nvenc
 touchpad / keys     ── scancodes, mouse ─>  SendInput (KEYEVENTF_SCANCODE)
 quality controller  ── ping, quality ───>  restarts the encoder with new settings
 tsnet (Go, optional) ── userspace WireGuard ── tailnet
```

- `host/`: the PC agent in Rust. `main.rs` handles the protocol, the encoder and input;
  `hizmet.rs` is the Windows service; `masaustu.rs` follows the active desktop (normal, UAC, lock screen).
- `android/`: the Android app in Kotlin, with no third-party libraries.
- `android/tsbridge/`: a small Go wrapper around Tailscale's `tsnet`, built into `app/libs/tsbridge.aar`.

## Building

PC agent:

```powershell
cd host
cargo build --release
```

Android app (needs the Android SDK; set `sdk.dir` in `android/local.properties`):

```powershell
cd android
./gradlew assembleDebug
```

`app/libs/tsbridge.aar` is included. To rebuild it you need Go, `gomobile` and the Android NDK
(`ANDROID_HOME` and `ANDROID_NDK_HOME` set):

```powershell
cd android/tsbridge
gomobile bind -target=android/arm64 -androidapi 30 -javapkg com.tapdesk.ts -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o ../app/libs/tsbridge.aar .
```

## License

[MIT](LICENSE)
