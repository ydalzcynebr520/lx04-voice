# The inventory and publisher must agree on exactly which files constitute a release.
$androidDir = 'android\artifacts'
$pcDir = 'pc\artifacts'
$managerDir = 'pc\artifacts\LX04Manager'
# Manifests verified and refreshed by Refresh-Inventory.ps1.
$artifactDirs = $androidDir,$pcDir,$managerDir
# Release payloads contain Windows PC artifacts only. Android APKs,
# documentation and licenses stay outside the binary payload.
$releaseDirs = $pcDir,$managerDir
$releaseExtras = @()

function Assert-LXPlainPath([string]$Path) {
    if (!$Path) { throw 'A non-empty path is required' }
    $Path = [IO.Path]::GetFullPath($Path)
    for ($p = $Path; $p; $p = [IO.Path]::GetDirectoryName($p)) {
        if ((Test-Path -LiteralPath $p) -and ([IO.File]::GetAttributes($p) -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing redirected path: $p"
        }
    }
}
function Assert-LXDirectory([string]$Path,[switch]$Create) {
    Assert-LXPlainPath $Path
    if (Test-Path -LiteralPath $Path) {
        $item = Get-Item -LiteralPath $Path -Force
        if (!$item.PSIsContainer -or $item.FullName -ne [IO.Path]::GetFullPath($Path)) {
            throw "Expected a plain directory: $Path"
        }
    } elseif ($Create) {
        $parent = [IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($Path))
        if ($parent) { Assert-LXDirectory $parent -Create }
        $null = [IO.Directory]::CreateDirectory($Path)
    }
}
function Get-LXCanonicalApkName([string]$PackageName,[string]$VersionName) {
    if ($PackageName -eq 'com.lx04.mic') { return "lx04-mic-v$VersionName.apk" }
    if ($PackageName -eq 'com.lx04.ai') { return "daai-ai-core-v$VersionName.apk" }
    if ($PackageName -eq 'com.lx04.ai.settings') { return "daai-ai-settings-v$VersionName.apk" }
    throw "Unsupported release APK package: $PackageName"
}
function Get-LXReleaseManifestLines([string]$Dir) {
    $file = Join-Path (Join-Path $SuiteRoot $Dir) 'SHA256SUMS.txt'
    Assert-LXPlainPath $file
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing release manifest: $file" }
    @(Get-Content -LiteralPath $file -Encoding ASCII)
}
function Assert-LXGitByteContract([string[]]$Paths) {
    $git = Get-Command git.exe -ErrorAction SilentlyContinue
    if (!$git) { throw 'Git is required for explicit byte-contract verification' }
    foreach ($path in $Paths) {
        $full = [IO.Path]::GetFullPath($path)
        Assert-LXPlainPath $full
        if (!(Test-Path -LiteralPath $full -PathType Leaf)) { throw "Missing byte-pinned file: $full" }
        $relative = $full.Substring($SuiteRoot.Length + 1).Replace('\','/')
        $attr = & $git.Source -C $SuiteRoot check-attr -a -- $relative
        if ($LASTEXITCODE -ne 0 -or !($attr | Where-Object { $_ -match 'text: unset$|: -text$' })) {
            throw "Git byte contract is not explicit for $relative. Add the -text rule before refreshing."
        }
        $bytes = [IO.File]::ReadAllBytes($full)
        if ($bytes -contains 10 -and !($bytes -contains 13)) {
            throw "Byte-pinned file has LF-only content: $relative"
        }
    }
}
function Get-LXReleaseNames([string]$Dir,[string]$SuiteRoot=$script:SuiteRoot) {
    $base = Join-Path $SuiteRoot $Dir
    if ($Dir -eq $pcDir) { return 'install.bat','install.ps1','LICENSE','lx04-mic.exe' }
    if ($Dir -eq $androidDir) {
        foreach ($prefix in 'daai-ai-core-v','daai-ai-settings-v','lx04-mic-v') {
            $versions = Get-ChildItem -LiteralPath $base -File | ForEach-Object {
                if ($_.Name -match ('^' + $prefix + '(\d{1,6}(?:\.\d{1,6}){1,3})\.apk$')) {
                    [pscustomobject]@{ Name = $_.Name; Version = [version]$Matches[1] }
                }
            }
            if (!$versions) { throw "No release APK for $prefix" }
            ($versions | Sort-Object Version,Name -Descending | Select-Object -First 1).Name
        }
        return
    }
    # build.ps1 emits the list from the NuGet/CRT inputs. Never infer it by scanning the output directory.
    Assert-LXPlainPath "$base\SHA256SUMS.txt"
    $names = foreach ($line in Get-Content -LiteralPath "$base\SHA256SUMS.txt" -Encoding ASCII) {
        if ($line -notmatch '^[0-9a-f]{64}  (.+)$') { throw "Invalid manager checksum record: $line" }
        $name = $Matches[1]
        if ($name -notmatch '^(?:[a-z0-9_][a-z0-9_.-]*\.(?:dll|pri)|LX04Manager\.exe|(?:zh-CN|en-US)/Microsoft\.UI\.Xaml(?:\.Phone)?\.dll\.mui|Microsoft\.UI\.Xaml/Assets/(?:map\.html|NoiseAsset_256x256_PNG\.png))$') {
            throw "Invalid manager release path: $name"
        }
        $name
    }
    foreach ($required in 'LX04Manager.exe','Microsoft.WindowsAppRuntime.dll','Microsoft.ui.xaml.dll',
            'Microsoft.UI.Xaml.Controls.dll','resources.pri','VCRUNTIME140.dll','VCRUNTIME140_1.dll','msvcp140.dll',
            'zh-CN/Microsoft.UI.Xaml.Phone.dll.mui','en-US/Microsoft.UI.Xaml.Phone.dll.mui',
            'Microsoft.UI.Xaml/Assets/NoiseAsset_256x256_PNG.png',
            'zh-CN/Microsoft.ui.xaml.dll.mui','en-US/Microsoft.ui.xaml.dll.mui') {
        if ($required -notin $names) { throw "Incomplete runtime: $required" }
    }
    if (@($names | Sort-Object -Unique).Count -ne $names.Count) { throw 'Duplicate manager paths' }
    return $names
}
function Get-LXReleaseChecksums([string]$Dir,[string]$SuiteRoot=$script:SuiteRoot) {
    foreach ($name in Get-LXReleaseNames $Dir $SuiteRoot) {
        $path = Join-Path "$SuiteRoot\$Dir" $name
        Assert-LXPlainPath $path
        $item = Get-Item -LiteralPath $path -Force
        if (!$item.PSIsContainer -and !$item.Length) { throw "Empty release file: $path" }
        if ($item.PSIsContainer) { throw "Release path is a directory: $path" }
        $hash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $name"
    }
}

function Get-LXVerifiedManifest([string]$Dir,[string]$Root) {
    $manifest = "$Root\$Dir\SHA256SUMS.txt"
    Assert-LXPlainPath $manifest
    $lines = @(Get-LXReleaseChecksums $Dir $Root)
    $published = [IO.File]::ReadAllLines($manifest,[Text.Encoding]::ASCII)
    if ($lines.Count -ne $published.Count -or (Compare-Object $lines $published -CaseSensitive)) {
        throw "Release manifest mismatch: $manifest"
    }
    $lines
}
