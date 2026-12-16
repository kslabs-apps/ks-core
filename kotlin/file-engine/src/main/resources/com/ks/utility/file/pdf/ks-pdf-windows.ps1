# The file engine's Windows PDF helper (specs/file-engine.md, "PDF").
# One long-lived Windows PowerShell 5.1 process (part of every Windows 10 and 11) per open
# document, started by the JVM with -EncodedCommand (so no script file and no execution policy is
# involved). It uses the OS's own renderer, Windows.Data.Pdf (WinRT); no PDF library.
# Protocol on stdin/stdout, bytes only (nothing else may reach stdout):
#   request:  "OPEN <maxPages> BYTES <length>" + LF, then <length> PDF bytes
#             "OPEN <maxPages> FILE <base64 of the UTF-8 path>" + LF
#             "RENDER <page, 0-based> <widthPx> <heightPx>" + LF
#   answer:   "R <code> <length>" + LF, then <length> bytes: the payload when code is 0, else a
#             UTF-8 message. OPEN answers "OK <pageCount>" LF then "<widthPt> <heightPt>" LF per
#             page; RENDER answers one PNG.
# Codes: 0 ok, 10 malformed, 11 password protected, 12 page out of range, 13 too many pages,
# 14 render failed, 15 Windows.Data.Pdf unavailable (the process ends after saying so).
# A closed stdin ends the process. Windows.Data.Pdf only rasterises: no PDF JavaScript, no link
# or launch action, no connection.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$stdin = [Console]::OpenStandardInput()
$stdout = [Console]::OpenStandardOutput()
$utf8 = New-Object System.Text.UTF8Encoding($false)
$culture = [System.Globalization.CultureInfo]::InvariantCulture

function Send([int]$code, [byte[]]$payload) {
    $head = [System.Text.Encoding]::ASCII.GetBytes("R $code $($payload.Length)`n")
    $stdout.Write($head, 0, $head.Length)
    if ($payload.Length -gt 0) { $stdout.Write($payload, 0, $payload.Length) }
    $stdout.Flush()
}

function SendText([int]$code, [string]$message) {
    Send $code ($utf8.GetBytes($message))
}

function Fail([int]$code, [string]$message) {
    throw "KSERR|$code|$message"
}

try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $null = [Windows.Data.Pdf.PdfDocument, Windows.Data.Pdf, ContentType = WindowsRuntime]
    $null = [Windows.Data.Pdf.PdfPageRenderOptions, Windows.Data.Pdf, ContentType = WindowsRuntime]
    $null = [Windows.Storage.Streams.InMemoryRandomAccessStream, Windows.Storage.Streams, ContentType = WindowsRuntime]
} catch {
    SendText 15 ("Windows.Data.Pdf is not available: " + $_.Exception.Message)
    exit 15
}

$extensions = [System.WindowsRuntimeSystemExtensions].GetMethods()
$asTaskOperation = $extensions | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
} | Select-Object -First 1
$asTaskAction = $extensions | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction'
} | Select-Object -First 1

function Await($operation, [Type]$resultType) {
    $task = $asTaskOperation.MakeGenericMethod($resultType).Invoke($null, @($operation))
    $null = $task.Wait(-1)
    $task.Result
}

function AwaitAction($action) {
    $task = $asTaskAction.Invoke($null, @($action))
    $null = $task.Wait(-1)
}

# One header line, without its LF; $null at the end of stdin.
function ReadLine {
    $text = New-Object System.Text.StringBuilder
    while ($true) {
        $b = $stdin.ReadByte()
        if ($b -lt 0) { return $null }
        if ($b -eq 10) { return $text.ToString() }
        if ($text.Length -ge 2048) { exit 2 }
        $null = $text.Append([char]$b)
    }
}

function ReadExact([int]$count) {
    $buffer = New-Object byte[] $count
    $offset = 0
    while ($offset -lt $count) {
        $n = $stdin.Read($buffer, $offset, $count - $offset)
        if ($n -le 0) { exit 3 }
        $offset += $n
    }
    , $buffer
}

$doc = $null
$source = $null
# Windows gives page sizes in device-independent pixels (1/96 inch); the protocol uses points.
$toPoints = 72.0 / 96.0

