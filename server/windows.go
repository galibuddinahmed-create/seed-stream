//go:build windows

package main

import (
	"fmt"
	"log"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"fyne.io/systray"
	"golang.org/x/sys/windows"
)

const taskName = "Seed Stream Server"

func installDir() string    { return homeDir() }
func installedExe() string  { return filepath.Join(installDir(), "SeedStreamServer.exe") }
func hidden() *syscall.SysProcAttr {
	return &syscall.SysProcAttr{HideWindow: true, CreationFlags: windows.CREATE_NO_WINDOW}
}

// needsInstalling: this copy was started from somewhere else (Downloads, say), so it installs itself.
func needsInstalling() bool {
	self, err := os.Executable()
	if err != nil {
		return false
	}
	return !strings.EqualFold(filepath.Clean(self), filepath.Clean(installedExe()))
}

func installHere(quiet bool) int {
	self, err := os.Executable()
	if err != nil {
		fatal("Can't find this program's own file: " + err.Error())
	}
	update := fileExists(installedExe())
	if !quiet {
		question := "Install Seed Stream Server on this PC?\n\n" +
			"It keeps your Seed Stream library on this PC: it downloads what you add on your phone, keeps it, " +
			"and streams it to your phone. It runs in the background (look for the blue play icon by the clock) " +
			"and starts by itself when you sign in to Windows.\n\n" +
			"Downloads go to your Videos folder, in \"Seed Stream\"."
		if update {
			question = "Update Seed Stream Server on this PC to version " + version + "?\n\nYour library and paired phones stay."
		}
		if !ask("Seed Stream Server", question) {
			return 1
		}
	}

	settings, err := loadSettings(installDir())
	if err != nil {
		fatal(err.Error())
	}
	askToQuit(settings.Get().Port)
	if err := copyWithRetries(self, installedExe()); err != nil {
		showMessage("Seed Stream Server", "Couldn't install: "+err.Error())
		return 3
	}
	if err := setAutostart(); err != nil {
		log.Printf("couldn't set it to start at sign-in: %v", err)
	}
	createShortcuts()
	if update {
		log.Printf("updated to %s", version)
	} else {
		log.Printf("installed %s", version)
	}

	// Through Task Scheduler, so it runs on its own rather than as a child of the installer.
	if exec.Command("schtasks.exe", "/Run", "/TN", taskName).Run() != nil {
		start := exec.Command(installedExe(), "--autostart")
		start.SysProcAttr = hidden()
		_ = start.Start()
	}
	if !quiet {
		port := settings.Get().Port
		for i := 0; i < 60 && !running(port); i++ {
			time.Sleep(250 * time.Millisecond)
		}
		openStatusPage(port)
	}
	return 0
}

func uninstallHere(quiet bool) int {
	if !quiet && !ask("Seed Stream Server", "Remove Seed Stream Server from this PC?\n\n"+
		"Your phone won't reach this PC's library any more. The downloaded videos and settings stay in their folders.") {
		return 1
	}
	if settings, err := loadSettings(installDir()); err == nil {
		askToQuit(settings.Get().Port)
	}
	_ = exec.Command("schtasks.exe", "/Delete", "/TN", taskName, "/F").Run()
	runPowerShell(`foreach ($f in [Environment]::GetFolderPath('Desktop'), [Environment]::GetFolderPath('Programs')) {
  Remove-Item -LiteralPath (Join-Path $f 'Seed Stream Server.lnk') -ErrorAction SilentlyContinue }`)
	log.Print("removed from this PC")
	if !quiet {
		showMessage("Seed Stream Server", "Seed Stream Server was removed. Its folder is "+installDir()+".")
	}
	return 0
}

func copyWithRetries(from, to string) error {
	if err := os.MkdirAll(filepath.Dir(to), 0o755); err != nil {
		return err
	}
	data, err := os.ReadFile(from)
	if err != nil {
		return err
	}
	for attempt := 1; ; attempt++ {
		err = os.WriteFile(to, data, 0o755)
		if err == nil || attempt >= 20 {
			return err
		}
		time.Sleep(500 * time.Millisecond) // the old copy is still closing
	}
}

