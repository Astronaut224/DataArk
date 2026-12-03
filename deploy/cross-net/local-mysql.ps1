# 载数方舟（DataArk）—— 跨网测试环境：本机 MySQL 8.0 源库一键启动（Windows / PowerShell）
# =============================================================================
# 作用：用 Docker Desktop 在【你本机】起一个带 binlog 的 MySQL 8.0，供服务器上的
#       平台跨网访问（C 方案：MySQL 在 A 机、Doris 与平台在 B 机）。
#
# 用法（PowerShell，不需要管理员权限；Docker Desktop 必须已启动）：
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1 -ShowCredentials
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1 -Status
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1 -Stop
#   powershell -ExecutionPolicy Bypass -File deploy\cross-net\local-mysql.ps1 -Recreate
#
# 设计要点（都是踩出来的）：
#   1. **幂等**：容器已存在也照样继续走「等就绪 → 补初始化 → 打印凭据」，
#      绝不因为"已在运行"就默默退出（曾因此让人看不到账号密码）。
#   2. **凭据可查**：root 密码从 docker inspect 的环境变量恢复；
#      CDC 账号密码首次生成后写入凭据文件，之后反复可查（-ShowCredentials）。
#   3. 不要给容器加 --memory：4.15 内核 + cgroup v1 下 mysqld 初始化完就不再 ready；
#      限内存请用 --innodb-buffer-pool-size。
#   4. 首次初始化可能慢到 10 分钟级，脚本最多等 900 秒。
#   5. MySQL 8.4 移除了 SHOW MASTER STATUS，Debezium 拿不到位点 —— 固定用 8.0。
# =============================================================================

param(
    [int]$Port = 13306,
    [string]$ContainerName = "dataark-local-mysql",
    [string]$DataDir = "D:\dataark\mysql",
    [string]$Database = "ark_demo",
    [string]$CdcUser = "ark_cdc",
    [string]$CdcPassword = "",      # 留空则：优先用凭据文件里的；没有就生成
    [string]$RootPassword = "",     # 留空则：从容器环境变量恢复；没有就生成
    [int]$WaitSeconds = 900,
    [switch]$Status,
    [switch]$Stop,
    [switch]$Recreate,
    [switch]$ShowCredentials
)

# 注意：本脚本大量调用原生命令（docker）。Windows PowerShell 5.1 会把原生命令写到
# stderr 的普通提示（例如 mysql 的 "Using a password on the command line" 警告）
# 当作 ErrorRecord，在 ErrorActionPreference=Stop 下会**直接中断脚本**。
# 因此这里用 Continue，并对每个关键调用显式检查 $LASTEXITCODE。
$ErrorActionPreference = "Continue"

# 凭据文件放在数据目录旁边（数据目录本身会被 MySQL 初始化）
$CredFile = Join-Path (Split-Path $DataDir -Parent) "dataark-mysql-credentials.txt"

function Write-Step($m) { Write-Host "[dataark] $m" -ForegroundColor Cyan }
function Write-Warn($m) { Write-Host "[dataark][警告] $m" -ForegroundColor Yellow }
function Write-Fail($m) { Write-Host "[dataark][失败] $m" -ForegroundColor Red; exit 1 }

function New-RandomPassword([int]$Length = 16) {
    # 只用字母数字：避免密码里的引号/符号在 SQL 与命令行里被解释
    $chars = 'abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789'
    $bytes = New-Object byte[] $Length
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    return -join ($bytes | ForEach-Object { $chars[$_ % $chars.Length] })
}

