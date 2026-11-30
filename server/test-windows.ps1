# The Windows-only parts of Seed Stream Server, on a GitHub Windows machine: install, the
# start-at-sign-in task, running, updating over itself, and removing. Plain ASCII: PowerShell 5.1.
#
#   powershell -ExecutionPolicy Bypass -File server\test-windows.ps1 -Exe <path to Seed-Stream-Server.exe>
param([Parameter(Mandatory = $true)][string]$Exe)
$ErrorActionPreference = 'Stop'
$home_ = Join-Path $env:USERPROFILE 'SeedStreamServer'
$installed = Join-Path $home_ 'SeedStreamServer.exe'
$failures = @()

function Check($name, $ok, $detail = '') {
    if ($ok) { Write-Host "PASS  $name  $detail" } else { Write-Host "FAIL  $name  $detail"; $script:failures += $name }
}

function Hello {
    try {
        $answer = Invoke-RestMethod -Uri 'http://127.0.0.1:8710/v1/api/hello' -TimeoutSec 3
        return $answer.data
    } catch {
        return $null
    }
}

function WaitRunning($seconds) {
    for ($i = 0; $i -lt $seconds; $i++) {
        $h = Hello
        if ($h -and $h.app -eq 'seed-stream-server') { return $h }
        Start-Sleep -Seconds 1
    }
    return $null
}

function Run($arguments) {
    $p = Start-Process -FilePath $Exe -ArgumentList $arguments -PassThru -Wait
    return $p.ExitCode
}

Check 'installs' ((Run @('--install', '--quiet')) -eq 0)
Check 'copies itself to the user folder (not AppData)' (Test-Path $installed) $installed
cmd.exe /c 'schtasks.exe /Query /TN "Seed Stream Server" >nul 2>&1'
Check 'makes the start-at-sign-in task' ($LASTEXITCODE -eq 0)
$links = @([Environment]::GetFolderPath('Desktop'), [Environment]::GetFolderPath('Programs')) |
    ForEach-Object { Join-Path $_ 'Seed Stream Server.lnk' } | Where-Object { Test-Path $_ }
Check 'makes the shortcuts' ($links.Count -eq 2) ($links -join ', ')

$running = WaitRunning 40
if (-not $running) {
    # A sign-in task can't start on a machine where nobody is signed in at a desktop, which GitHub's
    # Windows machines may be. Start the installed copy the way the task would, to test the rest.
    Write-Host 'The task did not start it here (no desktop session?): starting it directly.'
    Start-Process -FilePath $installed -ArgumentList '--autostart' -WorkingDirectory $home_
    $running = WaitRunning 40
}
Check 'runs on Windows and answers' ($null -ne $running) ($running | ConvertTo-Json -Compress)

if ($running) {
    $status = Invoke-RestMethod -Uri 'http://localhost:8710/local/status' -TimeoutSec 5
    Check 'its status page has a pairing code' ($status.code -match '^\d{6}$')
    Check 'it can measure the free disk space' ($status.free_bytes -gt 0) ("{0:N0} bytes free" -f $status.free_bytes)
    Check 'downloads go to Videos\Seed Stream' ($status.download_dir -like '*\Videos\Seed Stream') $status.download_dir
    Check 'it made the download folder' (Test-Path $status.download_dir)

    $before = $running.version
    Check 'installing again updates it' ((Run @('--install', '--quiet')) -eq 0)
    $again = WaitRunning 40
    if (-not $again) {
        Start-Process -FilePath $installed -ArgumentList '--autostart' -WorkingDirectory $home_
        $again = WaitRunning 40
    }
    Check 'and it runs again after the update' ($null -ne $again)
}

Check 'removes itself' ((Run @('--uninstall', '--quiet')) -eq 0)
Start-Sleep -Seconds 3
cmd.exe /c 'schtasks.exe /Query /TN "Seed Stream Server" >nul 2>&1'
Check 'the task is gone' ($LASTEXITCODE -ne 0)
Check 'it stopped' ($null -eq (Hello))

Write-Host '----- server.log -----'
Get-Content (Join-Path $home_ 'server.log') -ErrorAction SilentlyContinue | Select-Object -Last 25 | ForEach-Object { Write-Host $_ }
if ($failures.Count -gt 0) { throw "$($failures.Count) failed: $($failures -join '; ')" }
Write-Host 'All passed'
