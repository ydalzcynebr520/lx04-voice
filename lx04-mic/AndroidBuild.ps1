# Shared offline APK pipeline. Run inside the module; all intermediates stay in ignored out/.
function Assert-AndroidStep {
    if ($LASTEXITCODE -ne 0) { throw "Android build step failed ($LASTEXITCODE)" }
}
function Assert-AndroidPlainPath([string]$Path,[switch]$Create) {
    if (!$Path) { throw 'Android path is required' }
    $full = [IO.Path]::GetFullPath($Path)
    for ($p = $full; $p; $p = [IO.Path]::GetDirectoryName($p)) {
        if ((Test-Path -LiteralPath $p) -and ([IO.File]::GetAttributes($p) -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Refusing redirected Android path: $p"
        }
    }
    if (Test-Path -LiteralPath $full) {
        $item = Get-Item -LiteralPath $full -Force
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or $item.FullName -ne $full) {
            throw "Unsafe Android path: $full"
        }
    } elseif ($Create) {
        $null = [IO.Directory]::CreateDirectory($full)
    }
}
function Get-AndroidCanonicalApkName([string]$PackageName,[string]$VersionName) {
    if ($VersionName -notmatch '^\d{1,6}(?:\.\d{1,6}){1,3}$') { throw 'Invalid APK release version' }
    switch ($PackageName) {
        'com.lx04.mic' { return "lx04-mic-v$VersionName.apk" }
        'com.lx04.ai' { return "daai-ai-core-v$VersionName.apk" }
        'com.lx04.ai.settings' { return "daai-ai-settings-v$VersionName.apk" }
        default { throw "Unsupported Android package identity: $PackageName" }
    }
}

function Initialize-AndroidBuild {
    if (!$JavaHome) {
        $compiler = Get-Command javac.exe -ErrorAction SilentlyContinue
        if ($compiler) { $script:JavaHome = Split-Path (Split-Path $compiler.Source) }
    }
    if (!$BuildTools) {
        $script:BuildTools = (Get-ChildItem "$SdkRoot\build-tools" -Directory -ErrorAction SilentlyContinue |
            Where-Object Name -Match '^\d+\.\d+\.\d+$' | Sort-Object { [version]$_.Name } | Select-Object -Last 1).FullName
    }
    if (!$AndroidJar) {
        $script:AndroidJar = "$SdkRoot\platforms\android-36\android.jar"
        if (!(Test-Path -LiteralPath $AndroidJar)) { $script:AndroidJar = "$SdkRoot\platforms\android-27\android.jar" }
    }
    foreach ($file in "$JavaHome\bin\javac.exe", "$JavaHome\bin\java.exe", "$JavaHome\bin\jar.exe") {
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing $file. Set JAVA_HOME or pass -JavaHome." }
    }
    $env:JAVA_HOME = $JavaHome
    if ($TestOnly) { return }
    foreach ($file in "$BuildTools\aapt2.exe", "$BuildTools\d8.bat", "$BuildTools\zipalign.exe",
            "$BuildTools\apksigner.bat", "$BuildTools\core-lambda-stubs.jar", $AndroidJar) {
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing $file. Set ANDROID_HOME or pass -BuildTools and -AndroidJar." }
    }
}

function New-AndroidOutput {
    $module = (Get-Location).Path
    $out = Join-Path $module 'out'
    Assert-AndroidPlainPath $out -Create
    if (Test-Path -LiteralPath $out) {
        $item = Get-Item -LiteralPath $out -Force
        if (!$item.PSIsContainer -or $item.FullName -ne $out -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw "Unsafe build output path: $out"
        }
        # Clean only generated classes. Never remove the module, keys or old artifacts.
        foreach ($file in 'AndroidManifest.xml','res.zip','base.apk','classes.jar','classes.dex','aligned.apk','signer.cer','candidate.apk','candidate.apk.idsig') {
            Assert-AndroidPlainPath (Join-Path $out $file)
        }
        $generated = if ($TestOnly) { 'test' } else { 'classes','gen','test' }
        foreach ($name in $generated) {
            $dir = Join-Path $out $name
            if (Test-Path -LiteralPath $dir) {
                $item = Get-Item -LiteralPath $dir -Force
                if (!$item.PSIsContainer -or $item.FullName -ne $dir -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                    throw "Unsafe generated directory: $dir"
                }
                Remove-Item -LiteralPath $dir -Recurse -Force
            }
        }
    }
    New-Item -ItemType Directory -Force -Path out\classes, out\gen, out\test | Out-Null
}

