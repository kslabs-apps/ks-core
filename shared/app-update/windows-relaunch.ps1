# The Windows update, one file for Kotlin and Rust (specs/app-update.md, "How each platform installs").
# The app puts three lines before this text and runs the whole as one -EncodedCommand of a hidden,
# detached powershell.exe, so no path is ever pasted into a command line:
#   $AppPid    = the app's process id
#   $Installer = the downloaded .msi or .exe, already marked as from the internet (zone 3)
#   $App       = the program to start again ('' to start nothing)
# 1. Wait for the app to end, so no file the installer replaces is in use (at most 60 s).
# 2. Run the installer visibly (msiexec /i for an .msi, its own window, nothing silent) and wait for it.
# 3. Start the app again from the same path, only when the installer exited with 0 or 3010
#    (done, a restart needed later). Any other code, 1602 (cancelled) among them, starts nothing.
$ErrorActionPreference = 'Stop'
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
if ($App -ne '' -and ($code -eq 0 -or $code -eq 3010)) {
    $again = New-Object System.Diagnostics.ProcessStartInfo
    $again.FileName = $App
    $again.WorkingDirectory = [System.IO.Path]::GetDirectoryName($App)
    $again.UseShellExecute = $true
    [void][System.Diagnostics.Process]::Start($again)
}
exit $code
