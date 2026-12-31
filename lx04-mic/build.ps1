# JDK 11+ and Android command-line tools. -TestOnly needs only a JDK.
param(
    [string]$ArtifactName = '',
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$BuildTools,
    [string]$AndroidJar,
    [string]$SdkRoot = $env:ANDROID_HOME,
    [string]$KeyStore = "$PSScriptRoot\key.jks",
    [string]$KeyAlias = 'lx04',
    [switch]$TestOnly,
    [switch]$Unsigned
)
$ErrorActionPreference = 'Stop'
if (!$SdkRoot) { $SdkRoot = $env:ANDROID_SDK_ROOT }
$SuiteRoot = $PSScriptRoot
$Artifacts = Join-Path $PSScriptRoot 'artifacts'
. "$PSScriptRoot\AndroidBuild.ps1"
if (!$TestOnly -and !$Unsigned -and (Test-Path -LiteralPath $KeyStore)) {
    $KeyStore = (Resolve-Path -LiteralPath $KeyStore).Path
}
Push-Location $PSScriptRoot
try {
    Initialize-AndroidBuild
    New-AndroidOutput
    $pure = 'Dsp','Echo','Adpcm','Adb','Net','MicState','MicCue','OrbBounds','BroadcastControl' |
        ForEach-Object { "src\com\lx04\mic\$_.java" }
    & "$JavaHome\bin\javac.exe" --release 8 -encoding UTF-8 -d out\test $pure test\com\lx04\mic\SelfTest.java test\com\lx04\mic\AdbTest.java
    Assert-AndroidStep
    $cueSource = Get-Content -Raw -Encoding UTF8 src\com\lx04\mic\CuePlayer.java
    $cueCode = $cueSource -replace '(?s)/\*.*?\*/|//[^\r\n]*', ' '
    if ($cueCode -match 'Audio_?Focus') {
        throw 'CuePlayer.java must not request, abandon or manage Android audio focus.'
    }
    if ($cueCode -match '\b(AudioTrack|MediaPlayer)\b') {
        throw "CuePlayer.java uses $($Matches[1]). Use SoundPool to avoid disrupting PC A2DP on Android 8.1."
    }
    if ($cueCode -notmatch '\bnew\s+(?:android\.media\.)?SoundPool\s*(?:\.\s*Builder\s*)?\(') {
        throw 'CuePlayer.java must create a SoundPool for local microphone cues.'
    }
    & "$JavaHome\bin\java.exe" -cp out\test com.lx04.mic.SelfTest
    Assert-AndroidStep
    & "$JavaHome\bin\java.exe" -cp out\test com.lx04.mic.AdbTest
    Assert-AndroidStep
    if ($TestOnly) { return }
    Build-AndroidApk AndroidManifest.xml res src 'com.lx04.mic' '1.0.0' 10000 -Mic
    $storePass = $env:LX04_MIC_STORE_PASSWORD
    if (!$storePass) { $storePass = 'android' }
    $keyPass = $env:LX04_MIC_KEY_PASSWORD
    if (!$keyPass) { $keyPass = $storePass }
    $canonical = Get-AndroidCanonicalApkName 'com.lx04.mic' '1.0.0'
    if ($ArtifactName -and $ArtifactName -ne $canonical) { throw "ArtifactName must be $canonical for com.lx04.mic" }
    Publish-AndroidApk $KeyStore $KeyAlias $storePass $keyPass '9faaedf2c9460777d53d7800cce35ed34df06043ea39c663124835857e336f05' $canonical
    if (!$Unsigned) { Copy-Item -LiteralPath out\candidate.apk -Destination lx04-mic.apk -Force }
} finally { Pop-Location }
