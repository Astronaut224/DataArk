# 载数方舟（DataArk）—— 跨网测试环境：本机构建镜像（PowerShell 入口）
# =============================================================================
# 为什么要有这个文件：
#   Windows 的 PowerShell 里 `bash` 通常指向 **WSL 的 bash**。如果没装 Linux 发行版，
#   直接 `bash deploy/cross-net/build-images.sh` 会报：
#     <3>WSL (10 - Relay) ERROR: CreateProcessCommon:818: execvpe(/bin/bash) failed
#   另外 PowerShell 也不认 `VAR=value bash ...` 这种前缀赋值语法。
#   本脚本自动找到 **Git Bash** 并把参数/环境变量传进去，省掉这些坑。
#
# 用法（在 PowerShell 里，仓库根目录）：
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -SaveOnly
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -Mirror
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -Tag 0.2.1
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\build-images.ps1 -NoMavenMirror
# =============================================================================

param(
    [string]$Tag = "",
    # 默认走阿里云：实测中央仓库约 94 KB/s，阿里云约 4.2 MB/s（差 45 倍）
    [string]$MavenMirror = "https://maven.aliyun.com/repository/public",
    # 额外构建「带 Flink 1.20.1 + Flink CDC 3.7.0」的镜像（约 700MB），用于 CDC 实时同步测试
    [switch]$WithCdc,
    # CDC 发行版目录（含 bin/flink-cdc.sh）；不填则自动探测常见位置
    [string]$CdcDist = "",
    [switch]$SaveOnly,
    [switch]$Mirror,
    [switch]$NoMavenMirror
)

$ErrorActionPreference = "Stop"

function Write-Step($m) { Write-Host "[dataark] $m" -ForegroundColor Cyan }
function Write-Fail($m) { Write-Host "[dataark][失败] $m" -ForegroundColor Red; exit 1 }

# ---- 找 Git Bash（WSL 的 bash 不能用：里面通常没有 /bin/bash） ----
function Find-GitBash {
    $candidates = @(
        "$env:ProgramFiles\Git\bin\bash.exe",
        "${env:ProgramFiles(x86)}\Git\bin\bash.exe",
        "$env:LOCALAPPDATA\Programs\Git\bin\bash.exe",
        "D:\Program Files\Git\bin\bash.exe"
    )
    foreach ($c in $candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    # 顺便从 git 命令反推
    $git = Get-Command git -ErrorAction SilentlyContinue
    if ($git) {
        $guess = Join-Path (Split-Path (Split-Path $git.Source -Parent) -Parent) "bin\bash.exe"
        if (Test-Path $guess) { return $guess }
    }
    return $null
}

$bash = Find-GitBash
if (-not $bash) {
    Write-Fail "找不到 Git Bash。请安装 Git for Windows（https://git-scm.com/download/win），或改用 Git Bash 终端直接执行 deploy/cross-net/build-images.sh"
}
Write-Step "使用 Git Bash：$bash"

# ---- 仓库根（本脚本位于 <root>/deploy/cross-net/） ----
$root = Split-Path (Split-Path (Split-Path $PSCommandPath -Parent) -Parent) -Parent
if (-not (Test-Path (Join-Path $root "deploy\cross-net\build-images.sh"))) {
    Write-Fail "没找到 deploy\cross-net\build-images.sh，确认仓库完整"
}
Set-Location $root

# ---- 环境变量 ----
if (-not $NoMavenMirror -and $MavenMirror) {
    $env:DATAARK_MAVEN_MIRROR = $MavenMirror
    Write-Step "Maven 镜像源：$MavenMirror"
} else {
    Remove-Item Env:DATAARK_MAVEN_MIRROR -ErrorAction SilentlyContinue
    Write-Step "Maven 镜像源：未设置（走中央仓库，国内可能很慢）"
}
if ($Tag) { $env:DATAARK_TAG = $Tag; Write-Step "镜像 tag：$Tag" }

# ---- 组装参数并调用 ----
$shArgs = @("deploy/cross-net/build-images.sh")
if ($SaveOnly) { $shArgs += "--save-only" }
if ($Mirror) { $shArgs += "--mirror" }
if ($WithCdc) { $shArgs += "--with-cdc" }
if ($Tag) { $shArgs += @("--tag", $Tag) }
if ($CdcDist) { $env:DATAARK_CDC_DIST = $CdcDist; Write-Step "CDC 发行版：$CdcDist" }

Write-Step "执行：bash $($shArgs -join ' ')"
& $bash @shArgs
if ($LASTEXITCODE -ne 0) { Write-Fail "构建脚本返回 $LASTEXITCODE" }
