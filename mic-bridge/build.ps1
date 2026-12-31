# Offline MSVC x64 build. Installer tests run only against the isolated test CLI.
param(
    [string]$VcVars = '',
    [string]$Python = '',
    [switch]$TestOnly
)
$ErrorActionPreference = 'Stop'
$Build = Join-Path $PSScriptRoot 'build'
$Artifacts = Join-Path $PSScriptRoot 'artifacts'
function Assert-LXDirectory([string]$Path, [switch]$Create) {
    $full = [IO.Path]::GetFullPath($Path)
    if ($Create -and !(Test-Path -LiteralPath $full)) { $null = New-Item -ItemType Directory -Path $full -Force }
    if (!(Test-Path -LiteralPath $full -PathType Container)) { throw "Missing directory $full" }
}
function Assert-LXPlainPath([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    for ($p = $full; $p; $p = [IO.Path]::GetDirectoryName($p)) {
        if ((Test-Path -LiteralPath $p) -and ([IO.File]::GetAttributes($p) -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing redirected path: $p"
        }
    }
}
Assert-LXPlainPath $Build
Assert-LXDirectory $Build -Create
if (!$TestOnly) {
    Assert-LXPlainPath (Join-Path $Artifacts 'lx04-mic.exe')
    Assert-LXDirectory $Artifacts -Create
}
$Original = @{}
Get-ChildItem Env: | ForEach-Object { $Original[$_.Name] = $_.Value }
function Assert-BuildExit([string]$Step) {
    if ($LASTEXITCODE -ne 0) { throw "$Step failed ($LASTEXITCODE)" }
}
if (!$VcVars -or !(Test-Path -LiteralPath $VcVars -PathType Leaf)) {
    $Locator = Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Microsoft Visual Studio\Installer\vswhere.exe'
    $Root = & $Locator -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (!$Root) { throw 'Visual Studio C++ x64 build tools not found. Pass -VcVars <vcvars64.bat>.' }
    $VcVars = Join-Path $Root 'VC\Auxiliary\Build\vcvars64.bat'
}
New-Item -ItemType Directory -Path $Build -Force | Out-Null
Push-Location $Build
try {
    $env:TEMP = $Build
    $env:TMP = $Build
    $Setup = 'call "' + $VcVars + '" >nul && set'
    $Vars = & $env:ComSpec /d /c $Setup
    Assert-BuildExit 'vcvars64'
    foreach ($Line in $Vars) {
        if ($Line -match '^([^=]+)=(.*)$') {
            [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
        }
    }
    $Flags = '/nologo','/std:c++20','/permissive-','/utf-8','/W4','/WX','/EHsc','/MT','/O1','/Gy','/Gw',
             '/DUNICODE','/D_UNICODE','/D_WIN32_WINNT=0x0A00','/guard:cf','/MP','/c'
    if ($TestOnly) { $Flags += '/DLX04_OFFLINE_TEST' }
    $Objects = 'base.obj','control.obj','audio.obj','monitor.obj','vectors.obj'
    $Link = '/nologo','/incremental:no','/opt:ref','/opt:icf','/dynamicbase','/nxcompat','/guard:cf','/Brepro',
            'ws2_32.lib','bcrypt.lib','iphlpapi.lib','advapi32.lib','ole32.lib','uuid.lib','user32.lib','shell32.lib'
    & cl.exe @Flags ..\base.cpp ..\control.cpp ..\audio.cpp ..\monitor.cpp ..\vectors.cpp ..\main.cpp ..\test_native.cpp ..\test_sessions.cpp
    Assert-BuildExit 'compile'
    & link.exe @Link base.obj control.obj audio.obj vectors.obj test_sessions.obj test_native.obj /subsystem:console /out:test_native.exe
    Assert-BuildExit 'link tests'
    & link.exe @Link @Objects main.obj /subsystem:windows /out:lx04-mic.exe
    Assert-BuildExit 'link bridge'
    $env:LOCALAPPDATA = $Build
    & .\test_native.exe
    Assert-BuildExit 'native tests'
    # The test CLI links a fake capture monitor and uses its own kernel objects.
    & cl.exe @Flags /DLX04_TEST_CLI /Fo:test_main.obj ..\main.cpp
    Assert-BuildExit 'compile isolated CLI'
    & cl.exe @Flags /DLX04_TEST_CLI /Fo:test_base.obj ..\base.cpp
    Assert-BuildExit 'compile isolated process markers'
    & cl.exe @Flags /DLX04_TEST_CLI ..\test_monitor.cpp
    Assert-BuildExit 'compile fake monitor'
    & link.exe @Link test_base.obj control.obj audio.obj test_monitor.obj vectors.obj test_main.obj /subsystem:windows /out:lx04-test-mic.exe
    Assert-BuildExit 'link isolated CLI'
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File ..\test_install.ps1
    Assert-BuildExit 'installer lifecycle tests'
    if ($TestOnly) {
        & powershell.exe -NoProfile -ExecutionPolicy Bypass -File ..\test_lifecycle.ps1
        Assert-BuildExit 'loopback lifecycle tests'
    }
    if (!$Python) {
        $py = Get-Command python.exe -ErrorAction SilentlyContinue
        if ($py -and $py.Source -notlike '*\Microsoft\WindowsApps\*') { $Python = $py.Source }
    }
    if ($Python -and (Test-Path -LiteralPath $Python -PathType Leaf)) {
        $env:LX04_CLI_OFFLINE_TEST = if ($TestOnly) { '1' } else { '0' }
        & $Python -B -S -X utf8 ..\test_switcher.py
        Assert-BuildExit 'Python compatibility tests'
        & $Python -B -S -X utf8 ..\test_cli.py
        Assert-BuildExit 'CLI integration tests'
    } else {
        Write-Warning "Python tests skipped. Supply -Python <python.exe> to include them."
    }
    if (!$TestOnly) {
        $Target = Join-Path $Artifacts 'lx04-mic.exe'
        Copy-Item -LiteralPath .\lx04-mic.exe -Destination $Target -Force
        Get-Item -LiteralPath $Target | Select-Object FullName, Length
        Get-FileHash -LiteralPath $Target -Algorithm SHA256 | Format-List
    }
} finally {
    Pop-Location
    Get-ChildItem Env: | Where-Object { !$Original.ContainsKey($_.Name) } | ForEach-Object {
        [Environment]::SetEnvironmentVariable($_.Name, $null, 'Process')
    }
    foreach ($Name in $Original.Keys) {
        [Environment]::SetEnvironmentVariable($Name, $Original[$Name], 'Process')
    }
}
