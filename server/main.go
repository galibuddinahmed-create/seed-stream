// Seed Stream Server: the Seed Stream phone app's library on your own PC. It downloads torrents to
// this PC, keeps them, and streams them to paired phones (on the same Wi-Fi, or through Tailscale).
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"syscall"
	"time"
)

const appID = "seed-stream-server"

// Set by the build: -ldflags "-X main.version=1.0.N"
var version = "dev"

// Whether the PC is being kept awake right now (shown on the status page).
var keptAwake atomic.Bool

func init() {
	// The tray icon must run on the program's first thread on Windows.
	runtime.LockOSThread()
}

func main() {
	install := flag.Bool("install", false, "install or update on this PC")
	uninstall := flag.Bool("uninstall", false, "remove from this PC (downloads and settings stay)")
	quiet := flag.Bool("quiet", false, "with --install: don't ask, don't open the status page")
	autostart := flag.Bool("autostart", false, "started at sign-in: stay quiet")
	headless := flag.Bool("headless", false, "no tray icon or installing: for servers")
	flag.Parse()

	home := homeDir()
	if err := os.MkdirAll(home, 0o755); err != nil {
		fatal("Can't create " + home + ": " + err.Error())
	}
	startLog(home)

	if *uninstall {
		os.Exit(uninstallHere(*quiet))
	}
	if !*headless && (*install || needsInstalling()) {
		os.Exit(installHere(*quiet))
	}

	settings, err := loadSettings(home)
	if err != nil {
		fatal(err.Error())
	}
	c := settings.Get()
	listener, err := net.Listen("tcp", fmt.Sprintf(":%d", c.Port))
	if err != nil {
		if running(c.Port) {
			// Already running: someone double-clicked the shortcut, so show it to them.
			if !*autostart && !*headless {
				openStatusPage(c.Port)
			}
			return
		}
		fatal(fmt.Sprintf("Port %d is used by another program, so Seed Stream Server can't start.", c.Port))
	}

	engine, err := newEngine(home, c.DownloadDir, false)
	if err != nil {
		fatal(err.Error())
	}
	server := &Server{settings: settings, engine: engine, quit: make(chan struct{})}
	go func() {
		if err := http.Serve(listener, server.routes()); err != nil {
			log.Printf("web server stopped: %v", err)
		}
	}()
	go answerDiscovery(c.Port+1, settings)
	go keepAwake(engine, settings)
	log.Printf("Seed Stream Server %s started: %s, downloads in %s", version, strings.Join(addresses(c.Port), ", "), c.DownloadDir)

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-stop
		server.Quit()
	}()

	if *headless {
		<-server.quit
	} else {
		if !*autostart {
			go func() {
				time.Sleep(time.Second)
				openStatusPage(c.Port)
			}()
		}
		runTray(server) // returns once Quit is chosen
	}
	log.Print("stopping")
	engine.Close()
}

// running says whether our own server already answers on this port.
func running(port int) bool {
	client := http.Client{Timeout: 3 * time.Second}
	resp, err := client.Get(fmt.Sprintf("http://127.0.0.1:%d/v1/api/hello", port))
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	var answer struct {
		Data struct {
			App string `json:"app"`
		} `json:"data"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 4096)).Decode(&answer)
	return answer.Data.App == appID
}

// askToQuit stops a running copy (before an update), and waits until it has gone.
func askToQuit(port int) {
	if !running(port) {
		return
	}
	request, _ := http.NewRequest(http.MethodPost, fmt.Sprintf("http://localhost:%d/local/quit", port), nil)
	request.Header.Set("X-Seed-Stream", "1")
	if resp, err := (&http.Client{Timeout: 3 * time.Second}).Do(request); err == nil {
		resp.Body.Close()
	}
	for i := 0; i < 40 && running(port); i++ {
		time.Sleep(250 * time.Millisecond)
	}
	time.Sleep(time.Second) // let it finish closing its files
}

func startLog(home string) {
	path := filepath.Join(home, "server.log")
	if info, err := os.Stat(path); err == nil && info.Size() > 5<<20 {
		_ = os.Rename(path, path+".old")
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	log.SetOutput(io.MultiWriter(file, os.Stderr))
	log.SetFlags(log.LstdFlags)
}

func fatal(message string) {
	log.Print(message)
	showMessage("Seed Stream Server", message)
	os.Exit(1)
}

func isAbs(dir string) bool { return filepath.IsAbs(dir) }

func mkdirAll(dir string) error {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	probe := filepath.Join(dir, ".seed-stream-check")
	if err := os.WriteFile(probe, []byte("ok"), 0o600); err != nil {
		return err
	}
	return os.Remove(probe)
}