function Get-LocalIPv4 {
    # 取「默认路由所在网卡」的地址：那才是服务器能回连到的业务网卡。
    # 踩过的坑：直接按枚举顺序取会拿到零信任/虚拟网卡（实测拿到 SDP-TUNDev 的 <vpn-ip>，
    # 服务器根本连不上），而真正的 WLAN 地址 <dev-machine-ip> 排在后面。
    $defaultRoute = Get-NetRoute -DestinationPrefix "0.0.0.0/0" -ErrorAction SilentlyContinue |
        Sort-Object -Property RouteMetric | Select-Object -First 1
    if ($defaultRoute) {
        $addr = Get-NetIPAddress -AddressFamily IPv4 -InterfaceIndex $defaultRoute.InterfaceIndex -ErrorAction SilentlyContinue |
            Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } |
            Select-Object -First 1
        if ($addr) { return $addr.IPAddress }
    }

    # 兜底：排除明显不是业务网卡的（虚拟网卡 / 隧道 / 链路本地 / docker 网段）
    $virtualPattern = "vEthernet|VMnet|Loopback|WSL|SDP|aTrust|TAP|VPN|蓝牙|Bluetooth"
    $candidates = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object {
            $_.IPAddress -notlike "127.*" -and
            $_.IPAddress -notlike "169.254.*" -and
            $_.IPAddress -notlike "172.1[7-9].*" -and
            $_.IPAddress -notlike "172.2[0-9].*" -and
            $_.IPAddress -notlike "172.3[01].*" -and
            $_.InterfaceAlias -notmatch $virtualPattern -and
            $_.PrefixOrigin -ne "WellKnown"
        } | Sort-Object -Property @{ Expression = { $_.InterfaceAlias } }
    if ($candidates) { return ($candidates | Select-Object -First 1).IPAddress }
    return "<本机IP>"
}

function Get-RootPasswordFromContainer {
    # 容器创建时把 MYSQL_ROOT_PASSWORD 写进了 Env，这里可以可靠地取回来
    $envs = & docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' $ContainerName 2>$null
    $line = $envs | Where-Object { $_ -like 'MYSQL_ROOT_PASSWORD=*' } | Select-Object -First 1
    if ($line) { return ($line -replace '^MYSQL_ROOT_PASSWORD=', '').Trim() }
    return ""
}

function Read-CredFile {
    $c = @{}
    if (Test-Path $CredFile) {
        foreach ($line in Get-Content $CredFile -Encoding UTF8) {
            if ($line -match '^\s*([A-Za-z_]+)\s*=\s*(.*)$') { $c[$Matches[1]] = $Matches[2].Trim() }
        }
    }
    return $c
}

function Write-CredFile($rootPwd, $cdcPwd) {
    $dir = Split-Path $CredFile -Parent
    if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
    $ip = Get-LocalIPv4
    $lines = @(
        "# 载数方舟测试用 MySQL 连接信息（由 local-mysql.ps1 生成）",
        "# 生成时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')",
        "# 这是测试库，不要放真实数据；文件含明文口令，勿提交到仓库、勿外传。",
        "HOST=$ip",
        "PORT=$Port",
        "DATABASE=$Database",
        "CDC_USER=$CdcUser",
        "CDC_PASSWORD=$cdcPwd",
        "ROOT_PASSWORD=$rootPwd"
    )
    [System.IO.File]::WriteAllText($CredFile, ($lines -join "`r`n") + "`r`n", (New-Object System.Text.UTF8Encoding($false)))
}

# ------------------------------------------------------------------ Docker 就绪
Write-Step "检查 Docker Desktop"
& docker info 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Fail "Docker 没有运行。请先启动 Docker Desktop（开始菜单搜索 Docker Desktop），等托盘图标变绿后重试。"
}
Write-Step ("Docker 已就绪：" + ((& docker version --format '{{.Server.Version}}') -join ""))

# ------------------------------------------------------------------ 仅状态查询
if ($Status) {
    $rows = & docker ps -a --filter "name=^/${ContainerName}$" --format "{{.Names}}`t{{.Status}}`t{{.Ports}}"
    if (-not $rows) { Write-Host "容器 $ContainerName 不存在（尚未创建）" } else { Write-Host $rows }
    if (Test-Path $CredFile) { Write-Host "凭据文件：$CredFile（用 -ShowCredentials 查看）" }
    exit 0
}

if ($Stop) {
    Write-Step "停止并移除容器 $ContainerName（数据目录与凭据文件保留）"
    & docker rm -f $ContainerName 2>$null | Out-Null
    Write-Step "已停止。下次重新运行本脚本即可恢复（数据在 $DataDir）"
    exit 0
}

# ------------------------------------------------------------------ 容器是否存在
$existingState = & docker ps -a --filter "name=^/${ContainerName}$" --format "{{.State}}"
$existingState = ($existingState | Select-Object -First 1)
if ($existingState -eq "running") {
    Write-Warn "容器 $ContainerName 已在运行，跳过创建（下面会继续检查并补齐初始化）"
} elseif ($existingState) {
    Write-Step "发现已停止的容器，直接启动"
    & docker start $ContainerName | Out-Null
}

