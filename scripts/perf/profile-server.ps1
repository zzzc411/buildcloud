<#
.SYNOPSIS
    服务端内部 profiling（W8，性能瓶颈定位）

.DESCRIPTION
    为什么需要这一步：
      压测客户端与服务同机，QPS 数值不可信（客户端抢 CPU）。
      但**服务端内部的时间分布是可信的** —— 无论请求多少，
      "一个请求在服务端内部把 CPU 花在哪些方法上"这个比例关系不变。

    做法：用 JDK 17 自带的 JFR（Java Flight Recorder）采样，
    不需要装 async-profiler，零外部依赖。

    JFR 三种事件最有用：
      · jdk.ExecutionSample   —— CPU 采样（找热点方法）
      · jdk.SocketRead/Write  —— 网络 I/O 阻塞
      · jdk.JavaMonitorEnter  —— 锁竞争

.PARAMETER Duration
    采样秒数（默认 30，应覆盖一次完整压测）

.PARAMETER Pid
    目标进程 PID（默认自动找 48085 的占用者）

.EXAMPLE
    powershell -File scripts/perf/profile-server.ps1 -Duration 30
#>
param(
    [int]$Duration = 30,
    [int]$Pid = 0
)

$ErrorActionPreference = 'Continue'
$ws = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$javaHome = 'D:\project\tools\jdk-17.0.21.1+2'

if ($Pid -eq 0) {
    $conn = Get-NetTCPConnection -State Listen -LocalPort 48085 -ErrorAction SilentlyContinue
    if (-not $conn) { throw "48085 未监听，material 服务未启动" }
    $Pid = $conn.OwningProcess
}

Write-Host "[profile] 目标进程 PID $Pid，采样 $Duration 秒" -ForegroundColor Cyan

$outDir = Join-Path $ws 'scripts\perf\results'
New-Item -ItemType Directory -Path $outDir -Force | Out-Null
$jfrFile = Join-Path $outDir "material-$(Get-Date -Format 'HHmmss').jfr"

# ===== JFR 预置配置：profile（低开销，适合生产压测）=====
# 为什么用 profile 而不是 default：profile 采样频率更高（10ms），
# 而且包含锁竞争与 I/O 事件，正是我们要找的。
Write-Host "[profile] 启动 JFR..." -ForegroundColor Cyan
$startArgs = @(
    'JFR.start',
    "name=perf",
    "settings=profile",
    "duration=${Duration}s",
    "filename=$jfrFile"
)
& "$javaHome\bin\jcmd.exe" $Pid @startArgs 2>&1 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }

if (-not (Test-Path $jfrFile -ErrorAction SilentlyContinue)) {
    Write-Host "[profile] 等待 JFR 采样完成（$Duration 秒）..." -ForegroundColor Yellow
}

# 等待采样结束
$waited = 0
while ($waited -lt $Duration + 10) {
    Start-Sleep -Seconds 2
    $waited += 2
    if (Test-Path $jfrFile) {
        $size = (Get-Item $jfrFile).Length
        if ($size -gt 10000) {
            $waited += 10   # 文件已有数据，再多等一会儿确保写完
            if ($waited -ge $Duration + 5) { break }
        }
    }
    if ($waited -ge $Duration + 10) { break }
}

# 确保停止
& "$javaHome\bin\jcmd.exe" $Pid JFR.stop name=perf 2>&1 | Out-Null

