# Windows PowerShell 5.1. Keep these names in sync with bridge.hpp and the manager.
[CmdletBinding(DefaultParameterSetName='Install')]
param(
    [Parameter(ParameterSetName='Uninstall')][switch]$Uninstall,
    [Parameter(ParameterSetName='Restart')][switch]$Restart,
    [Parameter(ParameterSetName='Status')][switch]$Status,
    [switch]$NoOpenSettings
)
$ErrorActionPreference = 'Stop'
$bridgeName = 'lx04-mic.exe'
$updateName = 'Global\LX04MicBridgeUpdate'
$ownerName = 'Global\LX04MicBridgeOwner'
$daemonName = 'Local\LX04MicBridgeDaemon'
$markerName = 'Global\LX04MicNative.'
$stopName = 'Local\LX04MicNativeStop'
$sessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId
$cableHelp = '未检测到可用的 VB-CABLE。请从 https://vb-audio.com/Cable/ 获取驱动，解压后以管理员身份运行 VBCABLE_Setup_x64.exe，重启电脑后重试。'

function Test-LXCable {
    try {
        $endpoint = Get-PnpDevice -Class AudioEndpoint -Status OK -ErrorAction SilentlyContinue |
            Where-Object FriendlyName -Like 'CABLE Output*' | Select-Object -First 1
        return [bool]$endpoint
    } catch { return $false }
}

