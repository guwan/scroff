﻿# Scroff Win10/11 构建脚本
# 自动定位项目并发布 64 位 .NET 8 版本（Win 10/11 64位）
#
# 用法：
#   .\build-win10.ps1                            # 默认 Release | win-x64
#   .\build-win10.ps1 -Configuration Debug
#   .\build-win10.ps1 -Rid win-x64 -SelfContained $false
#
# 发布成功后自动打包为 dist\Scroff-<版本>-<Rid>.zip（zip 内为扁平文件，可直接上传更新站点）

param(
    [string]$Configuration = "Release",
    [string]$Rid = "win-x64",
    [bool]$SelfContained = $false
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$project = Join-Path $projectRoot "windows\Scroff\Scroff.csproj"

if (-not (Test-Path $project)) {
    Write-Error "找不到项目文件: $project"
    exit 1
}

# --- 定位 dotnet -----------------------------------------------------------
$dotnet = $null
$cmd = Get-Command dotnet -ErrorAction SilentlyContinue
if ($cmd) {
    $dotnet = $cmd.Source
} else {
    $candidates = @(
        "${env:ProgramFiles}\dotnet\dotnet.exe",
        "${env:ProgramFiles(x86)}\dotnet\dotnet.exe",
        "$env:LOCALAPPDATA\Microsoft\dotnet\dotnet.exe"
    ) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if ($candidates) { $dotnet = $candidates }
}

if (-not $dotnet) {
    Write-Error @"
未找到 dotnet CLI。请安装 .NET 8 SDK：
  https://dotnet.microsoft.com/zh-cn/download/dotnet/8.0
"@
    exit 1
}

# --- 发布 ------------------------------------------------------------------
$selfContainedArg = if ($SelfContained) { "true" } else { "false" }
$outputDir = Join-Path $projectRoot "windows\publish"

# 清空旧发布目录，避免上次构建的残留文件混入 zip 包
if (Test-Path $outputDir) {
    Remove-Item (Join-Path $outputDir '*') -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "dotnet    : $dotnet" -ForegroundColor Cyan
Write-Host "项目     : $project" -ForegroundColor Cyan
Write-Host "配置     : $Configuration | $Rid | self-contained=$selfContainedArg" -ForegroundColor Cyan
Write-Host "输出目录  : $outputDir" -ForegroundColor Cyan
Write-Host ""

& $dotnet publish $project `
    -c $Configuration `
    -r $Rid `
    --self-contained $selfContainedArg `
    -o $outputDir
if ($LASTEXITCODE -ne 0) {
    Write-Error "发布失败 (ExitCode=$LASTEXITCODE)"
    exit $LASTEXITCODE
}

# --- 打包 zip ----------------------------------------------------------------
$csprojText = Get-Content $project -Raw
$version = "unknown"
if ($csprojText -match '<InformationalVersion>([^<]+)</InformationalVersion>') {
    $version = $Matches[1]
} else {
    Write-Warning "csproj 中未找到 InformationalVersion，zip 文件名将不含真实版本号"
}
$distDir = Join-Path $projectRoot "dist"
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$zipPath = Join-Path $distDir "Scroff-$version-$Rid.zip"
Compress-Archive -Path (Join-Path $outputDir '*') -DestinationPath $zipPath -Force
$zipSize = '{0:N1} MB' -f ((Get-Item $zipPath).Length / 1MB)

Write-Host ""
Write-Host "发布成功！" -ForegroundColor Green
Write-Host "产物目录: $outputDir" -ForegroundColor Green
Write-Host "zip 包  : $zipPath ($zipSize)" -ForegroundColor Green
Write-Host "可上传 zip 到更新站点，或将产物目录拷贝到 Win 10/11 64位 目标机器。" -ForegroundColor Green
if (-not $SelfContained) {
    Write-Host "（目标机器需安装 .NET 8 Desktop Runtime：https://dotnet.microsoft.com/zh-cn/download/dotnet/8.0）" -ForegroundColor Yellow
}
