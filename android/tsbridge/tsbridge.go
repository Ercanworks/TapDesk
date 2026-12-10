// Package tsbridge embeds a Tailscale node in the TapDesk Android app.
// It opens no VPN (userspace network stack); connections are handed over through a local TCP tunnel.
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
	_ "tailscale.com/feature/androidbin" // network interfaces, DNS and certificates on Android
	"tailscale.com/tsnet"
)

var (
	mu  sync.Mutex
	srv *tsnet.Server
)

func server() *tsnet.Server {
	mu.Lock()
	defer mu.Unlock()
	return srv
}

// Start starts the embedded node. dir: app folder where its state is kept.
// It can be called more than once; if the node is already running it does nothing.
func Start(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return nil
	}
	envknob.SetNoLogsNoSupport() // do not upload logs to Tailscale
	// On Android the default log folder cannot be found (panic); use the app folder.
	logs := filepath.Join(dir, "logs")
	if err := os.MkdirAll(logs, 0700); err != nil {
		return err
	}
	os.Setenv("TS_LOGS_DIR", logs)
	s := &tsnet.Server{Dir: dir, Hostname: hostname, Logf: func(string, ...any) {}}
	if err := s.Start(); err != nil {
		return err
	}
	srv = s
	return nil
}

// Status returns the node state: "Running", "NeedsLogin <login URL>", "Starting" and so on.
func Status() string {
	s := server()
	if s == nil {
		return "Stopped"
	}
	lc, err := s.LocalClient()
	if err != nil {
		return "Error " + err.Error()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		return "Error " + err.Error()
	}
	if st.AuthURL != "" {
		return st.BackendState + " " + st.AuthURL
	}
	return st.BackendState
}

// Tunnel connects to target ("name-or-100.x.y.z:port") over the tailnet, then opens a single-connection
// listener on 127.0.0.1 and returns its port. The app connects to that port; data is copied both ways.
func Tunnel(target string) (int, error) {
	s := server()
	if s == nil {
		return 0, errors.New("Tailscale is not started")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	remote, err := s.Dial(ctx, "tcp", target)
	if err != nil {
		return 0, err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		remote.Close()
		return 0, err
	}
	go func() {
		defer ln.Close()
		ln.(*net.TCPListener).SetDeadline(time.Now().Add(15 * time.Second))
		local, err := ln.Accept()
		if err != nil {
			remote.Close()
			return
		}
		go func() {
			io.Copy(remote, local)
			remote.Close()
		}()
		io.Copy(local, remote)
		local.Close()
	}()
	return ln.Addr().(*net.TCPAddr).Port, nil
}