# ------------------------------------------------------------------ 创建（需要时）
if ($Recreate -and $existingState) {
    Write-Step "按 -Recreate 移除旧容器（数据目录 $DataDir 保留）"
    & docker rm -f $ContainerName 2>$null | Out-Null
    $existingState = ""
}

$needCreate = -not ($existingState -eq "running" -or $existingState)
if (-not $existingState) { $needCreate = $true } else { $needCreate = $false }

if ($needCreate) {
    # 凭据优先复用文件，避免每次重跑都改密码
    $cred = Read-CredFile
    if ([string]::IsNullOrWhiteSpace($RootPassword)) {
        if ($cred.ContainsKey('ROOT_PASSWORD') -and $cred['ROOT_PASSWORD']) { $RootPassword = $cred['ROOT_PASSWORD'] }
        else { $RootPassword = "Root" + (New-RandomPassword 14) }
    }
    if ([string]::IsNullOrWhiteSpace($CdcPassword)) {
        if ($cred.ContainsKey('CDC_PASSWORD') -and $cred['CDC_PASSWORD']) { $CdcPassword = $cred['CDC_PASSWORD'] }
        else { $CdcPassword = "Cdc" + (New-RandomPassword 14) }
    }

    New-Item -ItemType Directory -Force -Path $DataDir | Out-Null
    Write-Step "创建容器 $ContainerName（端口 $Port，数据目录 $DataDir）"

    $runArgs = @(
        "run", "-d",
        "--name", $ContainerName,
        "--restart", "unless-stopped",
        "-p", "${Port}:3306",
        "-v", "${DataDir}:/var/lib/mysql",
        "-e", "MYSQL_ROOT_PASSWORD=$RootPassword",
        "-e", "MYSQL_DATABASE=$Database",
        "mysql:8.0",
        # ---- binlog：全量快照 + 增量同步的必要条件 ----
        "--server-id=1",
        "--log-bin=mysql-bin",
        "--binlog-format=ROW",
        "--binlog-row-image=FULL",
        # ---- 内存：容器不设 --memory，改用 mysqld 自身参数 ----
        "--innodb-buffer-pool-size=256M",
        "--max-connections=50",
        # ---- 跨网时区：容器默认 UTC，CDC 的 server-time-zone 必须与之一致 ----
        "--default-time-zone=+00:00"
    )
    $output = & docker @runArgs 2>&1
    if ($LASTEXITCODE -ne 0) { Write-Fail "创建容器失败：$output" }
}

# ------------------------------------------------------------------ 等就绪（已运行的容器也要确认真的可用）
Write-Step "确认 MySQL 就绪（首次初始化可能要 5~10 分钟，最多等 $WaitSeconds 秒）"
$ready = $false
$elapsed = 0
while ($elapsed -lt $WaitSeconds) {
    # 用容器自己的 MYSQL_ROOT_PASSWORD 环境变量认证，既不用在命令行暴露口令，
    # 也不会触发 "Using a password on the command line can be insecure" 警告。
    $ping = & docker exec $ContainerName sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping --silent' 2>&1
    if ($LASTEXITCODE -eq 0) { $ready = $true; break }
    Start-Sleep -Seconds 10
    $elapsed += 10
    if ($elapsed % 60 -eq 0) { Write-Host "  ... 已等待 $elapsed 秒" }
    $state = & docker inspect -f '{{.State.Status}}' $ContainerName 2>$null
    if ($state -eq "exited") { Write-Fail "容器已退出，用以下命令看原因：docker logs $ContainerName" }
}
if (-not $ready) { Write-Fail "等待超时。排查：docker logs --tail 50 $ContainerName" }
Write-Step "MySQL 已就绪"

# ------------------------------------------------------------------ 恢复/确定密码
if ([string]::IsNullOrWhiteSpace($RootPassword)) {
    $RootPassword = Get-RootPasswordFromContainer
    if ([string]::IsNullOrWhiteSpace($RootPassword)) {
        Write-Fail "无法从容器环境变量恢复 root 密码。请用 -Recreate 重建，或手工指定 -RootPassword"
    }
    Write-Step "已从容器环境变量恢复 root 密码"
}