function Open-Document([int]$maxPages, [string]$kind, [string]$argument) {
    if ($null -ne $script:doc) { $script:doc = $null }
    if ($null -ne $script:source) { $script:source.Dispose(); $script:source = $null }
    try {
        if ($kind -eq 'BYTES') {
            $bytes = ReadExact ([int]$argument)
            $script:source = New-Object System.IO.MemoryStream(, $bytes)
        } else {
            $path = $utf8.GetString([Convert]::FromBase64String($argument))
            $script:source = New-Object System.IO.FileStream($path, [System.IO.FileMode]::Open,
                [System.IO.FileAccess]::Read, ([System.IO.FileShare]::ReadWrite -bor [System.IO.FileShare]::Delete))
        }
        $stream = [System.IO.WindowsRuntimeStreamExtensions]::AsRandomAccessStream($script:source)
    } catch {
        Fail 10 ("Could not read the PDF: " + $_.Exception.GetBaseException().Message)
    }
    try {
        $script:doc = Await ([Windows.Data.Pdf.PdfDocument]::LoadFromStreamAsync($stream)) ([Windows.Data.Pdf.PdfDocument])
    } catch {
        $base = $_.Exception.GetBaseException()
        # 0x8007052B: ERROR_WRONG_PASSWORD, the document needs a password.
        if ($base.HResult -eq -2147023573) { Fail 11 'The PDF needs a password.' }
        Fail 10 ("Not a readable PDF: " + $base.Message)
    }
    $count = [int]$script:doc.PageCount
    if ($count -le 0) { Fail 10 'The PDF has no pages.' }
    if ($count -gt $maxPages) { Fail 13 'The PDF has more pages than allowed.' }
    $text = New-Object System.Text.StringBuilder
    $null = $text.Append("OK $count`n")
    for ($i = 0; $i -lt $count; $i++) {
        $page = $script:doc.GetPage([uint32]$i)
        $size = $page.Size
        $null = $text.Append(($size.Width * $toPoints).ToString('0.000', $culture))
        $null = $text.Append(' ')
        $null = $text.Append(($size.Height * $toPoints).ToString('0.000', $culture))
        $null = $text.Append("`n")
        $page.Dispose()
    }
    SendText 0 $text.ToString()
}

function Render-Page([int]$index, [int]$width, [int]$height) {
    if ($null -eq $script:doc) { Fail 14 'No document is open.' }
    if ($index -lt 0 -or $index -ge [int]$script:doc.PageCount) { Fail 12 'No such page.' }
    if ($width -le 0 -or $height -le 0) { Fail 14 'Bad image size.' }
    try {
        $page = $script:doc.GetPage([uint32]$index)
        try {
            $options = New-Object Windows.Data.Pdf.PdfPageRenderOptions
            $options.DestinationWidth = [uint32]$width
            $options.DestinationHeight = [uint32]$height
            $png = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream
            # The default encoder of RenderToStreamAsync is PNG.
            AwaitAction ($page.RenderToStreamAsync($png, $options))
        } finally {
            $page.Dispose()
        }
        $read = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($png.GetInputStreamAt(0))
        $bytes = New-Object System.IO.MemoryStream
        $read.CopyTo($bytes)
        $png.Dispose()
        Send 0 ($bytes.ToArray())
    } catch {
        Fail 14 ("Could not render the page: " + $_.Exception.GetBaseException().Message)
    }
}

while ($true) {
    $line = ReadLine
    if ($null -eq $line) { break }
    $parts = $line.Split(' ')
    try {
        if ($parts[0] -eq 'OPEN' -and $parts.Length -eq 4) {
            Open-Document ([int]$parts[1]) $parts[2] $parts[3]
        } elseif ($parts[0] -eq 'RENDER' -and $parts.Length -eq 4) {
            Render-Page ([int]$parts[1]) ([int]$parts[2]) ([int]$parts[3])
        } else {
            exit 2
        }
    } catch {
        $message = $_.Exception.Message
        if ($message.StartsWith('KSERR|')) {
            $fields = $message.Split('|', 3)
            SendText ([int]$fields[1]) $fields[2]
        } else {
            SendText 14 ("Renderer error: " + $_.Exception.GetBaseException().Message)
        }
    }
}

# Stdin is closed: end the process at once. A normal exit runs the .NET shutdown, which on some
# machines crashes inside the WinRT PDF objects (exit code 0xC0000005 after a render, with a
# several-second Windows Error Reporting delay); nothing is left to flush or clean up.
[System.Diagnostics.Process]::GetCurrentProcess().Kill()