function Test-LXMutex([string]$Name) {
    $handle = $null
    try { return [Threading.Mutex]::TryOpenExisting($Name, [ref]$handle) }
    finally { if ($handle) { $handle.Dispose() } }
}
function Assert-LXPath([string]$Path) {
    if ($Path -notmatch '^[a-z]:\\' -or [IO.Path]::GetFullPath($Path) -ne $Path) {
        throw "需要规范的本地绝对路径 $Path"
    }
    # Inspect every ancestor, including junctions above a not-yet-created leaf.
    for ($part = $Path; $part; $part = [IO.Path]::GetDirectoryName($part)) {
        try { $attrs = [IO.File]::GetAttributes($part) }
        catch [IO.FileNotFoundException], [IO.DirectoryNotFoundException] { continue }
        if ($attrs -band [IO.FileAttributes]::ReparsePoint) { throw "拒绝重定向路径 $part" }
    }
}
function Get-LXReleaseHash([string]$Source) {
    $manifest = Join-Path ([IO.Path]::GetDirectoryName($Source)) 'SHA256SUMS.txt'
    Assert-LXPath $manifest
    $entries = @(Get-Content -LiteralPath $manifest -Encoding ASCII | Where-Object {
        $_ -match ('^[0-9a-f]{64}  ' + [regex]::Escape($bridgeName) + '$')
    })
    if ($entries.Count -ne 1 -or (Get-FileHash -LiteralPath $Source).Hash -ne $entries[0].Substring(0,64)) {
        throw '缺少唯一的桥接校验记录或文件与 SHA256SUMS.txt 不符。'
    }
    $bytes = [IO.File]::ReadAllBytes($Source)
    if ($bytes.Length -lt 64) { throw '桥接文件缺少 PE 头。' }
    $pe = [BitConverter]::ToInt32($bytes,60)
    if ($pe -lt 64 -or $pe -gt $bytes.Length-26 -or
        [BitConverter]::ToUInt16($bytes,0) -ne 0x5a4d -or [BitConverter]::ToUInt32($bytes,$pe) -ne 0x4550 -or
        [BitConverter]::ToUInt16($bytes,$pe+4) -ne 0x8664 -or [BitConverter]::ToUInt16($bytes,$pe+24) -ne 0x20b -or
        ![Text.Encoding]::Unicode.GetString($bytes).Contains($stopName)) {
        throw '需要原生 x64 桥接产物。'
    }
    return $entries[0].Substring(0,64)
}
function Get-LXProcesses {
    foreach ($process in [Diagnostics.Process]::GetProcessesByName([IO.Path]::GetFileNameWithoutExtension($bridgeName))) {
        if ($process.HasExited) { continue }
        # Bind this Process object to the original OS handle before inspecting or waiting.
        $null = $process.Handle
        if ($process.SessionId -ne $sessionId -or
            $process.MainModule.FileName -notin $installed,$source) {
            if ($legacy -and $process.MainModule.FileName -eq $legacy) {
                throw "旧版桥接 PID $($process.Id) 仍在运行，已保留。请正常退出后重新安装到 $app"
            }
            throw "其他会话或路径不明的同名进程 PID $($process.Id)，未执行停止。"
        }
        $process
    }
}
function Test-LXDaemon($Process, $Signal = $null) {
    $own = !$Signal
    try {
        if ($own -and ![Threading.EventWaitHandle]::TryOpenExisting($stopName, [ref]$Signal)) { return $false }
        return !$Signal.WaitOne(0) -and (Test-LXMutex "$markerName$($Process.Id)") -and
            (Test-LXMutex $ownerName) -and (Test-LXMutex $daemonName) -and !$Process.HasExited
    } finally { if ($own -and $Signal) { $Signal.Dispose() } }
}
function Test-LXReady($Process, [string]$Port) {
    return (Test-LXMutex "$stopName.Ready.$($Process.Id).$Port") -and (Test-LXDaemon $Process)
}
function Assert-LXFree {
    $signal = $null
    try {
        if (@(Get-LXProcesses).Count -or (Test-LXMutex $ownerName) -or (Test-LXMutex $daemonName) -or
            [Threading.EventWaitHandle]::TryOpenExisting($stopName, [ref]$signal)) {
            throw '桥接或其他麦克风任务仍在运行，请稍后重试。'
        }
    } finally { if ($signal) { $signal.Dispose() } }
}
function Stop-LXDaemon($Process) {
    # Pin the same event used by --stop before rechecking the process. Never launch an
    # unverified executable during removal, or reopen the event after a respawn.
    $signal = $null
    try {
        if (![Threading.EventWaitHandle]::TryOpenExisting($stopName, [ref]$signal) -or
            $Process.SessionId -ne $sessionId -or $Process.MainModule.FileName -notin $installed,$source -or
            !(Test-LXDaemon $Process $signal)) {
            throw '无法确认原生后台实例，请先手动退出旧程序或等待临时任务结束。'
        }
        if (!$signal.Set()) { throw '桥接未接受停止请求，未强制结束。' }
    } finally { if ($signal) { $signal.Dispose() } }
    if (!$Process.WaitForExit(15000)) { throw '等待原生桥接退出超时，未强制结束。' }
    if ($Process.ExitCode -ne 0) { throw "原生桥接异常退出，退出码 $($Process.ExitCode)，请检查 MIC_OFF 与最近错误。" }
    Assert-LXFree
}
function Get-LXLaunch($Process) {
    # Keep the raw arguments, including quoting. The Ready marker must agree with the parsed destination.
    $path = $Process.MainModule.FileName
    $cmd = (Get-CimInstance Win32_Process -Filter "ProcessId=$($Process.Id)" -Property CommandLine -ErrorAction Stop).CommandLine
    if (!$cmd -or $cmd -notmatch ('^"?' + [regex]::Escape($path) + '"?(?:\s+(.*))?$')) {
        throw '无法验证原进程命令行，已保留原实例。'
    }
    $raw = ([string]$Matches[1]).Trim()
    $ready = '38888'
    $adb = $false
    $rest = $raw.Trim()
    while ($rest) {
        if ($rest -cmatch '^--no-audio(?:\s+|$)') {
            $rest = $rest.Substring($Matches[0].Length)
            continue
        }
        if ($rest -cnotmatch '^--(transport|port|adb|serial|peer|poll|retry|debounce|linger)(?:=|\s+)("[^"]+"|[^\s"]+)(?:\s+|$)') {
            throw '无法完整还原启动参数，已保留原实例。'
        }
        $rest = $rest.Substring($Matches[0].Length)
        $value = $Matches[2].Trim('"')
        if ($Matches[1] -eq 'transport') { $adb = $value -eq 'adb' }
        if ($Matches[1] -eq 'port') { $ready = [string][int]$value }
        if ($Matches[1] -eq 'adb' -and $value -notmatch '^[a-z]:\\') { throw 'ADB 相对路径无法可靠还原，已保留原实例。' }
    }
    if ($adb) { $ready = 'adb' }
    if ($Process.HasExited -or !(Test-LXReady $Process $ready)) { throw '无法确认原进程参数和就绪状态，已保留原实例。' }
    return @{ Path=$path; Port=$ready; CommandArgs=$raw }
}
function Start-LXDaemon([string]$Path, [string]$Port, [string]$CommandArgs) {
    Assert-LXFree
    $options = @{ FilePath = $Path; WorkingDirectory = [IO.Path]::GetDirectoryName($Path); WindowStyle = 'Hidden'; PassThru = $true }
    if ($PSBoundParameters.ContainsKey('CommandArgs')) {
        if ($CommandArgs) { $options.ArgumentList = $CommandArgs }
    } elseif ($Port -ne 38888) { $options.ArgumentList = "--port $Port" }
    $started = Start-Process @options
    $null = $started.Handle
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $delay = 30
    try {
        do {
            if ($started.WaitForExit($delay)) { throw "桥接提前退出，退出码 $($started.ExitCode)" }
            $delay = [Math]::Min(250, $delay * 2)
            if (Test-LXReady $started $Port) {
                $live = @(Get-LXProcesses)
                if ($live.Count -eq 1 -and $live[0].Id -eq $started.Id -and $live[0].MainModule.FileName -eq $Path -and
                    !$started.WaitForExit(100) -and (Test-LXReady $started $Port)) { return $started }
            }
        } while ($timer.ElapsedMilliseconds -lt 10000)
        throw "桥接 PID $($started.Id) 已启动但未验证监视器就绪，预期 $Port。"
    } catch {
        if (Test-LXDaemon $started) { Stop-LXDaemon $started }
        throw
    }
}
function Assert-LXLinkUnchanged {
    Assert-LXPath $link
    if ([IO.File]::Exists($link) -ne $hasLink -or
        ($hasLink -and (Get-FileHash -LiteralPath $link).Hash -ne $linkHash)) {
        throw "启动项在操作期间已变化，已保留 $link"
    }
}
function Test-LXLink([string]$Path) {
    if (![IO.File]::Exists($Path)) { return $false }
    try {
        $item = $shell.CreateShortcut($Path)
        return $item.TargetPath -eq $installed -and $item.WorkingDirectory -eq $app -and $item.Arguments -ceq $arguments
    } catch { return $false }
}
function New-LXShell { New-Object -ComObject WScript.Shell }
function Set-LXLink {
    Assert-LXPath $link
    Assert-LXLinkUnchanged
    if (Test-LXLink $link) { return }
    $tmp = Join-Path $app ("LX04-stage-" + [guid]::NewGuid().ToString('N') + '.lnk')
    Assert-LXPath $tmp
    if ((Test-Path -LiteralPath $tmp) -or (Test-Path -LiteralPath $linkBackup)) { throw '快捷方式暂存文件已存在。' }
    try {
        $item = $shell.CreateShortcut($tmp)
        $item.TargetPath = $installed
        $item.WorkingDirectory = $app
        $item.Arguments = $arguments
        $item.Save()
        if (!(Test-LXLink $tmp)) { throw '启动快捷方式验证失败。' }
        Assert-LXLinkUnchanged
        $sameVolume = [IO.Path]::GetPathRoot($tmp) -eq [IO.Path]::GetPathRoot($link)
        $newHash = (Get-FileHash -LiteralPath $tmp).Hash
        if ($sameVolume) {
            if ($hasLink) { [IO.File]::Replace($tmp,$link,$linkBackup) }
            else { [IO.File]::Move($tmp,$link) }
        } else {
            # Startup may be on a different drive. Only the final .lnk belongs there.
            if ($hasLink) {
                [IO.File]::Copy($link,$linkBackup)
                if ((Get-FileHash -LiteralPath $linkBackup).Hash -ne $linkHash) { throw '启动项备份校验失败。' }
            }
            Assert-LXLinkUnchanged
            try { [IO.File]::Copy($tmp,$link,$hasLink) }
            catch { throw "跨卷写入启动项失败，请核对 $link 和备份 $linkBackup。$_" }
        }
        if (!(Test-LXLink $link)) {
            if ((Get-FileHash -LiteralPath $link).Hash -ne $newHash) { throw "启动项已变化，请核对 $link 和备份 $linkBackup" }
            if ($hasLink) {
                if ($sameVolume) { [IO.File]::Replace($linkBackup,$link,$tmp) }
                else { [IO.File]::Copy($linkBackup,$link,$true) }
                Assert-LXLinkUnchanged
            } else { [IO.File]::Delete($link) }
            throw '启动快捷方式回读失败，已还原。'
        }
    } finally { [IO.File]::Delete($tmp) }
}