$cred = Read-CredFile
if ([string]::IsNullOrWhiteSpace($CdcPassword)) {
    if ($cred.ContainsKey('CDC_PASSWORD') -and $cred['CDC_PASSWORD']) { $CdcPassword = $cred['CDC_PASSWORD'] }
    else { $CdcPassword = "Cdc" + (New-RandomPassword 14) }
}

# ------------------------------------------------------------------ 初始化（幂等，每次都执行）
Write-Step "初始化演示库 $Database、表 orders 与 CDC 账号 $CdcUser（幂等，可重复执行）"
$sql = @"
CREATE DATABASE IF NOT EXISTS $Database DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE $Database;
CREATE TABLE IF NOT EXISTS orders (
  id BIGINT NOT NULL,
  customer VARCHAR(64) NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- 演示数据只在**表为空**时补一次：反复运行脚本不能把用户手工删掉的行又插回来
--（踩过：INSERT IGNORE 会把 DELETE 掉的行重新塞回去，让"制造变更"的测试结论失真）
INSERT INTO orders (id, customer, amount)
SELECT * FROM (
  SELECT 1 AS id, 'alice' AS customer, 10.50 AS amount
  UNION ALL SELECT 2, 'bob', 20.00
  UNION ALL SELECT 3, 'carol', 30.25
) AS seed
WHERE NOT EXISTS (SELECT 1 FROM orders);
CREATE USER IF NOT EXISTS '$CdcUser'@'%' IDENTIFIED WITH mysql_native_password BY '$CdcPassword';
ALTER USER '$CdcUser'@'%' IDENTIFIED WITH mysql_native_password BY '$CdcPassword';
-- CDC 需要读取 binlog 位点：RELOAD / REPLICATION 系列缺一不可
GRANT SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO '$CdcUser'@'%';
FLUSH PRIVILEGES;
"@
$sqlFile = Join-Path $env:TEMP "dataark-mysql-init.sql"
[System.IO.File]::WriteAllText($sqlFile, $sql, (New-Object System.Text.UTF8Encoding($false)))
$initOut = Get-Content $sqlFile -Raw | & docker exec -i -e "MYSQL_PWD=$RootPassword" $ContainerName mysql -uroot 2>&1
if ($LASTEXITCODE -ne 0) {
    Remove-Item $sqlFile -Force -ErrorAction SilentlyContinue
    Write-Fail "初始化 SQL 执行失败：$initOut"
}
Remove-Item $sqlFile -Force -ErrorAction SilentlyContinue

# ------------------------------------------------------------------ 自检
$check = & docker exec -e "MYSQL_PWD=$RootPassword" $ContainerName mysql -uroot -N -e `
    "SELECT CONCAT('binlog=', @@log_bin, ' fmt=', @@binlog_format, ' image=', @@binlog_row_image, ' rows=', (SELECT COUNT(*) FROM $Database.orders), ' users=', (SELECT COUNT(*) FROM mysql.user WHERE User='$CdcUser'));" 2>&1
Write-Step "自检：$check"
if ("$check" -notmatch 'users=1') { Write-Warn "CDC 账号似乎未创建成功，请检查上面的初始化输出" }

# CDC 账号能否真的登录（这才是平台要用的那个）
# 注意：必须写成 "-u$CdcUser"（带引号）。PowerShell 会把未加引号的 -u$CdcUser
# 当成「参数名」而不做变量展开，原样传给 mysql，导致 Access denied for user '$CdcUser'。
$loginTest = & docker exec -e "MYSQL_PWD=$CdcPassword" $ContainerName mysql "-u$CdcUser" -N -e "SELECT 'cdc-login-ok';" 2>&1
if ("$loginTest" -match 'cdc-login-ok') { Write-Step "CDC 账号登录验证：通过" }
else { Write-Warn "CDC 账号登录验证未通过：$loginTest" }

function Ensure-Firewall($port, $ip) {
    # 只放行「本机业务网卡所在的网络配置文件」，不要一上来就 Any。
    # 踩过的坑：Docker Desktop 自动加的放行规则只覆盖 Public 配置文件，
    # 而办公 Wi-Fi 通常是 Private —— 结果本机回环能连、服务器跨网连必然超时（SYN 被丢）。
    $ruleName = "DataArk MySQL $port"
    $profiles = @()
    try {
        $pin = Get-NetIPAddress -IPAddress $ip -ErrorAction SilentlyContinue
        if ($pin) {
            $cp = Get-NetConnectionProfile -InterfaceAlias $pin.InterfaceAlias -ErrorAction SilentlyContinue
            if ($cp -and $cp.NetworkCategory) { $profiles = @($cp.NetworkCategory.ToString()) }
        }
    } catch { }
    if (-not $profiles -or $profiles.Count -eq 0) { $profiles = @("Private", "Domain") }

    $existing = Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue
    if ($existing) {
        $en = ($existing | Select-Object -First 1).Enabled
        $pf = ($existing | Select-Object -First 1).Profile
        Write-Step "防火墙规则已存在：$ruleName（Enabled=$en Profile=$pf）"
        return
    }

    $isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    if (-not $isAdmin) {
        Write-Warn "缺少入站放行规则，服务器跨网访问会超时。请用【管理员】PowerShell 执行一次："
        Write-Host ("  netsh advfirewall firewall add rule name=`"$ruleName`" dir=in action=allow protocol=TCP localport=$port profile=" + ($profiles -join ","))
        return
    }

    try {
        New-NetFirewallRule -DisplayName $ruleName -Direction Inbound -Action Allow -Protocol TCP `
            -LocalPort $port -Profile ($profiles -join ",") `
            -Description "载数方舟跨网测试：允许访问本机 MySQL $port（仅测试环境，可随时删除）" | Out-Null
        Write-Step "已添加防火墙入站放行：$ruleName（Profile=$($profiles -join ','), TCP $port）"
    } catch {
        Write-Warn "自动添加防火墙规则失败：$($_.Exception.Message)"
        Write-Host ("  请用管理员 PowerShell 手工执行：netsh advfirewall firewall add rule name=`"$ruleName`" dir=in action=allow protocol=TCP localport=$port profile=" + ($profiles -join ","))
    }
}

# ------------------------------------------------------------------ 落盘 + 打印
Write-CredFile $RootPassword $CdcPassword

$ip = Get-LocalIPv4
Ensure-Firewall $Port $ip
Write-Host ""
Write-Host "================ 本机 MySQL 已就绪 ================" -ForegroundColor Green
Write-Host "服务器侧要填的连接信息（平台「新建数据源」里用）："
Write-Host "  主机 : $ip          <- 必须是你本机在局域网的地址，不是 127.0.0.1"
Write-Host "  端口 : $Port"
Write-Host "  库名 : $Database"
Write-Host "  账号 : $CdcUser"
Write-Host "  密码 : $CdcPassword"
Write-Host ""
Write-Host "  root 密码 : $RootPassword   （一般不用 root 连平台）"
Write-Host "  凭据文件   : $CredFile"
Write-Host "  以后随时查看：powershell -File deploy\cross-net\local-mysql.ps1 -ShowCredentials"
Write-Host ""
Write-Host "在服务器上先验证这条跨网链路（不通就别急着配平台）："
Write-Host "  timeout 5 bash -c 'cat < /dev/null > /dev/tcp/$ip/$Port' && echo 通 || echo 不通"
Write-Host "  mysql -h$ip -P$Port -u$CdcUser -p -e 'select version(), @@log_bin'"
Write-Host ""
Write-Host "如果服务器连不上，但本机自己连得上，90% 是 Windows 防火墙按网络配置文件拦截："
Write-Host "  Docker Desktop 自动加的放行规则只覆盖 Public，而办公 Wi-Fi 常是 Private。"
Write-Host "  本脚本已自动检查并尝试添加规则；若提示缺少规则，用管理员 PowerShell 执行它给出的那条命令。"
Write-Host ""
Write-Host "常用命令："
Write-Host "  ... -Status            看容器状态"
Write-Host "  ... -ShowCredentials   再看一次账号密码"
Write-Host "  docker logs -f $ContainerName"
Write-Host "  ... -Stop              停止（数据保留）"
Write-Host ""
Write-Warn "这台 MySQL 只是测试源库，不要放任何真实数据；用完记得 -Stop。"
Write-Host "===================================================" -ForegroundColor Green

if ($ShowCredentials) { exit 0 }
