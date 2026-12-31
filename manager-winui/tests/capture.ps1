# Exercise the actual packaged app. The five reference captures use a 1174 x 827 client at 96 DPI.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$exe = [IO.Path]::GetFullPath("$PSScriptRoot\..\pc\artifacts\LX04Manager\LX04Manager.exe")
$work = [IO.Path]::GetFullPath("$PSScriptRoot\..\build")
$env:TEMP = $env:TMP = $work
$pages = 'overview','mic','device','daai','settings'
function Invoke-LXSmoke([string]$Target) {
    $arguments = '--smoke-test --smoke-log "' + $work + '\LX04Manager-smoke-test.log"'
    if ($Target) { $arguments += ' --capture-dir "' + $Target + '"' }
    # Use the same logical processor for both captures to avoid subpixel rounding differences.
    $runner = [Diagnostics.Process]::GetCurrentProcess()
    $affinity = $runner.ProcessorAffinity
    try {
        if ($Target) {
            $mask = $affinity.ToInt64()
            $runner.ProcessorAffinity = [IntPtr]($mask -band (-$mask))
        }
        $p = Start-Process -FilePath $exe -ArgumentList $arguments -WindowStyle Hidden -PassThru
    } finally {
        $runner.ProcessorAffinity = $affinity
    }
    if (!$p.WaitForExit(30000)) { $p.Kill(); throw 'Manager smoke test timed out' }
    $result = Get-Content -LiteralPath "$work\LX04Manager-smoke-test.log" -Encoding UTF8 -Raw
    Write-Host "$arguments exit=$($p.ExitCode) $result"
    if ($p.ExitCode -ne 0 -or $result -notmatch '5/5 pages rendered') { throw 'Smoke test failed' }
}
Invoke-LXSmoke
$seen = @{}
foreach ($run in 'validation','repeat') {
    $folder = Join-Path $work $run
    $start = [DateTime]::UtcNow
    Invoke-LXSmoke $folder
    $fresh = @(Get-ChildItem -LiteralPath $folder -Filter '*.png' -File | Where-Object LastWriteTimeUtc -ge $start)
    if ($fresh.Count -ne $pages.Count) { throw "Unexpected capture count $($fresh.Count)" }
    for ($i=0; $i -lt $pages.Count; $i++) {
        $path = Join-Path $folder "$i.png"
        $png = [Drawing.Image]::FromFile($path)
        try {
            if ($png.Width -ne 1174 -or $png.Height -ne 827 -or $png.RawFormat.Guid -ne [Drawing.Imaging.ImageFormat]::Png.Guid) {
                throw "Unexpected capture geometry or format for $path"
            }
        } finally { $png.Dispose() }
        $hash = (Get-FileHash -LiteralPath $path).Hash
        if ($run -eq 'validation') {
            if ($seen.ContainsValue($hash)) { throw "Duplicate page $i" }
            $seen[$i] = $hash
        } elseif ($seen[$i] -ne $hash) { throw "Capture changed between runs for $($pages[$i])" }
        Write-Host "$($pages[$i]) 1174x827 $hash"
    }
}