function Import-LXBridgeData {
    if (!$legacy -or ![IO.File]::Exists($legacy)) { return }
    Assert-LXPath $legacy
    if ((Get-FileHash -LiteralPath $legacy).Hash -ne '69E68F74AF1738220310607DA04B7330A56C4B8E9237CDC802268D053376A4D4' -and
        ![Text.Encoding]::Unicode.GetString([IO.File]::ReadAllBytes($legacy)).Contains($stopName)) { return }
    $dir = [IO.Path]::GetDirectoryName($legacy)
    foreach ($entry in Get-ChildItem -LiteralPath $dir -File) {
        if ($entry.Name -cnotmatch '^(lx04-mic\.log(\.old)?|last-error\.txt|control-peer(-[0-9]{1,5})?\.txt)$') { continue }
        $to = Join-Path $app $entry.Name
        if (Test-Path -LiteralPath $to) { continue }
        Assert-LXPath $entry.FullName
        $tmp = Join-Path $app ("lx04-import-" + [guid]::NewGuid().ToString('N') + '.tmp')
        [IO.File]::Copy($entry.FullName,$tmp)
        try {
            if ((Get-FileHash -LiteralPath $tmp).Hash -ne (Get-FileHash -LiteralPath $entry.FullName).Hash) {
                throw '旧桥接数据已变化，请重试。'
            }
            [IO.File]::Move($tmp,$to)
        } finally { [IO.File]::Delete($tmp) }
    }
    Write-Host "已导入缺失的桥接日志和地址缓存，旧版文件保留在 $dir"
}
function Remove-LXFiles([switch]$All) {
    # These directories can contain user data. Never recurse or remove a wildcard match.
    Assert-LXPath $app
    if (![IO.Directory]::Exists($app)) { return }
    foreach ($file in Get-ChildItem -LiteralPath $app -Force -File) {
        $owned = $file.Name -match '^lx04-stage-[0-9]+(-[0-9]+)?\.tmp(\.bak)?$'
        if ($All) {
            $owned = $owned -or $file.Name -in $bridgeName,'lx04-mic.log','lx04-mic.log.old','last-error.txt' -or
                $file.Name -match '^control-peer(-[0-9]{1,5})?\.txt(\.[0-9]+(\.[0-9]+)?\.tmp)?$'
        }
        if (!$owned) { continue }
        if ($file.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "拒绝重定向路径 $($file.FullName)" }
        [IO.File]::Delete($file.FullName)
    }
    if ($All -and [IO.Directory]::Exists($app)) {
        if ([IO.Directory]::GetFileSystemEntries($app).Length) { Write-Warning "目录内还有其他文件，已保留 $app" }
        else { [IO.Directory]::Delete($app) }
    }
}