// setAutostart makes a Task Scheduler task that starts it at sign-in. No administrator rights
// needed, and not a registry Run key or Startup folder (the Claude app's AppData writes are virtualised).
func setAutostart() error {
	who, err := user.Current()
	if err != nil {
		return err
	}
	escape := func(s string) string {
		return strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", `"`, "&quot;").Replace(s)
	}
	xml := `<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo><Description>Starts Seed Stream Server when you sign in: your Seed Stream library on this PC.</Description></RegistrationInfo>
  <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>` + escape(who.Username) + `</UserId><Delay>PT15S</Delay></LogonTrigger></Triggers>
  <Principals><Principal id="Author"><UserId>` + escape(who.Username) + `</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings><StopOnIdleEnd>false</StopOnIdleEnd><RestartOnIdle>false</RestartOnIdle></IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>5</Priority>
  </Settings>
  <Actions Context="Author"><Exec><Command>` + escape(installedExe()) + `</Command><Arguments>--autostart</Arguments><WorkingDirectory>` + escape(installDir()) + `</WorkingDirectory></Exec></Actions>
</Task>
`
	file := filepath.Join(installDir(), "task.xml")
	if err := os.WriteFile(file, utf16File(xml), 0o600); err != nil {
		return err
	}
	defer os.Remove(file)
	command := exec.Command("schtasks.exe", "/Create", "/TN", taskName, "/XML", file, "/F")
	command.SysProcAttr = hidden()
	if out, err := command.CombinedOutput(); err != nil {
		return fmt.Errorf("%v: %s", err, strings.TrimSpace(string(out)))
	}
	return nil
}

func utf16File(text string) []byte {
	units := windows.StringToUTF16(strings.ReplaceAll(text, "\n", "\r\n"))
	out := []byte{0xFF, 0xFE} // byte order mark
	for _, u := range units[:len(units)-1] {
		out = append(out, byte(u), byte(u>>8))
	}
	return out
}

// "Seed Stream Server" shortcuts on the desktop and in the Start menu open the status page.
func createShortcuts() {
	target := strings.ReplaceAll(installedExe(), "'", "''")
	folder := strings.ReplaceAll(installDir(), "'", "''")
	runPowerShell(`$shell = New-Object -ComObject WScript.Shell
foreach ($f in [Environment]::GetFolderPath('Desktop'), [Environment]::GetFolderPath('Programs')) {
  if (-not $f -or -not (Test-Path -LiteralPath $f)) { continue }
  $link = $shell.CreateShortcut((Join-Path $f 'Seed Stream Server.lnk'))
  $link.TargetPath = '` + target + `'
  $link.WorkingDirectory = '` + folder + `'
  $link.Description = 'Your Seed Stream library on this PC'
  $link.Save()
}`)
}

func runPowerShell(script string) {
	command := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
	command.SysProcAttr = hidden()
	if out, err := command.CombinedOutput(); err != nil {
		log.Printf("powershell: %v: %s", err, strings.TrimSpace(string(out)))
	}
}

func fileExists(path string) bool {
	_, err := os.Stat(path)
	return err == nil
}

func openStatusPage(port int) {
	url := fmt.Sprintf("http://localhost:%d/", port)
	command := exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", url)
	_ = command.Start()
}

// ---------------------------------------------------------------- dialogs

var (
	user32         = windows.NewLazySystemDLL("user32.dll")
	messageBox     = user32.NewProc("MessageBoxW")
	kernel32       = windows.NewLazySystemDLL("kernel32.dll")
	executionState = kernel32.NewProc("SetThreadExecutionState")
)

const (
	mbYesNo       = 0x4
	mbInformation = 0x40
	mbQuestion    = 0x20
	idYes         = 6
)

func box(title, text string, flags uintptr) uintptr {
	t, _ := windows.UTF16PtrFromString(title)
	m, _ := windows.UTF16PtrFromString(text)
	result, _, _ := messageBox.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), flags)
	return result
}

func showMessage(title, text string) { box(title, text, mbInformation) }

func ask(title, text string) bool { return box(title, text, mbYesNo|mbQuestion) == idYes }

// ---------------------------------------------------------------- staying awake

const (
	esContinuous     = 0x80000000
	esSystemRequired = 0x00000001
)

// keepAwake stops Windows sleeping while something downloads or streams (or always, if chosen
// on the status page). The screen can still turn off, and closing a laptop's lid still sleeps it.
func keepAwake(engine *Engine, settings *Settings) {
	// The request belongs to the thread that makes it, so one thread makes them all.
	requests := make(chan bool)
	go func() {
		runtimeLock()
		for awake := range requests {
			flags := uintptr(esContinuous)
			if awake {
				flags |= esSystemRequired
			}
			executionState.Call(flags)
		}
	}()
	last := false
	requests <- false
	for {
		want := settings.Get().AlwaysAwake || engine.Busy()
		if want != last {
			requests <- want
			last = want
			keptAwake.Store(want)
			log.Printf("keeping the PC awake: %v", want)
		}
		time.Sleep(20 * time.Second)
	}
}

// ---------------------------------------------------------------- space

func freeBytes(dir string) int64 {
	path, err := windows.UTF16PtrFromString(dir)
	if err != nil {
		return -1
	}
	var free, total, totalFree uint64
	if windows.GetDiskFreeSpaceEx(path, &free, &total, &totalFree) != nil {
		return -1
	}
	return int64(free)
}

// ---------------------------------------------------------------- tray icon

func runTray(server *Server) {
	systray.Run(func() {
		systray.SetIcon(trayIcon())
		systray.SetTooltip("Seed Stream Server")
		status := systray.AddMenuItem("Seed Stream Server is running", "")
		status.Disable()
		code := systray.AddMenuItem("Pairing code: "+server.settings.Code(), "Type this into Seed Stream on your phone")
		code.Disable()
		open := systray.AddMenuItem("Open Seed Stream Server", "Your library, paired phones and settings")
		systray.AddSeparator()
		quit := systray.AddMenuItem("Quit", "Stop the server until you sign in again")
		go func() {
			ticker := time.NewTicker(5 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-open.ClickedCh:
					openStatusPage(server.settings.Get().Port)
				case <-quit.ClickedCh:
					server.Quit()
				case <-ticker.C:
					code.SetTitle("Pairing code: " + server.settings.Code())
					phones := len(server.settings.Get().Devices)
					status.SetTitle(fmt.Sprintf("Running · %d phone(s) paired", phones))
				case <-server.quit:
					systray.Quit()
					return
				}
			}
		}()
	}, func() {})
}
