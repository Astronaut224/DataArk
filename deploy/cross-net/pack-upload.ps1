# 载数方舟（DataArk）—— 跨网测试环境：上传部署文件到服务器（PowerShell 入口）
# =============================================================================
# 作用同 deploy/cross-net/pack-upload.sh，但会自动调用 Git Bash，
# 避免 PowerShell 里 `bash` 落到 WSL（未装发行版时报 /bin/bash 找不到）。
#
# 用法（PowerShell，仓库根目录；会提示输入服务器登录密码）：
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\pack-upload.ps1
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\pack-upload.ps1 -Server deploy@<server-ip>
# =============================================================================

param(
    [string]$Server = "",
    [string]$RemoteDir = ""
)

$ErrorActionPreference = "Stop"

function Write-Step($m) { Write-Host "[dataark] $m" -ForegroundColor Cyan }
function Write-Fail($m) { Write-Host "[dataark][失败] $m" -ForegroundColor Red; exit 1 }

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
    $git = Get-Command git -ErrorAction SilentlyContinue
    if ($git) {
        $guess = Join-Path (Split-Path (Split-Path $git.Source -Parent) -Parent) "bin\bash.exe"
        if (Test-Path $guess) { return $guess }
    }
    return $null
}

$bash = Find-GitBash
if (-not $bash) {
    Write-Fail "找不到 Git Bash。请安装 Git for Windows，或改用 Git Bash 终端执行 deploy/cross-net/pack-upload.sh"
}
Write-Step "使用 Git Bash：$bash"

$root = Split-Path (Split-Path (Split-Path $PSCommandPath -Parent) -Parent) -Parent
if (-not (Test-Path (Join-Path $root "deploy\cross-net\pack-upload.sh"))) {
    Write-Fail "没找到 deploy\cross-net\pack-upload.sh，确认仓库完整"
}
Set-Location $root

if ($Server) { $env:DATAARK_SERVER = $Server }
if ($RemoteDir) { $env:DATAARK_REMOTE_DIR = $RemoteDir }

Write-Step "执行：bash deploy/cross-net/pack-upload.sh"
& $bash "deploy/cross-net/pack-upload.sh"
if ($LASTEXITCODE -ne 0) { Write-Fail "上传脚本返回 $LASTEXITCODE" }
