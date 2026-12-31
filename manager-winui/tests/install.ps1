# Run in a fresh Windows PowerShell process after build.ps1 -Test.
$ErrorActionPreference = 'Stop'
$work = [IO.Path]::GetFullPath("$PSScriptRoot\..\build\test")
$artifacts = [IO.Path]::GetFullPath("$PSScriptRoot\..\pc\artifacts")
$env:Path = "$work\pc\artifacts\LX04Manager;$env:Path"
$root = Join-Path $work ("Install fixture " + [guid]::NewGuid().ToString('N'))
$env:LOCALAPPDATA = $root
$env:TEMP = $env:TMP = $root
$release = Join-Path $root 'release'
$startup = Join-Path $root 'startup'
$null = [IO.Directory]::CreateDirectory($release)
. "$artifacts\install.ps1" -NoOpenSettings
$bridgeName = 'lx04-mgr-fixture.exe'
$updateName = 'Local\LX04ManagerFixtureUpdate'
$ownerName = 'Local\LX04ManagerFixtureOwner'
$daemonName = 'Local\LX04ManagerFixtureDaemon'
$markerName = 'Local\LX04ManagerFixturePid.'
$stopName = 'Local\LX04ManagerFixtureStop'
$source = Join-Path $release $bridgeName
$app = Join-Path $release 'LX04Manager\data\bridge'
$installed = Join-Path $app $bridgeName
$link = Join-Path $startup 'LX04 Mic.lnk'
$shell = New-Object -ComObject WScript.Shell
$arguments = ''
$cablePresent = $false
function Get-PnpDevice { if ($cablePresent) { [pscustomobject]@{ FriendlyName = 'CABLE Output (fixture)' } } }
function Write-FixtureManifest {
    Set-Content -LiteralPath "$release\SHA256SUMS.txt" -Encoding Ascii -Value "$((Get-FileHash -LiteralPath $source).Hash)  $bridgeName"
}
function Assert-InstallRejected {
    try { Install-LXBridge $release $startup }
    catch { Write-Host "Expected refusal - $($_.Exception.Message)"; return }
    throw 'Unexpected success'
}
function Get-FixturePID {
    $running = @(Get-LXProcesses)
    if ($running.Count -ne 1 -or !(Test-LXReady $running[0] 38888)) { throw 'Expected one healthy fixture' }
    return $running[0].Id
}
try {
    Assert-LXFree
    [IO.File]::Copy("$work\service_fixture.exe",$source)
    Write-FixtureManifest
    Assert-InstallRejected
    $cablePresent = $true
    $mutex = [Threading.Mutex]::new($false,$updateName)
    try { Assert-InstallRejected } finally { $mutex.Dispose() }
    Install-LXBridge $release $startup
    $first = Get-FixturePID
    if (!(Test-LXLink $link)) { throw 'Shortcut not verified' }
    $stamp = (Get-Item -LiteralPath $installed).LastWriteTimeUtc
    [IO.File]::WriteAllText("$app\lx04-stage-22.tmp.bak",'old')
    [IO.File]::WriteAllText("$app\other.bak",'keep')
    [IO.File]::WriteAllText($link,'bad link')
    Assert-InstallRejected
    if ((Get-FixturePID) -ne $first -or [IO.File]::ReadAllText($link) -ne 'bad link') { throw 'Damaged link lost' }
    [IO.File]::Delete($link)
    Install-LXBridge $release $startup
    if ((Get-FixturePID) -ne $first -or !(Test-LXLink $link) -or (Get-Item $installed).LastWriteTimeUtc -ne $stamp -or
        (Test-Path "$app\lx04-stage-22.tmp.bak") -or !(Test-Path "$app\other.bak")) { throw 'Idempotency or link repair failed' }
    $original = (Get-FileHash -LiteralPath $installed).Hash
    [IO.File]::AppendAllText($source,'new release')
    Assert-InstallRejected
    if ((Get-FixturePID) -ne $first) { throw 'Invalid release interrupted daemon' }
    Write-FixtureManifest
    & {
        function Set-LXLink { throw 'Injected shortcut failure' }
        Assert-InstallRejected
    }
    if ((Get-FileHash -LiteralPath $installed).Hash -ne $original -or (Get-FixturePID) -eq $first -or
        [IO.File]::ReadAllText("$root\stopped.txt") -eq '') { throw 'Rollback failed' }
    $previous = Get-FixturePID
    Install-LXBridge $release $startup
    if ((Get-FixturePID) -eq $previous -or [IO.File]::ReadAllText("$root\stopped.txt") -ne "$previous" -or
        (Get-FileHash -LiteralPath $installed).Hash -ne (Get-FileHash -LiteralPath $source).Hash) { throw 'Upgrade failed' }
    $custom = $shell.CreateShortcut($link)
    $custom.Arguments = '--port 40001'
    $custom.WorkingDirectory = $root
    $custom.Save()
    $arguments = '--port 40001'
    Install-LXBridge $release $startup
    $live = Get-LXProcesses
    if (!(Test-LXReady $live 40001) -or !(Test-LXLink $link)) { throw 'Custom port or working directory lost' }
    Stop-LXDaemon $live
    $other = Join-Path $root $bridgeName
    [IO.File]::Copy($source,$other)
    $stranger = Start-Process -FilePath $other -WindowStyle Hidden -PassThru
    try {
        # Establish readiness before checking that the installer leaves this exact process alone.
        $readyTimer = [Diagnostics.Stopwatch]::StartNew()
        while (!(Test-LXReady $stranger 38888)) {
            if ($stranger.WaitForExit(50)) { throw "Foreign fixture exited before readiness ($($stranger.ExitCode))" }
            if ($readyTimer.ElapsedMilliseconds -ge 10000) { throw 'Foreign fixture did not become ready' }
        }
        Assert-InstallRejected
        if (!(Test-LXReady $stranger 38888)) { throw 'Unrelated process disturbed' }
    } finally {
        if (!$stranger.HasExited) {
            $request = Start-Process -FilePath $other -ArgumentList '--stop' -WindowStyle Hidden -PassThru
            if (!$request.WaitForExit(5000) -or !$stranger.WaitForExit(5000)) { throw 'Fixture shutdown failed' }
        }
    }
    Write-Host 'Installer fixture passed: VB-CABLE, locking, hashes, shortcut repair, no restart, rollback, cooperative upgrade, unrelated path'
} finally {
    foreach ($p in [Diagnostics.Process]::GetProcessesByName('lx04-mgr-fixture')) {
        if ($p.MainModule.FileName -eq $installed -and (Test-LXDaemon $p)) { Stop-LXDaemon $p }
    }
    $dir = Get-Item -LiteralPath $root
    if ($dir.Parent.FullName -eq $work -and $dir.Name -match '^Install fixture [0-9a-f]{32}$' -and
        !($dir.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        Remove-Item -LiteralPath $dir.FullName -Recurse -Force
    }
}
