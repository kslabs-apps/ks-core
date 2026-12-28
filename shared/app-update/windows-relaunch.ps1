# The Windows update, one file for Kotlin and Rust (specs/app-update.md, "How each platform installs").
# The app puts three lines before this text and runs the whole as one -EncodedCommand of a hidden,
# detached powershell.exe, so no path is ever pasted into a command line:
#   $AppPid    = the app's process id
#   $Installer = the downloaded .msi or .exe, already marked as from the internet (zone 3)
#   $App       = the program to start again ('' to start nothing)
# 1. Wait for the app to end, so no file the installer replaces is in use (at most 60 s).
# 2. Run the installer visibly (msiexec /i for an .msi, its own window, nothing silent) and wait for it.
# 3. On success (0 or 3010), remove any previous failure marker; on cancel (1602) or failure,
#    write failed-install.json with reason and exit code so the app can report it.
# 4. Start the app again from the same path whether the installer succeeded, was cancelled, or failed.
$ErrorActionPreference = 'Stop'
if (-not (Get-Variable -Name Failed -ErrorAction SilentlyContinue)) { $Failed = '' }
if (-not (Get-Variable -Name Version -ErrorAction SilentlyContinue)) { $Version = '' }
try {
    $running = [System.Diagnostics.Process]::GetProcessById([int]$AppPid)
    [void]$running.WaitForExit(60000)
} catch {
}
$code = -1
try {
    $info = New-Object System.Diagnostics.ProcessStartInfo
    $info.UseShellExecute = $true
    if ($Installer.EndsWith('.msi', [System.StringComparison]::OrdinalIgnoreCase)) {
        $info.FileName = [System.IO.Path]::Combine($env:SystemRoot, 'System32', 'msiexec.exe')
        $info.Arguments = '/i ' + [char]34 + $Installer + [char]34
    } else {
        $info.FileName = $Installer
    }
    $installing = [System.Diagnostics.Process]::Start($info)
    $installing.WaitForExit()
    $code = $installing.ExitCode
} catch {
    $code = -1
}
if ($Failed -eq '') {
    $baseDir = if ($env:LOCALAPPDATA) { $env:LOCALAPPDATA } elseif ($env:TEMP) { $env:TEMP } else { '' }
    if ($baseDir -ne '' -and $App -ne '') {
        $appKey = [System.IO.Path]::GetFileNameWithoutExtension($App) -replace '[^A-Za-z0-9._-]', '_'
        $Failed = [System.IO.Path]::Combine($baseDir, 'KS-Suite', 'updates', $appKey, 'failed-install.json')
    }
}
if ($code -eq 0 -or $code -eq 3010) {
    if ($Failed -ne '' -and (Test-Path -LiteralPath $Failed)) {
        Remove-Item -LiteralPath $Failed -Force -ErrorAction SilentlyContinue
    }
} else {
    $reason = if ($code -eq 1602) { 'cancelled' } else { 'failed' }
    if ($Failed -ne '') {
        $tmp = $Failed + '.' + $PID + '.tmp'
        try {
            $failDir = [System.IO.Path]::GetDirectoryName($Failed)
            if ($failDir -ne '' -and -not (Test-Path -LiteralPath $failDir)) {
                [void][System.IO.Directory]::CreateDirectory($failDir)
            }
            $at = [DateTime]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ssZ')
            $safeVer = ($Version -replace '[^A-Za-z0-9._+-]', '_')
            $json = '{"reason":"' + $reason + '","code":' + $code + ',"at":"' + $at + '","version":"' + $safeVer + '"}'
            [System.IO.File]::WriteAllText($tmp, $json, (New-Object System.Text.UTF8Encoding $false))
            Move-Item -LiteralPath $tmp -Destination $Failed -Force
        } catch {
            Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue
        }
    }
}
if ($App -ne '') {
    $again = New-Object System.Diagnostics.ProcessStartInfo
    $again.FileName = $App
    $again.WorkingDirectory = [System.IO.Path]::GetDirectoryName($App)
    $again.UseShellExecute = $true
    [void][System.Diagnostics.Process]::Start($again)
}
exit $code
