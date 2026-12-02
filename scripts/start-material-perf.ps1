# =============================================================================
# 以「性能压测配置」启动 buildcloud-material（W8，性能瓶颈验证）
#
# 为什么要单独一个脚本：
#   . 需要额外的 JVM 参数（G1 + 2G 堆），start-base.ps1 不支持自定义 JVM 参数
#   . 需要激活 perf profile（覆盖连接池/线程池）
#   . Start-Process 在本机遇到 NO_PROXY/no_proxy 字典冲突（W8 实测），
#     改用 ProcessStartInfo + cmd /c，可靠性更高
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts/start-material-perf.ps1
#   powershell -ExecutionPolicy Bypass -File scripts/start-material-perf.ps1 -Mode V1
# =============================================================================
param(
    [ValidateSet('V1', 'V2')]
    [string]$Mode = 'V2'
)

$ErrorActionPreference = 'Stop'
$ws = Split-Path -Parent $PSScriptRoot
$javaHome = 'D:\project\tools\jdk-17.0.21.1+2'
$jar = Join-Path $ws 'buildcloud-module-material\buildcloud-module-material-server\target\buildcloud-module-material-server.jar'
$log = Join-Path $ws 'logs\material-perf.out.log'
$errLog = Join-Path $ws 'logs\material-perf.err.log'

if (-not (Test-Path $jar)) {
    throw "jar 不存在，请先打包：mvn -DskipTests package -pl buildcloud-module-material/buildcloud-module-material-server"
}

# 停旧进程
$conn = Get-NetTCPConnection -State Listen -LocalPort 48085 -ErrorAction SilentlyContinue
if ($conn) {
    Write-Host "[停止] 旧 material PID $($conn.OwningProcess)" -ForegroundColor Yellow
    Stop-Process -Id $conn.OwningProcess -Force -ErrorAction SilentlyContinue
    Start-Sleep -Seconds 5
}

New-Item -ItemType Directory -Path (Join-Path $ws 'logs') -Force | Out-Null

# JVM 调优参数
$jvmArgs = @(
    '-Xms512m'
    '-Xmx2048m'
    '-XX:+UseG1GC'
    '-XX:MaxGCPauseMillis=200'
    '-XX:+ParallelRefProcEnabled'
    '-jar', $jar
    '--spring.profiles.active=local,perf'
    "--buildcloud.material.requisition-mode=$Mode"
)

Write-Host "[启动] material ($Mode 模式 + perf profile + G1/2G)" -ForegroundColor Cyan
Write-Host "       JVM: $($jvmArgs -join ' ')"

$argLine = ($jvmArgs | ForEach-Object { if ($_ -match '[\s]') { "`"$_`"" } else { $_ } }) -join ' '
$fullCmd = "`"$javaHome\bin\java.exe`" $argLine > `"$log`" 2> `"$errLog`""

$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = "$env:ComSpec"
$psi.Arguments = "/c $fullCmd"
$psi.UseShellExecute = $false
$psi.CreateNoWindow = $true
$psi.WorkingDirectory = $ws
$p = [System.Diagnostics.Process]::Start($psi)
Write-Host "[启动] 外层进程 PID $($p.Id)" -ForegroundColor Green

# 等待端口
Write-Host -NoNewline "[等待] 监听 48085"
$ok = $false
for ($i = 0; $i -lt 90; $i++) {
    Start-Sleep -Seconds 2
    Write-Host -NoNewline "."
    if (Get-NetTCPConnection -State Listen -LocalPort 48085 -ErrorAction SilentlyContinue) {
        $ok = $true
        break
    }
}
Write-Host ""

if ($ok) {
    $pid2 = (Get-NetTCPConnection -State Listen -LocalPort 48085).OwningProcess
    Write-Host "[成功] material 已启动，PID $pid2（耗时 $($i*2)s）" -ForegroundColor Green
    Start-Sleep -Seconds 3
    if (Test-Path $log) {
        $started = Get-Content $log -Tail 200 | Select-String 'Started MaterialServer'
        if ($started) { Write-Host "[日志] $($started.Line.Trim())" -ForegroundColor Green }
    }
} else {
    Write-Host "[失败] 48085 未监听，检查日志：$log" -ForegroundColor Red
    if (Test-Path $errLog) {
        Get-Content $errLog -Tail 20 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkRed }
    }
    if (Test-Path $log) {
        Write-Host "--- 输出日志尾部 ---" -ForegroundColor Yellow
        Get-Content $log -Tail 30 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
    }
    exit 1
}
