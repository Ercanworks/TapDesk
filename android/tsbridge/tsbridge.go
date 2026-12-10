// Package tsbridge, TapDesk Android uygulamasına gömülü bir Tailscale cihazı sağlar.
// VPN açmaz (kullanıcı alanı ağ yığını); bağlantılar yerel bir TCP tüneli üzerinden verilir.
package tsbridge

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"

	"tailscale.com/envknob"
	_ "tailscale.com/feature/androidbin" // Android'de ağ arayüzleri, DNS ve sertifikalar
	"tailscale.com/tsnet"
)

var (
	mu  sync.Mutex
	srv *tsnet.Server
)

func sunucu() *tsnet.Server {
	mu.Lock()
	defer mu.Unlock()
	return srv
}

// Baslat gömülü cihazı başlatır. dir: durumun saklanacağı uygulama klasörü.
// Birden fazla çağrılabilir; cihaz zaten çalışıyorsa bir şey yapmaz.
func Baslat(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return nil
	}
	envknob.SetNoLogsNoSupport() // Tailscale sunucularına günlük gönderme
	// Android'de varsayılan günlük klasörü bulunamıyor (panic); uygulama klasörünü ver.
	gunluk := filepath.Join(dir, "logs")
	if err := os.MkdirAll(gunluk, 0700); err != nil {
		return err
	}
	os.Setenv("TS_LOGS_DIR", gunluk)
	s := &tsnet.Server{Dir: dir, Hostname: hostname, Logf: func(string, ...any) {}}
	if err := s.Start(); err != nil {
		return err
	}
	srv = s
	return nil
}

// Durum cihazın durumunu döndürür: "Running", "NeedsLogin <giriş adresi>", "Starting" vb.
func Durum() string {
	s := sunucu()
	if s == nil {
		return "Stopped"
	}
	lc, err := s.LocalClient()
	if err != nil {
		return "Error " + err.Error()
	}
	ctx, iptal := context.WithTimeout(context.Background(), 3*time.Second)
	defer iptal()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		return "Error " + err.Error()
	}
	if st.AuthURL != "" {
		return st.BackendState + " " + st.AuthURL
	}
	return st.BackendState
}

// Tunel hedefe ("ad-ya-da-100.x.y.z:port") tailnet üzerinden bağlanır, sonra 127.0.0.1 üzerinde
// tek bağlantılık bir dinleyici açıp portunu döndürür. Uygulama o porta bağlanır, veri iki yöne aktarılır.
func Tunel(hedef string) (int, error) {
	s := sunucu()
	if s == nil {
		return 0, errors.New("Tailscale başlatılmadı")
	}
	ctx, iptal := context.WithTimeout(context.Background(), 15*time.Second)
	defer iptal()
	uzak, err := s.Dial(ctx, "tcp", hedef)
	if err != nil {
		return 0, err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		uzak.Close()
		return 0, err
	}
	go func() {
		defer ln.Close()
		ln.(*net.TCPListener).SetDeadline(time.Now().Add(15 * time.Second))
		yerel, err := ln.Accept()
		if err != nil {
			uzak.Close()
			return
		}
		go func() {
			io.Copy(uzak, yerel)
			uzak.Close()
		}()
		io.Copy(yerel, uzak)
		yerel.Close()
	}()
	return ln.Addr().(*net.TCPAddr).Port, nil
}
