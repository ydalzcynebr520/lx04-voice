[CmdletBinding()]
param(
    [string] $VS = '',
    [string] $Cache = "$env:USERPROFILE\.nuget\packages",
    [string] $Kits = 'C:\Program Files (x86)\Windows Kits\10',
    [string] $SDK = '10.0.26100.0',
    [switch] $Rebuild,
    [switch] $Test
)
$ErrorActionPreference = 'Stop'
if (!$VS) {
    $vswhere = Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (!(Test-Path -LiteralPath $vswhere -PathType Leaf)) { throw 'vswhere.exe not found. Pass -VS <Visual Studio installation path>.' }
    $VS = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (!$VS) { throw 'Visual Studio C++ x64 build tools not found. Pass -VS <Visual Studio installation path>.' }
}
$src = $PSScriptRoot
$work = if ($Test) { "$src\build\test" } else { "$src\build" }
$SuiteRoot = if ($Test) { $work } else { $src }
. "$src\tools\Release-Files.ps1"
$out = Join-Path $SuiteRoot $managerDir
Assert-LXDirectory $work -Create
Assert-LXDirectory "$work\pri"
Assert-LXDirectory "$work\gen"
Assert-LXDirectory $out -Create
$vc = "$VS\VC\Tools\MSVC\14.52.37025"
$bin = "$Kits\bin\$SDK\x64"
$cl = "$vc\bin\Hostx64\x64\cl.exe"
$foundation = "$Cache\microsoft.windowsappsdk.foundation\1.8.260803002"
$interactive = "$Cache\microsoft.windowsappsdk.interactiveexperiences\1.8.260708001"
$ui = "$Cache\microsoft.windowsappsdk.winui\1.8.260803003"
$dwrite = "$Cache\microsoft.windowsappsdk.dwrite\1.8.25122902"
$meta = @("$foundation\metadata","$interactive\metadata\10.0.18362.0","$ui\metadata")
# SDK type dependency for cppwinrt only. The application never hosts a browser.
$wvmd = "$Cache\microsoft.web.webview2\1.0.3179.45\lib\Microsoft.Web.WebView2.Core.winmd"
foreach ($item in @($cl,"$bin\cppwinrt.exe",$wvmd,$dwrite)+$meta) {
    if (!(Test-Path -LiteralPath $item)) { throw "Offline dependency missing: $item" }
}
New-Item -Path $work,$out,"$work\pri" -ItemType Directory -Force | Out-Null
function Assert-LXTool([string]$step) { if ($LASTEXITCODE -ne 0) { throw "$step failed ($LASTEXITCODE)" } }
function Write-LXSource([string]$file,[string]$data) {
    if (!(Test-Path -LiteralPath $file) -or [IO.File]::ReadAllText($file) -cne $data) {
        [IO.File]::WriteAllText($file,$data,[Text.UTF8Encoding]::new($false))
    }
}
$oldTemp = $env:TEMP
$oldTmp = $env:TMP
$oldPath = $env:Path
Push-Location $work
$buildLock = $null
try {
    # A second build must not overwrite objects or binaries while tests are using them.
    $limit = [DateTime]::UtcNow.AddMinutes(4)
    while ($null -eq $buildLock) {
        try { $buildLock = [IO.File]::Open("$work\build.lock",'OpenOrCreate','ReadWrite','None') }
        catch [IO.IOException] {
            if ([DateTime]::UtcNow -ge $limit) { throw }
            Start-Sleep -Milliseconds 500
        }
    }
    $env:TEMP = $env:TMP = $work
    $env:Path = "$(Split-Path $cl);$bin;$oldPath"
    if ($Rebuild -or !(Test-Path "$work\projection-$SDK.done")) {
        & "$bin\cppwinrt.exe" -input "$Kits\UnionMetadata\$SDK\Windows.winmd" @meta $wvmd -output "$work\gen"
        Assert-LXTool cppwinrt
        Write-LXSource "$work\projection-$SDK.done" 'ok'
    }
    $manifest = @'
<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<assembly xmlns="urn:schemas-microsoft-com:asm.v1" xmlns:a="urn:schemas-microsoft-com:asm.v3" xmlns:w="urn:schemas-microsoft-com:winrt.v1" manifestVersion="1.0">
 <assemblyIdentity version="1.0.0.0" processorArchitecture="amd64" name="LX04.Manager" type="win32"/>
 <compatibility xmlns="urn:schemas-microsoft-com:compatibility.v1"><application><supportedOS Id="{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}"/></application></compatibility>
 <a:application><a:windowsSettings>
  <dpiAwareness xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">PerMonitorV2</dpiAwareness>
  <longPathAware xmlns="http://schemas.microsoft.com/SMI/2016/WindowsSettings">true</longPathAware>
 </a:windowsSettings></a:application>
'@
    $runtime = @{}
    # Preflight every subtree before copying or pruning. Never traverse directory links.
    function Get-LXOutputTree([string]$Directory) {
        foreach ($entry in Get-ChildItem -LiteralPath $Directory -Force) {
            if ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Redirected output: $entry" }
            # Portable user data is neither a release dependency nor stale build output.
            if ($Directory -eq $out -and $entry.Name -eq 'data' -and $entry.PSIsContainer) { continue }
            if ($entry.PSIsContainer) { Get-LXOutputTree $entry.FullName }
            $entry
        }
    }
    $previous = @(Get-LXOutputTree $out)
    $previousNames = @()
    $previousManifest = "$out\SHA256SUMS.txt"
    if ($Rebuild -and (Test-Path -LiteralPath $previousManifest -PathType Leaf)) {
        $previousNames = @(Get-LXReleaseNames $managerDir)
    }
    if ($Rebuild) {
        foreach ($culture in 'en-US','zh-CN') {
            $folder = Get-ChildItem -LiteralPath $out -Directory | Where-Object Name -eq $culture
            if ($folder -and $folder.Name -cne $culture) {
                # Windows PowerShell rejects a direct case-only rename.
                $stage = [guid]::NewGuid().ToString('N')
                Rename-Item -LiteralPath $folder.FullName -NewName $stage
                Rename-Item -LiteralPath "$out\$stage" -NewName $culture
            }
        }
        Get-ChildItem -LiteralPath "$work\pri" -File -Filter '*.pri' | Remove-Item -Force
    }
    foreach ($component in $foundation,$interactive,$ui,$dwrite) {
        $base = "$component\runtimes-framework"
        $native = "$base\win-x64\native"
        if (Test-Path "$base\package.appxfragment") {
            [xml]$fragment = Get-Content -Raw "$base\package.appxfragment"
            foreach ($server in $fragment.SelectNodes("//*[local-name()='InProcessServer']")) {
                if ($server.Path -like '*WebView*') { continue }
                $manifest += '<a:file name="'+$server.Path+'">'
                foreach ($item in $server.ActivatableClass) {
                    $manifest += '<w:activatableClass name="'+$item.ActivatableClassId+'" threadingModel="both"/>'
                }
                $manifest += '</a:file>'
            }
        }
        foreach ($file in Get-ChildItem -LiteralPath $native -File -Recurse) {
            $relative = $file.FullName.Substring($native.Length + 1)
            if ($file.Name -in 'DeploymentAgent.exe','RestartAgent.exe','PushNotificationsLongRunningTask.ProxyStub.dll') { continue }
            if ($relative -match '^([a-z]{2,3}(?:-[a-z0-9]+){1,2})\\' -and $Matches[1] -notin 'zh-CN','en-US') { continue }
            if ($file.Extension -eq '.pri') { Copy-Item -LiteralPath $file.FullName -Destination "$work\pri" }
            $relative = $relative -replace '^en-us\\','en-US\' -replace '^zh-cn\\','zh-CN\'
            $dest = Join-Path $out $relative
            $runtime[$dest] = $file.FullName
            if (!(Test-Path -LiteralPath $dest) -or (Get-Item -LiteralPath $dest).LastWriteTimeUtc -ne $file.LastWriteTimeUtc -or
                ($Rebuild -and (Get-FileHash -LiteralPath $dest).Hash -ne (Get-FileHash -LiteralPath $file.FullName).Hash)) {
                New-Item -ItemType Directory -Force -Path (Split-Path $dest) | Out-Null
                Copy-Item -LiteralPath $file.FullName -Destination $dest -Force
            }
        }
    }
    Write-LXSource "$work\app.manifest" ($manifest+'</assembly>')
    $redist = "$VS\VC\Redist\MSVC\14.52.37025\x64\Microsoft.VC145.CRT"
    # C++/WinRT consumes WinMD at projection time. Ship the CRT imports of the linked binaries.
    foreach ($name in 'msvcp140.dll','vcruntime140.dll','vcruntime140_1.dll') {
        $runtime["$out\$name"] = "$redist\$name"
        if (!(Test-Path -LiteralPath "$out\$name") -or
            (Get-FileHash -LiteralPath "$out\$name").Hash -ne (Get-FileHash -LiteralPath "$redist\$name").Hash) {
            Copy-Item -LiteralPath "$redist\$name" -Destination $out -Force
        }
    }
    if ($Rebuild -or !(Test-Path "$out\resources.pri")) {
        Write-LXSource "$work\pri.xml" @'
<resources targetOsVersion="10.0.0" majorVersion="1">
 <index root="\" startIndexAt="\">
  <default><qualifier name="Language" value="zh-CN"/><qualifier name="Scale" value="100"/></default>
  <indexer-config type="PRI"/>
  <indexer-config type="folder" foldernameAsQualifier="true" filenameAsQualifier="true" qualifierDelimiter="."/>
 </index>
</resources>
'@
        & "$bin\makepri.exe" new /pr "$work\pri" /cf "$work\pri.xml" /of "$work\resources.pri" /in LX04.Manager /o | Out-Null
        Assert-LXTool makepri
        if (!(Test-Path -LiteralPath "$out\resources.pri") -or
            (Get-FileHash -LiteralPath "$out\resources.pri").Hash -ne (Get-FileHash -LiteralPath "$work\resources.pri").Hash) {
            Copy-Item -LiteralPath "$work\resources.pri" -Destination $out -Force
        }
    }

    # Test objects have their own directory and use public empty-input HMAC vectors.
    if (!$Test) {
        $spec = Get-Content -Raw "$src\tools\lx04_bt.py" -Encoding UTF8
        $match = [regex]::Match($spec,'(?m)^CONTROL_KEY = b"([^"]+)"')
        if (!$match.Success) { throw 'Unexpected bridge protocol key definition' }
        $bytes = [Text.Encoding]::ASCII.GetBytes($match.Groups[1].Value) -join ','
        Write-LXSource "$work\protocol.h" ("constexpr unsigned char controlKey[] = {"+$bytes+"};")
    }
    $inc = @("$work","$work\gen","$vc\include","$ui\include","$interactive\include","$foundation\include") +
        @('ucrt','shared','um','winrt','cppwinrt').ForEach({ "$Kits\Include\$SDK\$_" })
    $flags = @('/nologo','/c','/std:c++20','/EHsc','/permissive-','/Zc:__cplusplus','/bigobj','/utf-8','/W3','/O2','/MD','/DNDEBUG','/DUNICODE','/D_UNICODE','/DNOMINMAX','/DWIN32_LEAN_AND_MEAN','/MP3',"/d1trimfile:$src") + $inc.ForEach({"/I$_"})
    $flags += '/WX'
    $units = @(Get-ChildItem -Path "$src\*.cpp")
    $headers = @("$src\*.h",$PSCommandPath)
    if ($Test) { $flags += '/DLX04_OFFLINE_TEST' } else { $headers += "$work\protocol.h" }
    $deps = (Get-Item $headers | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1).LastWriteTimeUtc
    $changed = @()
    foreach ($unit in $units) {
        $obj = "$work\$($unit.BaseName).obj"
        $uiChanged = $unit.Name -eq 'main.cpp' -and (Test-Path $obj) -and (Get-ChildItem "$src\*.inl" | Where-Object LastWriteTimeUtc -gt (Get-Item $obj).LastWriteTimeUtc)
        if ($Rebuild -or $uiChanged -or !(Test-Path $obj) -or (Get-Item $obj).LastWriteTimeUtc -lt $deps -or (Get-Item $obj).LastWriteTimeUtc -lt $unit.LastWriteTimeUtc) {
            $changed += $unit.FullName
        }
    }
    if ($changed.Count) { & $cl @flags @changed; Assert-LXTool cl }
    $objects = $units.ForEach({ $_.BaseName+'.obj' })
    $libs = @("/libpath:$vc\lib\x64","/libpath:$Kits\Lib\$SDK\um\x64","/libpath:$Kits\Lib\$SDK\ucrt\x64","/libpath:$foundation\lib\native\x64")
    $exe = "$out\LX04Manager.exe"
    & "$src\icon.ps1" -Path "$work\manager.ico"
    Write-LXSource "$work\app.rc" '101 ICON "manager.ico"'
    & "$bin\rc.exe" /nologo /foapp.res app.rc
    Assert-LXTool rc
    $systemLibs = '/WX windowsapp.lib user32.lib gdi32.lib shell32.lib shlwapi.lib ole32.lib oleaut32.lib advapi32.lib comctl32.lib dwmapi.lib bcrypt.lib ws2_32.lib iphlpapi.lib uuid.lib propsys.lib'.Split(' ')
    & "$vc\bin\Hostx64\x64\link.exe" /nologo /Brepro /subsystem:windows /machine:x64 /opt:ref /opt:icf /manifest:embed /manifestinput:app.manifest "/out:$work\LX04Manager.exe" @objects app.res @libs Microsoft.WindowsAppRuntime.lib @systemLibs
    Assert-LXTool link
    Copy-Item -LiteralPath "$work\LX04Manager.exe" -Destination $exe -Force
    # Derive the release manifest from the dependency list, not from arbitrary files in $out.
    $payload = @($runtime.Keys) + @($exe,"$out\resources.pri")
    $checksums = foreach ($file in $payload | Sort-Object) {
        $name = $file.Substring($out.Length + 1).Replace('\','/')
        "$((Get-FileHash -LiteralPath $file).Hash.ToLowerInvariant())  $name"
    }
    Set-Content -LiteralPath "$out\SHA256SUMS.txt" -Value $checksums -Encoding ascii
    $released = @(Get-LXReleaseNames $managerDir)
    if ($Rebuild) {
        # The preflight list is post-order. Remove only empty directories, with no recursive delete.
        foreach ($entry in $previous) {
            if ($entry.PSIsContainer) {
                $prefix = $entry.FullName.Substring($out.Length + 1).Replace('\','/') + '/'
                if (($previousNames | Where-Object { $_.StartsWith($prefix,[StringComparison]::OrdinalIgnoreCase) }) -and
                    !(Get-ChildItem -LiteralPath $entry.FullName -Force)) { [IO.Directory]::Delete($entry.FullName) }
            } elseif ($entry.FullName -ne "$out\SHA256SUMS.txt" -and
                $entry.FullName -notin $payload -and
                $entry.FullName.Substring($out.Length + 1).Replace('\','/') -in $previousNames) {
                Remove-Item -LiteralPath $entry.FullName -Force
            }
        }
    }
    Write-Host "$exe  SHA256 $((Get-FileHash -LiteralPath $exe).Hash)"
    if ($Test) {
        foreach ($dest in $runtime.Keys) {
            if ((Get-FileHash -LiteralPath $dest).Hash -ne (Get-FileHash -LiteralPath $runtime[$dest]).Hash) {
                throw "Runtime payload mismatch: $dest"
            }
        }
        $actual = @(Get-LXOutputTree $out | Where-Object { !$_.PSIsContainer })
        if ($actual.Count -ne $released.Count + 1) { throw 'Files outside manager manifest. Run -Rebuild.' }
        if (Compare-Object $checksums @(Get-LXReleaseChecksums $managerDir)) { throw 'Manager release mismatch' }
        & "$src\tests\release.ps1" -Manifest "$out\SHA256SUMS.txt"
        Write-Host "Verified $($runtime.Count) local runtime files and $($released.Count) release entries including resources.pri"
        $testObjects = @($objects | Where-Object { $_ -ne 'main.obj' })
        & $cl @flags "$src\tests\offline.cpp" "$src\tests\service_fixture.cpp" "$src\tests\legacy_fixture.cpp"
        Assert-LXTool 'compile offline tests'
        & "$vc\bin\Hostx64\x64\link.exe" /nologo /subsystem:console /machine:x64 /out:offline.exe offline.obj @testObjects @libs @systemLibs
        Assert-LXTool 'link offline tests'
        $serviceObjects = @($testObjects | Where-Object { $_ -ne 'bridge.obj' })
        & "$vc\bin\Hostx64\x64\link.exe" /nologo /subsystem:console /machine:x64 /out:legacy_fixture.exe legacy_fixture.obj @libs @systemLibs
        Assert-LXTool 'link legacy fixture'
        & "$vc\bin\Hostx64\x64\link.exe" /nologo /subsystem:console /machine:x64 /out:service_fixture.exe service_fixture.obj @serviceObjects @libs @systemLibs
        Assert-LXTool 'link service tests'
        $env:Path = "$out;$env:Path"
        & "$work\offline.exe" $src
        Assert-LXTool 'offline tests'
        & "$work\service_fixture.exe"
        Assert-LXTool 'isolated service tests'
        & powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$src\tests\install.ps1"
        Assert-LXTool 'isolated installer tests'
        $env:Path = $oldPath
        $smoke = "$out\data\logs\LX04Manager-smoke-test.log"
        $process = Start-Process -FilePath $exe -ArgumentList '--smoke-test' -PassThru -WindowStyle Hidden
        if (!$process.WaitForExit(30000)) { $process.Kill(); throw 'Smoke timeout' }
        Get-Content -LiteralPath $smoke -Encoding UTF8
        if ($process.ExitCode -ne 0) { throw "Smoke failed ($($process.ExitCode))" }
    }
} finally {
    if ($null -ne $buildLock) { $buildLock.Dispose() }
    Pop-Location
    $env:TEMP = $oldTemp
    $env:TMP = $oldTmp
    $env:Path = $oldPath
}
