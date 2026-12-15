# Publishes TruePhoneCam as a standalone Windows build.
#
#   .\publish.ps1                 -> dist\TruePhoneCam-win-x64\ + .zip
#                                    (needs ffmpeg installed; cleanest vs AV)
#   .\publish.ps1 -WithFfmpeg      -> ships ffmpeg.exe too: "just works" on a
#                                    fresh machine, slightly higher AV risk
#   .\publish.ps1 -FrameworkDependent -> smaller, needs the .NET 8 Desktop Runtime
param(
    [switch]$FrameworkDependent,
    [switch]$WithFfmpeg
)

$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
Push-Location $here
try {
    $rid = 'win-x64'
    $name = if ($WithFfmpeg) { 'TruePhoneCam-win-x64-full' } else { 'TruePhoneCam-win-x64' }
    $dist = Join-Path $here '..\dist'
    $out = Join-Path $dist $name

    if (Test-Path $out) { Remove-Item $out -Recurse -Force }

    $selfContained = if ($FrameworkDependent) { 'false' } else { 'true' }
    $bundle = if ($WithFfmpeg) { 'true' } else { 'false' }

    if ($WithFfmpeg -and -not (Test-Path (Join-Path $here 'tools\ffmpeg.exe'))) {
        throw "tools\ffmpeg.exe not found - place it there to use -WithFfmpeg"
    }

    Write-Host "=== publishing $rid (self-contained=$selfContained, ffmpeg=$bundle) ==="
    dotnet publish TruePhoneCam.csproj `
        -c Release `
        -r $rid `
        --self-contained $selfContained `
        -p:PublishSingleFile=false `
        -p:DebugType=none `
        -p:BundleFfmpeg=$bundle `
        --nologo
    if ($LASTEXITCODE -ne 0) { throw "dotnet publish failed ($LASTEXITCODE)" }

    $publishDir = Join-Path $here "bin\Release\net8.0-windows\$rid\publish"
    if (-not (Test-Path $publishDir)) { throw "publish output missing: $publishDir" }

    New-Item -ItemType Directory -Force $out | Out-Null
    Copy-Item "$publishDir\*" $out -Recurse -Force

    # Never ship symbols. ffmpeg.exe survives here only when asked for.
    Get-ChildItem $out -Recurse -File -Include *.pdb |
        ForEach-Object { Write-Host "  dropping $($_.Name)"; Remove-Item $_.FullName -Force }

    if ($WithFfmpeg) {
        if (-not (Test-Path (Join-Path $out 'ffmpeg.exe'))) { throw "ffmpeg.exe missing from publish output" }
        Write-Host "  bundled ffmpeg.exe + ffmpeg-LICENSE.txt"
    }

    # The driver must sit in the exact layout the app expects (driver\<arch>\).
    $arch = 'x64'
    $srcDriver = Join-Path $here "..\pcdriver\$arch\PhoneCamVC.dll"
    if (-not (Test-Path $srcDriver)) { throw "driver missing: $srcDriver" }
    New-Item -ItemType Directory -Force (Join-Path $out "driver\$arch") | Out-Null
    Copy-Item $srcDriver (Join-Path $out "driver\$arch\PhoneCamVC.dll") -Force

    # Regenerate the hashes users can verify a download against.
    $hashes = Get-ChildItem $out -Recurse -File |
        Sort-Object FullName |
        ForEach-Object {
            $rel = $_.FullName.Substring($out.Length + 1)
            $h = (Get-FileHash $_.FullName -Algorithm SHA256).Hash
            "{0}  {1}" -f $h, $rel
        }
    $hashes | Set-Content (Join-Path $out 'SHA256SUMS.txt') -Encoding ascii

    $zip = Join-Path $dist "$name.zip"
    if (Test-Path $zip) { Remove-Item $zip -Force }
    Compress-Archive -Path $out -DestinationPath $zip -CompressionLevel Optimal

    Write-Host ""
    Write-Host "=== done ==="
    Write-Host ("  folder : {0}" -f $out)
    Write-Host ("  zip    : {0} ({1:N1} MB)" -f $zip, ((Get-Item $zip).Length / 1MB))
    Write-Host ("  files  : {0}" -f (Get-ChildItem $out -Recurse -File).Count)
}
finally {
    Pop-Location
}