if (Test-Path $jfrFile) {
    $size = [Math]::Round((Get-Item $jfrFile).Length / 1KB, 1)
    Write-Host "[profile] JFR 文件已生成：$jfrFile ($size KB)" -ForegroundColor Green

    # ===== 解析 JFR：CPU 热点 =====
    Write-Host "`n================ CPU 热点（前 20）================" -ForegroundColor Cyan
    $printOut = & "$javaHome\bin\jfr.exe" print --events jdk.ExecutionSample $jfrFile 2>&1
    $text = $printOut -join "`n"

    # JFR 的 print 输出里，栈顶帧形如 "at com.foo.Bar.method(Bar.java:42)"
    # 统计每个栈顶帧出现次数 = 该方法被采样到的次数
    $matches = [regex]::Matches($text, 'at\s+([a-zA-Z0-9_.$]+)\(([^)]+)\)')
    $topFrames = @{}
    # 只取每个 event 的第一帧（栈顶）—— 近似做法：按出现顺序，每个 event 块的第一条
    $blocks = $text -split 'jdk.ExecutionSample'
    foreach ($b in $blocks) {
        $m = [regex]::Match($b, 'at\s+([a-zA-Z0-9_.$]+)\(([^)]+)\)')
        if ($m.Success) {
            $key = $m.Groups[1].Value
            $topFrames[$key] = 1 + ($topFrames[$key] | ForEach-Object { if ($_) { $_ } else { 0 } })
        }
    }

    $total = ($topFrames.Values | Measure-Object -Sum).Sum
    Write-Host ("总采样数: {0}" -f $total)
    Write-Host ("{0,-60} {1,8} {2,8}" -f '方法', '次数', '占比')
    Write-Host ("-" * 80)
    $topFrames.GetEnumerator() | Sort-Object { $_.Value } -Descending | Select-Object -First 20 | ForEach-Object {
        $pct = if ($total -gt 0) { [Math]::Round($_.Value / $total * 100, 1) } else { 0 }
        $name = if ($_.Key.Length -gt 58) { $_.Key.Substring(0, 58) } else { $_.Key }
        Write-Host ("{0,-60} {1,8} {2,7}%" -f $name, $_.Value, $pct)
    }

    # ===== 锁竞争 =====
    Write-Host "`n================ 锁竞争（JavaMonitorEnter）================" -ForegroundColor Cyan
    $monOut = & "$javaHome\bin\jfr.exe" print --events jdk.JavaMonitorEnter $jfrFile 2>&1
    $monText = $monOut -join "`n"
    $monCount = ([regex]::Matches($monText, 'jdk.JavaMonitorEnter')).Count
    Write-Host "锁进入事件数: $monCount"
    if ($monCount -gt 0) {
        $monBlocks = $monText -split 'jdk.JavaMonitorEnter'
        $monFrames = @{}
        foreach ($b in $monBlocks) {
            $m = [regex]::Match($b, 'at\s+([a-zA-Z0-9_.$]+)\(([^)]+)\)')
            if ($m.Success) {
                $key = $m.Groups[1].Value
                if ($monFrames.ContainsKey($key)) { $monFrames[$key]++ } else { $monFrames[$key] = 1 }
            }
        }
        $monFrames.GetEnumerator() | Sort-Object Value -Descending | Select-Object -First 10 | ForEach-Object {
            Write-Host ("  {0,-60} {1,8}" -f $_.Key, $_.Value)
        }
    }

    # ===== 网络 I/O =====
    Write-Host "`n================ 网络 I/O 事件 ================" -ForegroundColor Cyan
    foreach ($evt in @('jdk.SocketRead', 'jdk.SocketWrite')) {
        $ioOut = & "$javaHome\bin\jfr.exe" print --events $evt $jfrFile 2>&1
        $cnt = ([regex]::Matches(($ioOut -join "`n"), $evt)).Count
        Write-Host ("{0,-20} 事件数: {1}" -f $evt, $cnt)
    }

    # ===== 方法统计汇总（文本方式）=====
    Write-Host "`n================ 方法统计（jfr summary）================" -ForegroundColor Cyan
    $summary = & "$javaHome\bin\jfr.exe" summary $jfrFile 2>&1
    $summary | Select-Object -First 30 | ForEach-Object { Write-Host "  $_" }

    Write-Host "`n[profile] 完整 JFR 文件可用 JMC（JDK Mission Control）打开：" -ForegroundColor Green
    Write-Host "          $jfrFile" -ForegroundColor Green
} else {
    Write-Host "[profile] ❌ JFR 文件未生成" -ForegroundColor Red
    Write-Host "  可能原因：JFR 在该 JDK 构建中被禁用，或进程无权限" -ForegroundColor Yellow
}
