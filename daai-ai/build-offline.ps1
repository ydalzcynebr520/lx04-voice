# No Gradle plugin download. Build the two Java-only apps using their existing SDK resources.
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$BuildTools,
    [string]$AndroidJar,
    [string]$SdkRoot = $env:ANDROID_HOME,
    [string]$KeyStore = $env:DAAI_KEYSTORE_FILE,
    [switch]$Unsigned
)
$ErrorActionPreference = 'Stop'
$oldJavaHome = $env:JAVA_HOME
$oldStorePass = $env:LX04_BUILD_STORE_PASS
$oldKeyPass = $env:LX04_BUILD_KEY_PASS
if (!$SdkRoot) { $SdkRoot = $env:ANDROID_SDK_ROOT }
$SuiteRoot = $PSScriptRoot
$Artifacts = Join-Path $PSScriptRoot 'artifacts'
. "$PSScriptRoot\AndroidBuild.ps1"
$candidate = $null
$releaseLock = $null
$cleanCandidate = $false
try {
    Initialize-AndroidBuild
    $storePass = $env:DAAI_KEYSTORE_PASSWORD
    $keyPass = $env:DAAI_KEY_PASSWORD
    $keyAlias = $env:DAAI_KEY_ALIAS
    if (!$Unsigned) {
        if (!$storePass -or !$keyPass -or !$keyAlias) { throw 'Formal DaAiAI signing requires explicit signing parameters.' }
        if (!$KeyStore) { throw 'Formal DaAiAI signing requires -KeyStore or DAAI_KEYSTORE_FILE.' }
        if (!(Test-Path -LiteralPath $KeyStore -PathType Leaf)) { throw 'Signing keystore not found.' }
        $KeyStore = (Resolve-Path -LiteralPath $KeyStore).Path
        $candidate = Join-Path $Artifacts ('.daai-ai-candidate-' + [guid]::NewGuid().ToString('N'))
        Assert-AndroidPlainPath $candidate -Create
        $cleanCandidate = $true
    }
    $published = @()
    foreach ($module in 'core','settings') {
        Push-Location (Join-Path $PSScriptRoot $module)
        try {
            New-AndroidOutput
            $gradle = Get-Content -LiteralPath app\build.gradle.kts -Raw
            $pkgMatches = [regex]::Matches($gradle,'applicationId\s*=\s*"([^"]+)"')
            $codeMatches = [regex]::Matches($gradle,'versionCode\s*=\s*(\d+)')
            $versionMatches = [regex]::Matches($gradle,'versionName\s*=\s*"([^"]+)"')
            if ($pkgMatches.Count -ne 1 -or $codeMatches.Count -ne 1 -or $versionMatches.Count -ne 1) { throw "Cannot uniquely read $module release identity" }
            $pkg = $pkgMatches[0].Groups[1].Value
            $expectedPackage = if ($module -eq 'core') { 'com.lx04.ai' } else { 'com.lx04.ai.settings' }
            if ($pkg -cne $expectedPackage) { throw "Unexpected package for $module" }
            $code = [int]$codeMatches[0].Groups[1].Value
            $version = $versionMatches[0].Groups[1].Value
            $manifest = Get-Content -LiteralPath app\src\main\AndroidManifest.xml -Encoding UTF8 -Raw
            if (($manifest | Select-String -Pattern '<manifest ' -AllMatches).Matches.Count -ne 1) { throw "Invalid manifest root in $module" }
            $manifest = $manifest.Replace('<manifest ', "<manifest package='$pkg' android:versionCode='$code' android:versionName='$version' ")
            $manifest = $manifest.Replace('<application', "<uses-sdk android:minSdkVersion='27' android:targetSdkVersion='27' /><application")
            $utf8 = [Text.UTF8Encoding]::new($false)
            [IO.File]::WriteAllText("$((Get-Location).Path)\out\AndroidManifest.xml", $manifest, $utf8)
            $config = 'package ' + $pkg + '; public final class BuildConfig { public static final String VERSION_NAME = "' + $version + '"; }'
            [IO.File]::WriteAllText("$((Get-Location).Path)\out\gen\BuildConfig.java", $config, $utf8)
            Build-AndroidApk out\AndroidManifest.xml app\src\main\res app\src\main\java $pkg $version $code
            if ($module -eq 'core') {
                & "$JavaHome\bin\javac.exe" --release 8 -encoding UTF-8 -classpath "out\classes;$AndroidJar" -d out\test checks\VoiceRegression.java checks\MicGateSelfTest.java
                Assert-AndroidStep
                & "$JavaHome\bin\java.exe" -cp "out\test;out\classes" com.lx04.ai.MicGateSelfTest
                Assert-AndroidStep
                & "$JavaHome\bin\java.exe" -cp "out\test;out\classes;$AndroidJar" com.lx04.ai.VoiceRegression
                Assert-AndroidStep
            }
            $signer = '4849ee2033836b387f822cc42f8c3653f0f157dce259db9803237a128349abf7'
            $name = Get-AndroidCanonicalApkName $pkg $version
            Publish-AndroidApk $KeyStore $keyAlias $storePass $keyPass $signer $name $candidate
            if (!$Unsigned) { $published += (Join-Path $candidate $name) }
        } finally { Pop-Location }
    }
    if (!$Unsigned) {
        $final = @($published | ForEach-Object { Get-Item -LiteralPath $_ -Force })
        if ($final.Count -ne 2) { throw 'DaAiAI release requires both core and settings APKs before commit.' }
        $created = $false
        $releaseLock = [Threading.Mutex]::new($false,'Global\LX04MicBridgeUpdate',[ref]$created)
        if (!$created) { throw 'Another update or service operation is in progress' }
        $backupDir = Join-Path $candidate 'backup'
        Assert-AndroidPlainPath $backupDir -Create
        $journal = @()
        try {
            foreach ($file in $final) {
                $dest = Join-Path $Artifacts $file.Name
                Assert-AndroidPlainPath $dest
                $bak = Join-Path $backupDir $file.Name
                $hadOld = Test-Path -LiteralPath $dest -PathType Leaf
                if ($hadOld) { [IO.File]::Replace($file.FullName,$dest,$bak) }
                else { [IO.File]::Move($file.FullName,$dest) }
                $journal += [pscustomobject]@{ Dest=$dest; Backup=$bak; HadOld=$hadOld; Candidate=$file.FullName }
            }
        } catch {
            $reason = $_.Exception.Message
            $rollback = @()
            for ($index = $journal.Count - 1; $index -ge 0; $index--) {
                $item = $journal[$index]
                try {
                    if ($item.HadOld) { [IO.File]::Replace($item.Backup,$item.Dest,$item.Candidate) }
                    else { [IO.File]::Move($item.Dest,$item.Candidate) }
                } catch { $rollback += "$($item.Dest): $($_.Exception.Message)" }
            }
            if ($rollback.Count) {
                $cleanCandidate = $false
                throw "$reason DaAiAI pair rollback incomplete. Inspect $candidate. $($rollback -join ' | ')"
            }
            throw
        }
        Write-Host 'Published DaAiAI core and settings as one verified batch.'
    }
} finally {
    if ($releaseLock) { $releaseLock.Dispose() }
    if ($cleanCandidate -and (Test-Path -LiteralPath $candidate)) { Remove-Item -LiteralPath $candidate -Recurse -Force -ErrorAction SilentlyContinue }
    $env:JAVA_HOME = $oldJavaHome
    $env:LX04_BUILD_STORE_PASS = $oldStorePass
    $env:LX04_BUILD_KEY_PASS = $oldKeyPass
}