function Build-AndroidApk([string]$Manifest, [string]$Res, [string]$Source, [string]$PackageName,
        [string]$VersionName, [int]$VersionCode, [switch]$Mic) {
    $module = (Get-Location).Path
    $script:AndroidPackageName = $PackageName
    $script:AndroidVersionName = $VersionName
    $script:AndroidVersionCode = $VersionCode
    Assert-AndroidPlainPath (Join-Path $module 'out')
    & "$BuildTools\aapt2.exe" compile --dir $Res -o out\res.zip
    Assert-AndroidStep
    & "$BuildTools\aapt2.exe" link -o out\base.apk -I $AndroidJar --manifest $Manifest --java out\gen out\res.zip
    Assert-AndroidStep
    $sources = (Get-ChildItem $Source, out\gen -Recurse -Filter *.java).FullName
    & "$JavaHome\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -bootclasspath $AndroidJar -classpath "$BuildTools\core-lambda-stubs.jar" -Xlint:-options -d out\classes $sources
    Assert-AndroidStep
    & "$JavaHome\bin\jar.exe" cf out\classes.jar -C out\classes .
    Assert-AndroidStep
    & "$BuildTools\d8.bat" --min-api 27 --lib $AndroidJar --output out out\classes.jar
    Assert-AndroidStep
    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::Open("$module\out\base.apk", 'Update')
    try {
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$module\out\classes.dex", 'classes.dex') | Out-Null
        if ($Mic) {
            foreach ($file in 'LICENSE', 'NOTICE', 'LICENSES\Apache-2.0.txt') {
                [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, (Join-Path $SuiteRoot $file), "assets/$(Split-Path $file -Leaf)") | Out-Null
            }
        }
    } finally { $zip.Dispose() }
    & "$BuildTools\zipalign.exe" -f 4 out\base.apk out\aligned.apk
    Assert-AndroidStep
    & "$BuildTools\zipalign.exe" -c 4 out\aligned.apk
    Assert-AndroidStep
    $badging = & "$BuildTools\aapt2.exe" dump badging out\aligned.apk
    Assert-AndroidStep
    $expected = "package: name='$PackageName' versionCode='$VersionCode' versionName='$VersionName'"
    if (!$badging[0].StartsWith($expected) -or ($badging -notcontains "sdkVersion:'27'" -and $badging -notcontains "minSdkVersion:'27'") -or
        $badging -notcontains "targetSdkVersion:'27'") { throw "Wrong package or SDK metadata: $($badging[0])" }
    Write-Host $badging[0]
}

function Get-AndroidSigner([string]$Apk) {
    $report = & "$BuildTools\apksigner.bat" verify --print-certs $Apk
    Assert-AndroidStep
    $digest = @($report | Where-Object { $_ -match '^Signer #\d+ certificate SHA-256 digest: [0-9a-f]{64}$' })
    if ($digest.Count -ne 1) { throw "Expected one verified signing certificate: $Apk" }
    return ($digest[0] -split ': ')[-1]
}

function Publish-AndroidApk([string]$KeyFile, [string]$AliasName, [string]$StorePassword, [string]$KeyPassword,
        [string]$ExpectedSigner, [string]$Name, [string]$PublishDirectory = $Artifacts) {
    if ($Unsigned) { Write-Host "Unsigned, not for installation: $((Get-Location).Path)\out\aligned.apk"; return }
    if (!$KeyFile -or !(Test-Path -LiteralPath $KeyFile -PathType Leaf)) {
        throw 'Original signing key required. No new key was generated. Use -Unsigned for compile checks.'
    }
    $canonical = Get-AndroidCanonicalApkName $script:AndroidPackageName $script:AndroidVersionName
    if ($Name -and $Name -ne $canonical) { throw "Artifact name does not match package identity. Expected $canonical, got $Name" }
    $Name = $canonical
    if ($ExpectedSigner -notmatch '^[0-9a-f]{64}$') { throw 'Missing release certificate digest' }
    $env:LX04_BUILD_STORE_PASS = $StorePassword
    $env:LX04_BUILD_KEY_PASS = $KeyPassword
    try {
        # Compare the public certificate before using a private key to sign anything.
        & "$JavaHome\bin\keytool.exe" -exportcert -keystore $KeyFile -alias $AliasName -storepass:env LX04_BUILD_STORE_PASS -file out\signer.cer
        Assert-AndroidStep
        $certificate = (Get-FileHash -LiteralPath out\signer.cer -Algorithm SHA256).Hash
        if ($certificate -ne $ExpectedSigner) { throw "Certificate differs from the release certificate. Not signed. Expected $ExpectedSigner, got $certificate" }
        & "$BuildTools\apksigner.bat" sign --ks $KeyFile --ks-key-alias $AliasName --ks-pass env:LX04_BUILD_STORE_PASS --key-pass env:LX04_BUILD_KEY_PASS --out out\candidate.apk out\aligned.apk
        Assert-AndroidStep
    } finally {
        $env:LX04_BUILD_STORE_PASS = $null
        $env:LX04_BUILD_KEY_PASS = $null
    }
    $actual = Get-AndroidSigner 'out\candidate.apk'
    if ($actual -ne $ExpectedSigner) { throw "Certificate differs from the release certificate. Not published. Expected $ExpectedSigner, got $actual" }
    & "$BuildTools\zipalign.exe" -c 4 out\candidate.apk
    Assert-AndroidStep
    Assert-AndroidPlainPath $PublishDirectory -Create
    $destination = Join-Path $PublishDirectory $Name
    Assert-AndroidPlainPath $destination
    if (Test-Path -LiteralPath $destination -PathType Container) { throw 'APK destination is a directory' }
    Copy-Item -LiteralPath out\candidate.apk -Destination $destination -Force
    Write-Host "Verified signer SHA-256 $actual"
    Get-FileHash -LiteralPath $destination -Algorithm SHA256
}
