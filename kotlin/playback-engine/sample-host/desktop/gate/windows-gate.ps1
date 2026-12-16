# The Windows device gate (specs/playback-contract.md, "Device gate before a tag"), for
#   node scripts/win-test.mjs run-ui-task kotlin/playback-engine/sample-host/desktop/gate/windows-gate.ps1 'C:\ks-windows-test\playback\status.txt' 600 -- -App 'C:\ks-windows-test\playback\app' -Fixtures 'C:\ks-windows-test\playback\fixtures' -Vlc 'C:\ks-windows-test\playback\vlc' -Script 'C:\ks-windows-test\playback\windows.script'
# Nothing is installed on the laptop and no development tool is needed: -App is a jpackage app-image of the
# gate harness (sample-host/desktop, DEV identity "KS Playback Gate DEV") that carries its own Java runtime,
# built by CI on a Windows runner (see "Device gate before a tag"), copied under C:\ks-windows-test\playback.
#   -App      the app-image folder (KSPlaybackGate.exe and its runtime)
#   -Fixtures the folder tools/playback-fixtures.sh made (hdr10.mp4, sdr-faststart.mp4)
#   -Vlc      a libVLC folder with libvlc.dll and plugins\ (the bundled one: build\vlc-resources)
#   -Script   gate\windows.script
# Writes the status file by the contract: UTF-8, last line {"runId":"<id>","result":"PASS"|"FAIL"}; the log is kept beside it.
# Touches nothing outside C:\ks-windows-test\playback and %TEMP%: no installed app, no KS StreamFlix Server.
param(
    [Parameter(Mandatory = $true)][string]$RunId,
    [Parameter(Mandatory = $true)][string]$StatusFile,
    [Parameter(Mandatory = $true)][string]$App,
    [Parameter(Mandatory = $true)][string]$Fixtures,
    [Parameter(Mandatory = $true)][string]$Vlc,
    [Parameter(Mandatory = $true)][string]$Script
)
$ErrorActionPreference = 'Stop'
$result = 'FAIL'
$log = [System.IO.Path]::ChangeExtension($StatusFile, 'log')
try {
    $exe = Join-Path $App 'KSPlaybackGate.exe'
    foreach ($p in @($exe, $Fixtures, $Vlc, $Script)) { if (-not (Test-Path $p)) { throw "missing: $p" } }
    $work = Join-Path $env:TEMP "ks-gate-$RunId"
    New-Item -ItemType Directory -Force -Path $work | Out-Null
    $env:KS_FIXTURES = $Fixtures
    $env:KS_REAL_VLC = $Vlc
    $env:KS_GATE_RESOURCES = $work
    $env:JAIPLAYER_SCRIPT = $Script
    $env:JAIPLAYER_PERF = '1'
    # The window is the gate's: it needs this interactive session.
    $p = Start-Process -FilePath $exe -WorkingDirectory $work -PassThru -Wait -NoNewWindow `
        -RedirectStandardOutput $log -RedirectStandardError ($log + '.err')
    $text = Get-Content -Raw $log
    if ($p.ExitCode -eq 0 -and $text -match 'GATE RESULT PASS') { $result = 'PASS' }
} catch {
    Add-Content -Path $log -Value ("GATE FAIL script: " + $_)
}
$tmp = $StatusFile + '.tmp'
$line = '{"runId":"' + $RunId + '","result":"' + $result + '"}'
[System.IO.File]::WriteAllText($tmp, "windows playback gate`n" + $line + "`n", (New-Object System.Text.UTF8Encoding($false)))
Move-Item -Force -Path $tmp -Destination $StatusFile
if ($result -eq 'PASS') { exit 0 } else { exit 1 }
