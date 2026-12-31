# Validate rejects against a private manifest. No deployment or edits to actual release files.
param([string]$Manifest)
$ErrorActionPreference = 'Stop'
$repo = [IO.Path]::GetFullPath("$PSScriptRoot\..")
. "$repo\tools\Release-Files.ps1"
if (!$Manifest) { $Manifest = "$repo\$managerDir\SHA256SUMS.txt" }
$original = @(Get-Content -LiteralPath $Manifest -Encoding ASCII)
$SuiteRoot = [IO.Path]::GetFullPath("$PSScriptRoot\..\build\release-fixture")
Assert-LXPlainPath "$SuiteRoot\$managerDir"
$null = [IO.Directory]::CreateDirectory("$SuiteRoot\$managerDir")
$file = "$SuiteRoot\$managerDir\SHA256SUMS.txt"
function Assert-LXRejectedManifest([string[]]$Lines) {
    Set-Content -LiteralPath $file -Value $Lines -Encoding ASCII
    try { $null = Get-LXReleaseNames $managerDir }
    catch {
        if ($_.Exception.Message -match '^(Invalid manager release path|Incomplete runtime|Duplicate manager paths)') { return }
        throw
    }
    throw 'Unexpected manager payload accepted'
}
foreach ($name in 'DeploymentAgent.exe','RestartAgent.exe','ja-JP/Microsoft.ui.xaml.dll.mui',
                 'en-GB/Microsoft.UI.Xaml.Phone.dll.mui','../old.dll','obsolete.winmd') {
    Assert-LXRejectedManifest ($original + (('0' * 64) + "  $name"))
}
Assert-LXRejectedManifest ($original + $original[0])
foreach ($prefix in 'en-US/','zh-CN/','resources.pri','vcruntime140_1.dll') {
    Assert-LXRejectedManifest @($original | Where-Object { $_.Substring(66) -notlike "$prefix*" })
}
Write-Host 'Release whitelist passed: agents, locales, non-runtime entries, duplicates, missing dependencies'
