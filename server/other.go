//go:build !windows

package main

import (
	"log"

	"golang.org/x/sys/unix"
)

// On Linux (a home server, or a cloud one) there's no tray icon or installer: run it with --headless,
// for example from systemd.

func needsInstalling() bool { return false }

func installHere(quiet bool) int {
	log.Print("--install is for Windows: on Linux, run it with --headless (for example from systemd)")
	return 1
}

func uninstallHere(quiet bool) int { return installHere(quiet) }

func openStatusPage(port int) {}

func showMessage(title, text string) { log.Printf("%s: %s", title, text) }

func keepAwake(engine *Engine, settings *Settings) {}

func runTray(server *Server) { <-server.quit }

func freeBytes(dir string) int64 {
	var stat unix.Statfs_t
	if unix.Statfs(dir, &stat) != nil {
		return -1
	}
	return int64(stat.Bavail) * int64(stat.Bsize)
}
