# TestOnly CLI and a loopback responder. No Bluetooth, audio devices or installed services.
$ErrorActionPreference = 'Stop'
$build = Join-Path $PSScriptRoot 'build'
$root = Join-Path $build ('Lifecycle-' + [guid]::NewGuid().ToString('N'))
$null = [IO.Directory]::CreateDirectory($root)
$cli = Join-Path $root 'lx04-test-mic.exe'
Copy-Item -LiteralPath (Join-Path $build 'lx04-test-mic.exe') -Destination $cli
$env:LOCALAPPDATA = $env:TEMP = $env:TMP = $root
$busy = Join-Path $root 'capture-busy'
$fault = Join-Path $root 'monitor-fault'
$log = Join-Path $root 'lx04-mic.log'
$socket = [Net.Sockets.UdpClient]::new([Net.IPEndPoint]::new([Net.IPAddress]::Loopback,0))
$port = $socket.Client.LocalEndPoint.Port
$hmac = [Security.Cryptography.HMACSHA256]::new([byte[]]@())
$proc = $null
function Start-Fixture([string]$Options, [string]$Retry = '8') {
    if (Test-Path -LiteralPath $log) { [IO.File]::Delete($log) }
    [IO.File]::WriteAllText($busy,'1')
    $params = "--peer $([Net.IPAddress]::Loopback) --port $port --poll=5 --retry=$Retry $Options"
    $script:proc = Start-Process -FilePath $cli -ArgumentList $params -PassThru -WindowStyle Hidden -WorkingDirectory $root
}
function Send-Change {
    $event = [Threading.EventWaitHandle]::OpenExisting("Local\LX04MicTestChange.$($proc.Id)")
    try { $null = $event.Set() } finally { $event.Dispose() }
}
function Stop-Fixture {
    $event = [Threading.EventWaitHandle]::OpenExisting('Local\LX04MicTestStop')
    try { $null = $event.Set() } finally { $event.Dispose() }
}
function Wait-Exit {
    if (!$proc.WaitForExit(3500) -or $proc.ExitCode -ne 0 -or $socket.Available) { throw 'Unexpected exit or extra request' }
    $proc.Dispose()
    $script:proc = $null
}
function Read-Action([int]$Expected,[switch]$Drop,[int]$Timeout = 3500) {
    $socket.Client.ReceiveTimeout = $Timeout
    $peer = [Net.IPEndPoint]::new([Net.IPAddress]::Loopback,0)
    $data = $socket.Receive([ref]$peer)
    if ($data.Length -ne 37 -or $data[8] -ne $Expected -or ![Net.IPAddress]::IsLoopback($peer.Address)) {
        throw "Expected action $Expected, got $($data[8])"
    }
    $digest = $hmac.ComputeHash($data,0,21)
    if ([BitConverter]::ToString($digest,0,16) -ne [BitConverter]::ToString($data,21,16)) { throw 'Invalid request tag' }
    if ($Drop) { return [BitConverter]::ToString($data) }
    $reply = [byte[]]::new(38)
    [Array]::Copy($data,$reply,21)
    $reply[8] = $Expected + 128
    [Array]::Copy($hmac.ComputeHash($reply,0,22),0,$reply,22,16)
    $null = $socket.Send($reply,38,$peer)
}
function Assert-Trace([string]$Pattern) {
    $until = [DateTime]::UtcNow.AddSeconds(3)
    do {
        if ([IO.File]::Exists($log)) {
            $stream = [IO.File]::Open($log,'Open','Read',([IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete))
            $reader = [IO.StreamReader]::new($stream,[Text.Encoding]::UTF8)
            try { if ($reader.ReadToEnd() -match $Pattern) { return } } finally { $reader.Dispose() }
        }
        Start-Sleep -Milliseconds 25
    } while ([DateTime]::UtcNow -lt $until)
    throw "Missing trace $Pattern"
}
try {
    Start-Fixture '--no-audio --debounce=.1 --linger=.4'
    Read-Action 3
    Read-Action 1
    Assert-Trace '(?s)stage=detect elapsed_ms=\d+.*stage=control_ack elapsed_ms=\d+.*mic_on'
    [IO.File]::Delete($busy)
    Send-Change
    Start-Sleep -Milliseconds 180
    [IO.File]::WriteAllText($busy,'1')
    Send-Change
    Start-Sleep -Milliseconds 550
    if ($socket.Available) { throw 'Short idle caused OFF' }
    [IO.File]::WriteAllText($fault,'1')
    Send-Change
    Start-Sleep -Milliseconds 300
    [IO.File]::Delete($fault)
    Send-Change
    Start-Sleep -Milliseconds 150
    [IO.File]::Delete($busy)
    Send-Change
    Read-Action 2
    Assert-Trace 'mic_off \(idle\) stage=release elapsed_ms=\d+ off_ack=true'
    Stop-Fixture
    Wait-Exit

    Start-Fixture '--no-audio --debounce=0'
    Read-Action 3
    Read-Action 1
    Assert-Trace 'mic_on'
    [IO.File]::WriteAllText($fault,'1')
    $clock = [Diagnostics.Stopwatch]::StartNew()
    Send-Change
    Read-Action 2 -Timeout 7500
    if ($clock.ElapsedMilliseconds -lt 4900) { throw 'Unknown grace cut short' }
    Assert-Trace 'mic_off \(unknown_grace\)'
    Stop-Fixture
    Wait-Exit
    [IO.File]::Delete($fault)

    # A new client arrives while the previous OFF is still unconfirmed. Do
    # not rediscover or send another ON until the pinned OFF retry succeeds.
    Start-Fixture '--no-audio --debounce=0' -Retry '.25'
    Read-Action 3
    Read-Action 1
    Assert-Trace 'mic_on'
    [IO.File]::Delete($busy)
    Send-Change
    $one = Read-Action 2 -Drop
    [IO.File]::WriteAllText($busy,'1')
    Send-Change
    if ((Read-Action 2 -Drop) -ne $one -or (Read-Action 2 -Drop) -ne $one) { throw 'OFF retry changed packet' }
    Assert-Trace 'mic_off \(idle\) pending stage=release elapsed_ms=\d+ off_ack=false'
    Read-Action 2
    Assert-Trace 'mic_off \(idle\) stage=release elapsed_ms=\d+ off_ack=true'
    Read-Action 3
    Read-Action 1
    Stop-Fixture
    Read-Action 2
    Wait-Exit

    foreach ($reason in 'link','startup','stop','lost') {
        if ($reason -eq 'startup') { [IO.File]::WriteAllText("$root\fail-start",'1') }
        Start-Fixture '--debounce=0'
        Read-Action 3
        if ($reason -eq 'stop') {
            $null = Read-Action 1 -Drop
            Stop-Fixture
        } elseif ($reason -eq 'lost') {
            $one = Read-Action 1 -Drop
            if ((Read-Action 1 -Drop) -ne $one -or (Read-Action 1 -Drop) -ne $one) { throw 'Retry changed packet' }
        } else { Read-Action 1 }
        Read-Action 2
        $expected = if ($reason -eq 'lost') { 'startup' } else { $reason }
        Assert-Trace "mic_off \($expected\).*off_ack=true"
        if ($reason -ne 'stop') { Stop-Fixture }
        Wait-Exit
        [IO.File]::Delete("$root\fail-start")
    }
    Start-Fixture '--no-audio --debounce=0'
    $null = Read-Action 3 -Drop
    [IO.File]::Delete($busy)
    Send-Change
    Read-Action 3
    Start-Sleep -Milliseconds 250
    Stop-Fixture
    Wait-Exit
    Write-Host 'Lifecycle passed: debounce/linger, monitor grace, link, start failure, stop during ON, lost ACK, pending OFF before reactivation, stale discovery'
} finally {
    if ($proc -and !$proc.HasExited) { $proc.Kill(); $proc.WaitForExit() }
    $socket.Dispose()
    $hmac.Dispose()
    $dir = Get-Item -LiteralPath $root
    if ($dir.Parent.FullName -eq $build -and $dir.Name -match '^Lifecycle-[0-9a-f]{32}$' -and
        !($dir.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        Remove-Item -LiteralPath $dir.FullName -Recurse -Force
    }
}
