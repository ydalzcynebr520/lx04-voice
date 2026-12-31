# Windows PowerShell 5.1. Only the separately linked CLI may be run by this test.
$ErrorActionPreference = 'Stop'
$build = [IO.Path]::GetFullPath("$PSScriptRoot\build")
$root = Join-Path $build ("Install test " + [guid]::NewGuid().ToString('N'))
$release = Join-Path $root 'release'
$startup = Join-Path $root 'startup'
$saved = $env:LOCALAPPDATA,$env:TEMP,$env:TMP
$env:LOCALAPPDATA = $env:TEMP = $env:TMP = $root
. "$PSScriptRoot\artifacts\install.ps1" -NoOpenSettings
$bridgeName = 'lx04-test-mic.exe'
$updateName = 'Local\LX04MicTestUpdate'
$ownerName = 'Global\LX04MicTestOwner'
$daemonName = 'Local\LX04MicTestDaemon'
$markerName = 'Global\LX04MicTestNative.'
$stopName = 'Local\LX04MicTestStop'
$source = Join-Path $release $bridgeName
$app = Join-Path $release 'LX04Manager\data\bridge'
$installed = Join-Path $app $bridgeName
$link = Join-Path $startup 'LX04 Mic.lnk'
$manifest = Join-Path $release 'SHA256SUMS.txt'
$cablePresent = $true
$checks = 0

# Use a file-backed shortcut so atomic replacement, damage and readback are real.
function New-LXShell {
    $shell = [pscustomobject]@{}
    $shell | Add-Member ScriptMethod CreateShortcut {
        param($path)
        $item = [pscustomobject]@{ Path=$path; TargetPath=''; WorkingDirectory=''; Arguments='' }
        if ([IO.File]::Exists($path)) {
            $fields = [IO.File]::ReadAllLines($path)
            if ($fields.Length -ne 3) { throw 'Damaged test shortcut' }
            $item.TargetPath,$item.WorkingDirectory,$item.Arguments = $fields
        }
        $item | Add-Member ScriptMethod Save {
            [IO.File]::WriteAllLines($this.Path, [string[]]@($this.TargetPath,$this.WorkingDirectory,$this.Arguments))
        }
        return $item
    }
    return $shell
}
function Get-PnpDevice {
    if ($cablePresent) { [pscustomobject]@{ FriendlyName='CABLE Output (test)' } }
}
function Write-TestManifest {
    [IO.File]::WriteAllText($manifest,"$((Get-FileHash -LiteralPath $source).Hash)  $bridgeName")
}
function Assert-Test($Ok, $Message) {
    if (!$Ok) { throw "Failed: $Message" }
    $script:checks++
}
function Assert-Rejected($Operation, $Pattern) {
    try { Install-LXBridge $release $startup $Operation }
    catch {
        Assert-Test ($_.Exception.Message -match $Pattern) "unexpected rejection of $Operation - $($_.Exception.Message)"
        return
    }
    throw "Expected $Operation rejection: $Pattern"
}
function Get-TestState { Install-LXBridge $release $startup Status }
function Get-HealthyId([int]$Port = 38888) {
    $s = Get-TestState
    Assert-Test ($s.Ready -and $s.ProcessId -and $s.RunningPath -eq $installed -and $s.Port -eq $Port) 'daemon identity/port'
    return $s.ProcessId
}
function Wait-TestExit($Process) {
    Assert-Test ($Process.WaitForExit(3000) -and $Process.ExitCode -eq 0) 'cooperative exit'
    $Process.Dispose()
}

