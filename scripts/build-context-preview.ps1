param(
    [ValidateSet('arm64-v8a', 'x86_64')][string]$Abi = 'arm64-v8a',
    [string]$OutputDirectory = '.codex-artifacts/preview-delivery',
    [string]$SdkDirectory = ''
)
$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $SdkDirectory) { $SdkDirectory = $env:ANDROID_SDK_ROOT }
if (-not $SdkDirectory) { $SdkDirectory = $env:ANDROID_HOME }
if (-not $SdkDirectory -and $env:LOCALAPPDATA) { $SdkDirectory = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
if (-not (Test-Path -LiteralPath (Join-Path $SdkDirectory 'build-tools'))) { throw '请指定 Android SDK 目录：-SdkDirectory' }
Push-Location $repoRoot
try {
    # IDE ABI selection otherwise adds testOnly=true, which requires adb install -t.
    $gradleArguments = @(':app:assemblePreview', "-Pandroid.injected.build.abi=$Abi",
        '-Pandroid.injected.testOnly=false', '--no-daemon', '--console', 'plain')
    & (Join-Path $repoRoot 'gradlew.bat') @gradleArguments
    if ($LASTEXITCODE -ne 0) { throw '预览版构建失败' }
    $metadataFile = Join-Path $repoRoot 'app/build/intermediates/apk/preview/output-metadata.json'
    $metadata = Get-Content -LiteralPath $metadataFile -Raw -Encoding UTF8 | ConvertFrom-Json
    $entry = @($metadata.elements | Where-Object { $_.filters.value -contains $Abi })
    if ($entry.Count -ne 1) { throw '找不到本次构建的独立 APK' }
    $apk = Join-Path (Split-Path -Parent $metadataFile) $entry[0].outputFile
    $outputRoot = [IO.Path]::GetFullPath((Join-Path $repoRoot $OutputDirectory))
    New-Item -ItemType Directory -Path $outputRoot -Force | Out-Null
    $deliveredApk = Join-Path $outputRoot "CyIME-preview-$Abi.apk"
    $receipt = Join-Path $outputRoot "$Abi-verification.json"
    # Verify before publishing; a failed build/check leaves the previous deliverable in place.
    python (Join-Path $PSScriptRoot 'verify_installable_apk.py') $apk --sdk $SdkDirectory `
        --package com.cyletix.cyime.preview --abi $Abi --receipt $receipt
    if ($LASTEXITCODE -ne 0) { throw '安装包验证失败，未更新交付文件' }
    Copy-Item -LiteralPath $apk -Destination $deliveredApk -Force
    Write-Output "已生成：$deliveredApk"
} finally { Pop-Location }