function Install-LXBridge([string]$Release, [string]$Startup,
        [ValidateSet('Install','Uninstall','Restart','Status')][string]$Action = 'Install') {
    $app = Join-Path $release 'LX04Manager\data\bridge'
    $legacy = if ($env:LOCALAPPDATA -match '^[a-z]:\\') { Join-Path $env:LOCALAPPDATA "LX04Mic\$bridgeName" }
    $source = Join-Path $release $bridgeName
    $installed = Join-Path $app $bridgeName
    $link = Join-Path $startup 'LX04 Mic.lnk'
    $linkBackup = Join-Path $app ("LX04-link-" + [guid]::NewGuid().ToString('N') + '.bak')
    $stage = Join-Path $app "lx04-stage-$PID-$([DateTime]::UtcNow.Ticks).tmp"
    $backup = "$stage.bak"
    $created = $false
    $staged = $false
    $lock = $null
    try {
        if ($Action -ne 'Status') {
            $lock = [Threading.Mutex]::new($false,$updateName,[ref]$created)
            if (!$created) { throw '已有安装或服务操作正在进行。' }
        }
        foreach ($path in $source,$installed,$link) { Assert-LXPath $path }
        if ($source -eq $installed -or $startup -eq $app -or [IO.Directory]::Exists($link) -or
            [IO.Directory]::Exists($installed) -or [IO.File]::Exists($startup) -or [IO.File]::Exists($app)) {
            throw '安装路径或启动项类型异常。'
        }
        $had = [IO.File]::Exists($installed)
        $hasLink = [IO.File]::Exists($link)
        $existing = $null
        $port = 38888
        if ($hasLink -or $Action -eq 'Install') { $shell = New-LXShell }
        if ($hasLink) {
            $linkHash = (Get-FileHash -LiteralPath $link).Hash
            try { $existing = $shell.CreateShortcut($link) } catch { $existing = $null }
            if (!$existing -or !$existing.TargetPath -or $existing.TargetPath -notin $installed,$source,$legacy) {
                $conflict = "同名启动项归属不明或指向其他程序，已保留。请核对并移走冲突文件后重试 $link"
                if ($Action -ne 'Status') { throw $conflict }
                Write-Warning $conflict
            } elseif ($existing.Arguments -cmatch '^--port[ =](\d{1,5})$' -and
                [int]$Matches[1] -ge 1 -and [int]$Matches[1] -le 65535) { $port = [int]$Matches[1] }
        }
        $arguments = if ($port -eq 38888) { '' } else { "--port $port" }
        if ($Action -ne 'Uninstall') {
            $hash = $null
            try { $hash = Get-LXReleaseHash $source }
            catch {
                if ($Action -ne 'Status') { throw }
                Write-Warning $_.Exception.Message
            }
            $replace = !$had -or !$hash -or (Get-FileHash -LiteralPath $installed).Hash -ne $hash
            if ($Action -eq 'Restart' -and $replace) { throw '未安装或安装版与已校验的发布版不一致，请先运行默认安装或更新。' }
            $cable = Test-LXCable
            if (!$cable -and $Action -ne 'Status') { throw $cableHelp }
        }
        $live = @(Get-LXProcesses)
        if ($live.Count -gt 1) { throw '发现多个进程，请先在管理中心核对并清理重复实例。' }
        $old = $live[0]
        if ($Action -eq 'Status') {
            if (!$cable) { Write-Warning $cableHelp }
            return [pscustomobject]@{
                Installed = $had; Path = $installed; ReleaseVerified = [bool]$hash; Latest = !$replace
                ProcessId = if ($old) { $old.Id }; RunningPath = if ($old) { $old.MainModule.FileName }; Port = $port
                Ready = $old -and (Test-LXReady $old $port); Startup = Test-LXLink $link
                VBCable = $cable; Updating = Test-LXMutex $updateName; Owner = Test-LXMutex $ownerName
            }
        }
        if ($Action -eq 'Uninstall') {
            if ($old) { Stop-LXDaemon $old } else { Assert-LXFree }
            if ($hasLink) {
                Assert-LXLinkUnchanged
                [IO.File]::Delete($link)
            }
            Remove-LXFiles -All
            Write-Host '桥接已卸载，未更改 VB-CABLE 驱动。'
            return
        }
        $syncLink = $Action -eq 'Install' -or $hasLink
        foreach ($name in 'lx04-mic.log','lx04-mic.log.old','last-error.txt') { Assert-LXPath (Join-Path $app $name) }
        try { $null = [IO.Directory]::CreateDirectory($app) }
        catch { throw "无法创建桥接目录，请检查写入权限 $app。$_" }
        if ($syncLink) { $null = [IO.Directory]::CreateDirectory($startup) }
        $healthy = $Action -eq 'Install' -and !$replace -and $old -and
            $old.MainModule.FileName -eq $installed -and (Test-LXReady $old $port)
        if ($healthy) {
            Set-LXLink
            Write-Host "桥接已是最新，保留 PID $($old.Id)。"
        } else {
            if ($replace) {
                if ((Test-Path -LiteralPath $stage) -or (Test-Path -LiteralPath $backup)) { throw '桥接暂存文件已存在。' }
                try { [IO.File]::Copy($source,$stage) }
                catch { throw "无法暂存桥接，请检查写入权限 $app。$_" }
                $staged = $true
                if ((Get-FileHash -LiteralPath $stage).Hash -ne $hash) { throw '暂存文件校验失败。' }
            }
            if (!$had) { Import-LXBridgeData }
            Assert-LXLinkUnchanged
            $previous = if ($old) { Get-LXLaunch $old }
            $started = $null
            $swapped = $false
            try {
                if ($old) { Stop-LXDaemon $old } else { Assert-LXFree }
                Assert-LXPath $installed
                if ($replace) {
                    Assert-LXPath $stage
                    Assert-LXPath $backup
                    if ($had) { [IO.File]::Replace($stage,$installed,$backup) }
                    else { [IO.File]::Move($stage,$installed) }
                    $swapped = $true
                }
                if ((Get-FileHash -LiteralPath $installed).Hash -ne $hash) { throw '安装版校验失败。' }
                $started = Start-LXDaemon $installed $port
                if ($syncLink) { Set-LXLink }
            } catch {
                $reason = $_.Exception.Message
                if ($old -and !$old.HasExited) { throw "$reason 原进程仍在运行或退出中，文件未替换，未重启。" }
                $restored = '正在核对程序文件'
                try {
                    if ($started -and !$started.HasExited) { Stop-LXDaemon $started }
                    Assert-LXFree
                    Assert-LXPath $installed
                    if ($replace -and $had -and [IO.File]::Exists($backup)) {
                        Assert-LXPath $backup
                        if ([IO.File]::Exists($installed)) { [IO.File]::Replace($backup,$installed,$stage) }
                        else { [IO.File]::Move($backup,$installed) }
                    } elseif (!$had -and $swapped) { [IO.File]::Delete($installed) }
                    $restored = '原程序文件已保留或还原'
                    if ($previous) {
                        $recovered = Start-LXDaemon @previous
                        $restored += "，原参数已恢复，PID $($recovered.Id) 监视器就绪 $($previous.Port)"
                    }
                } catch { throw "$reason $restored。回滚未完成，请核对 $installed、$backup 和 $linkBackup。$($_.Exception.Message)" }
                throw "$reason 已回滚。$restored。"
            }
            Write-Host "桥接已启动并验证，PID $($started.Id)。"
        }
        if ([IO.File]::Exists($linkBackup)) { [IO.File]::Delete($linkBackup) }
        Remove-LXFiles
        if ($Action -eq 'Restart') { return }
        Write-Host '已校验登录快捷方式。Windows 声音设置中，输出选小爱触屏音箱，输入选 CABLE Output。'
        if (!$NoOpenSettings -and !$healthy) { Start-Process 'ms-settings:sound' -ErrorAction Continue }
    } finally {
        try { if ($staged -and [IO.File]::Exists($stage)) { [IO.File]::Delete($stage) } }
        finally { if ($lock) { $lock.Dispose() } }
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    $action = if ($Uninstall) { 'Uninstall' } elseif ($Restart) { 'Restart' } elseif ($Status) { 'Status' } else { 'Install' }
    Install-LXBridge $PSScriptRoot ([Environment]::GetFolderPath('Startup')) $action
}