try {
    Assert-LXPath $root
    Assert-LXFree
    $null = [IO.Directory]::CreateDirectory($release)
    # Validate the unmodified production bytes as data only. Never start this image.
    & {
        $bridgeName = 'lx04-mic.exe'
        $stopName = 'Local\LX04MicNativeStop'
        $source = Join-Path $release $bridgeName
        [IO.File]::Copy("$build\$bridgeName",$source)
        Write-TestManifest
        Assert-Test ((Get-LXReleaseHash $source) -eq (Get-FileHash -LiteralPath "$build\$bridgeName").Hash) 'production SHA-256 and x64 PE'
        [IO.File]::Delete($source)
    }
    [IO.File]::Copy("$build\$bridgeName",$source)
    Write-TestManifest
    $s = Get-TestState
    Assert-Test ($s.ReleaseVerified -and !$s.Installed -and !$s.Ready -and !$s.Startup -and
        !(Test-Path -LiteralPath $app) -and !(Test-Path -LiteralPath $startup)) 'read-only status'
    Assert-Rejected Restart '未安装'
    $cablePresent = $false
    Assert-Rejected Install 'https://vb-audio.com/Cable/'
    $cablePresent = $true
    $bytes = [IO.File]::ReadAllBytes($source)
    $bytes[0] = 0
    [IO.File]::WriteAllBytes($source,$bytes)
    Write-TestManifest
    Assert-Rejected Install 'x64'
    [IO.File]::Copy("$build\$bridgeName",$source,$true)
    Write-TestManifest
    [IO.File]::AppendAllText($manifest,[Environment]::NewLine + [IO.File]::ReadAllText($manifest))
    Assert-Rejected Install 'SHA256SUMS'
    Write-TestManifest

    $junction = Join-Path $root 'redirect'
    $null = New-Item -ItemType Junction -Path $junction -Target $release
    try {
        $rejected = $false
        try { Install-LXBridge $release "$junction\child" Uninstall }
        catch { $rejected = $_.Exception.Message -match '重定向' }
        Assert-Test $rejected 'redirected ancestor'
    } finally { [IO.Directory]::Delete($junction) }

    $legacyDir = Join-Path $root 'LX04Mic'
    $null = [IO.Directory]::CreateDirectory($legacyDir)
    [IO.File]::Copy($source,"$legacyDir\$bridgeName")
    [IO.File]::WriteAllText("$legacyDir\control-peer-40001.txt",'192.0.2.5')
    [IO.File]::WriteAllText("$legacyDir\other.dat",'untouched')
    $null = [IO.Directory]::CreateDirectory($startup)
    $item = (New-LXShell).CreateShortcut($link)
    $item.TargetPath = "$legacyDir\$bridgeName"
    $item.WorkingDirectory = $legacyDir
    $item.Save()
    Install-LXBridge $release $startup
    Assert-Test ([IO.File]::ReadAllText("$app\control-peer-40001.txt") -eq '192.0.2.5' -and
        [IO.File]::Exists("$legacyDir\control-peer-40001.txt") -and ![IO.File]::Exists("$app\other.dat") -and
        [IO.Directory]::GetFileSystemEntries($startup).Length -eq 1) 'legacy import and startup staging'
    $first = Get-HealthyId
    $stamp = [IO.File]::GetLastWriteTimeUtc($installed)
    $original = (Get-FileHash -LiteralPath $installed).Hash
    $mutex = [Threading.Mutex]::new($false,$updateName)
    try {
        foreach ($op in 'Install','Restart','Uninstall') { Assert-Rejected $op '操作正在进行' }
        Assert-Test (Get-TestState).Updating 'read-only status under lock'
    } finally { $mutex.Dispose() }
    $good = [IO.File]::ReadAllBytes($link)
    foreach ($bad in 'broken',"`n$root`n`n","$root\other.exe`n$root`n`n") {
        [IO.File]::WriteAllText($link,$bad)
        foreach ($op in 'Install','Restart','Uninstall') {
            Assert-Rejected $op '同名启动项'
            Assert-Test ([IO.File]::ReadAllText($link) -ceq $bad -and (Get-HealthyId) -eq $first) "preserve link and daemon on $op"
        }
    }
    [IO.File]::WriteAllBytes($link,$good)
    [IO.File]::WriteAllText("$app\lx04-stage-22.tmp.bak",'old')
    Install-LXBridge $release $startup
    $s = Get-TestState
    Assert-Test ($s.Startup -and $s.Latest -and $s.Ready -and $s.ProcessId -eq $first -and
        [IO.File]::GetLastWriteTimeUtc($installed) -eq $stamp -and !(Test-Path "$app\lx04-stage-22.tmp.bak")) 'idempotency and link repair'

    [IO.File]::AppendAllText($source,'new version')
    Assert-Rejected Install 'SHA256SUMS'
    Assert-Test ((Get-HealthyId) -eq $first) 'invalid manifest stopped daemon'
    Write-TestManifest
    Assert-Rejected Restart '不一致'
    $old = Get-LXProcesses
    & {
        function Set-LXLink { throw 'injected shortcut failure' }
        Assert-Rejected Install 'injected shortcut failure.*已回滚'
    }
    Wait-TestExit $old
    $recovered = Get-HealthyId
    Assert-Test ($recovered -ne $first -and (Get-FileHash -LiteralPath $installed).Hash -eq $original -and
        (Get-TestState).Startup) 'rollback and recovery'
    $old = Get-LXProcesses
    Install-LXBridge $release $startup
    Wait-TestExit $old
    $upgraded = Get-HealthyId
    Assert-Test ($upgraded -ne $recovered -and (Get-TestState).Latest) 'upgrade'
    $item = (New-LXShell).CreateShortcut($link)
    $item.Arguments = '--port=40001'
    $item.WorkingDirectory = $root
    $item.Save()
    Install-LXBridge $release $startup
    $custom = Get-HealthyId 40001
    Assert-Test (Get-TestState).Startup 'link argument normalization'
    $old = Get-LXProcesses
    Install-LXBridge $release $startup Restart
    Wait-TestExit $old
    Assert-Test ((Get-HealthyId 40001) -ne $custom) 'explicit restart'
    [IO.File]::Delete($link)
    Install-LXBridge $release $startup Restart
    Assert-Test (!(Get-TestState).Startup) 'restart enabled a disabled login item'

    Stop-LXDaemon (Get-LXProcesses)
    foreach ($case in @(
        @{Port='40011'; CommandArgs='--port=40011 --peer 127.0.0.1 --no-audio --debounce 600 --linger=.8'},
        @{Port='adb'; CommandArgs="--transport adb --serial fixture --adb ""$build\test_native.exe"" --no-audio --linger 5"}
    )) {
        $null = Start-LXDaemon -Path $installed @case
        $before = Get-LXProcesses
        $oldHash = (Get-FileHash -LiteralPath $installed).Hash
        & {
            function Stop-LXDaemon($Process) { throw 'mock timeout' }
            Assert-Rejected Restart 'mock timeout.*退出中'
        }
        Assert-Test ((Test-LXReady $before $case.Port) -and (Get-FileHash -LiteralPath $installed).Hash -eq $oldHash) 'timeout preserves daemon'
        & {
            function Set-LXLink { throw 'no startup rollback' }
            Assert-Rejected Install 'no startup rollback.*已回滚.*监视器就绪'
        }
        Wait-TestExit $before
        $restored = Get-LXProcesses
        $launch = Get-LXLaunch $restored
        Assert-Test ($launch.Port -eq $case.Port -and $launch.CommandArgs -ceq $case.CommandArgs -and
            !(Test-Path -LiteralPath $link)) "full arguments recovered without shortcut [$($launch.CommandArgs)] [$($launch.Port)]"
        $originalStop = ${function:Stop-LXDaemon}
        & {
            function Stop-LXDaemon($Process) {
                & $originalStop $Process
                throw 'mock MIC_OFF unconfirmed'
            }
            Assert-Rejected Restart 'mock MIC_OFF unconfirmed.*监视器就绪'
        }
        Wait-TestExit $restored
        $restored = Get-LXProcesses
        Assert-Test ((Get-LXLaunch $restored).CommandArgs -ceq $case.CommandArgs) 'confirmed exit recovery'
        Stop-LXDaemon $restored
    }
    $null = Start-LXDaemon $installed 40001
    $before = Get-LXProcesses
    & {
        function Set-LXLink {
            [IO.File]::WriteAllText("$root\monitor-fault",'test')
            throw 'injected readiness failure'
        }
        try { Assert-Rejected Install 'injected readiness failure.*回滚未完成.*未验证监视器就绪' }
        finally { [IO.File]::Delete("$root\monitor-fault") }
    }
    Wait-TestExit $before
    Assert-LXFree
    $other = Join-Path $root $bridgeName
    [IO.File]::Copy($source,$other)
    $stranger = Start-Process -FilePath $other -WindowStyle Hidden -PassThru
    try {
        $clock = [Diagnostics.Stopwatch]::StartNew()
        while (!(Test-LXReady $stranger 38888)) {
            if ($stranger.WaitForExit(30) -or $clock.ElapsedMilliseconds -gt 5000) { throw 'fixture startup timeout' }
        }
        foreach ($op in 'Install','Restart','Uninstall') { Assert-Rejected $op '同名进程' }
        Assert-Test ((Test-LXReady $stranger 38888) -and [IO.File]::Exists($installed)) 'foreign daemon protection'
    } finally {
        if (!$stranger.HasExited -and (Test-LXDaemon $stranger)) {
            $request = Start-Process -FilePath $other -ArgumentList '--stop' -WindowStyle Hidden -PassThru
            Wait-TestExit $request
            Wait-TestExit $stranger
        }
    }

    Install-LXBridge $release $startup
    $old = Get-LXProcesses
    foreach ($name in 'lx04-stage-42.tmp','lx04-stage-2-42.tmp.bak','control-peer.txt',
        'control-peer-40001.txt.42.tmp','lx04-mic.log.old','last-error.txt') {
        [IO.File]::WriteAllText("$app\$name",'old')
    }
    [IO.File]::WriteAllText("$startup\LX04-stage-42-99.lnk",'old')
    [IO.File]::WriteAllText("$link.$('e' * 32).bak",'old')
    [IO.File]::WriteAllText("$startup\unrelated.lnk",'keep')
    [IO.File]::WriteAllText("$app\other.bak",'keep')
    [IO.File]::Delete($manifest)
    [IO.File]::Delete($source)
    $cablePresent = $false
    Install-LXBridge $release $startup Uninstall
    Wait-TestExit $old
    Assert-LXFree
    Assert-Test (([IO.Directory]::GetFileSystemEntries($app) -join '') -eq "$app\other.bak" -and
        [IO.Directory]::GetFileSystemEntries($startup).Length -eq 3 -and
        [IO.File]::Exists("$startup\unrelated.lnk") -and [IO.File]::Exists("$startup\LX04-stage-42-99.lnk") -and
        [IO.File]::Exists("$link.$('e' * 32).bak")) 'uninstall ownership'
    [IO.File]::Delete("$app\other.bak")
    Install-LXBridge $release $startup Uninstall
    Install-LXBridge $release $startup Uninstall
    Assert-Test (![IO.Directory]::Exists($app) -and ![IO.File]::Exists($link)) 'repeat uninstall'
    $item = (New-LXShell).CreateShortcut($link)
    $item.TargetPath = $other
    $item.Save()
    Assert-Rejected Uninstall '同名启动项'
    Assert-Test ((New-LXShell).CreateShortcut($link).TargetPath -eq $other) 'foreign shortcut protection'
    Write-Host "Installer lifecycle passed, checks=$checks"
} finally {
    try {
        foreach ($proc in [Diagnostics.Process]::GetProcessesByName('lx04-test-mic')) {
            if (!$proc.HasExited -and $proc.MainModule.FileName -eq $installed -and (Test-LXDaemon $proc)) {
                $null = $proc.Handle
                Stop-LXDaemon $proc
            }
        }
    } finally {
        $env:LOCALAPPDATA,$env:TEMP,$env:TMP = $saved
        if ([IO.Directory]::Exists($root)) {
            $dir = Get-Item -LiteralPath $root
            if ($dir.Parent.FullName -eq $build -and $dir.Name -match '^Install test [0-9a-f]{32}$' -and
                !($dir.Attributes -band [IO.FileAttributes]::ReparsePoint) -and !(Test-Path -LiteralPath "$root\redirect")) {
                Remove-Item -LiteralPath $dir.FullName -Recurse -Force
            }
        }
    }
}
