<#
.SYNOPSIS
    V2 申领链路分项耗时测量（W8，性能瓶颈定位）

.DESCRIPTION
    用**单线程串行**调用真实 HTTP 接口，测出单请求基础成本，并与并发压测对比算出「并发利用率」。

    为什么不用 Java 测试：
      需要完整的 Redis + RocketMQ + MySQL 环境，用 @SpringBootTest 装配成本高
      且容易与单测基建冲突（W8 实测：BaseDbUnitTest 装配 V2 handler 失败）。
      直接打 HTTP 更真实——它包含网关、序列化、鉴权的真实开销。

    测量三段：
      ① 建单（POST /requisition/create）
      ② 提交（POST /requisition/submit）← V2 核心链路
      ③ 响应解析

.PARAMETER Rounds
    测量轮数，默认 20

.PARAMETER Warmup
    预热轮数，默认 3（让 JIT、连接池、Redis 连接就绪）

.EXAMPLE
    powershell -File scripts/perf/measure-single-request.ps1 -Rounds 20
#>
param(
    [int]$Rounds = 20,
    [int]$Warmup = 3
)

$ErrorActionPreference = 'Stop'
$ws = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $ws 'docker\.env'
$gateway = 'http://127.0.0.1:48080/admin-api'

function Get-EnvValue([string]$key) {
    $line = Get-Content $envFile -Encoding UTF8 | Where-Object { $_ -match "^$key=" } | Select-Object -First 1
    if (-not $line) { throw "docker/.env 缺少 $key" }
    return $line.Substring($key.Length + 1)
}
$mysqlPwd = Get-EnvValue 'MYSQL_ROOT_PASSWORD'
$redisPwd = Get-EnvValue 'REDIS_PASSWORD'

function Invoke-Sql([string]$sql) {
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($sql))
    $out = docker exec -e MYSQL_PWD=$mysqlPwd bc-mysql sh -c "echo $b64 | base64 -d | mysql -uroot --default-character-set=utf8mb4 -N -B ruoyi-vue-pro" 2>&1
    return ($out | Where-Object { $_ -notmatch 'Warning' })
}

# ---------------- 重置数据 ----------------
$PROJECT = 8001
$MATERIAL = 8001
Write-Host "[准备] 重置压测数据..." -ForegroundColor Cyan

Invoke-Sql "DELETE FROM bc_requisition_item WHERE requisition_id IN (SELECT id FROM bc_requisition WHERE project_id=$PROJECT);" | Out-Null
Invoke-Sql "DELETE FROM bc_requisition WHERE project_id=$PROJECT;" | Out-Null
Invoke-Sql "DELETE FROM bc_stock_log WHERE project_id=$PROJECT;" | Out-Null
Invoke-Sql "DELETE FROM bc_material_stock WHERE project_id=$PROJECT;" | Out-Null
Invoke-Sql "INSERT INTO bc_material_stock (project_id, material_id, available_qty, locked_qty, version, tenant_id, creator, create_time, updater, update_time, deleted) VALUES ($PROJECT, $MATERIAL, 1000000, 0, 0, 1, '1', NOW(), '1', NOW(), b'0');" | Out-Null
Invoke-Sql "INSERT INTO bc_stock_log (project_id, material_id, biz_type, biz_no, quantity, balance_after, tenant_id, creator, create_time, updater, update_time, deleted) VALUES ($PROJECT, $MATERIAL, 1, 'TIMING-INIT', 1000000, 1000000, 1, '1', NOW(), '1', NOW(), b'0');" | Out-Null

$stockKey = "pm:stock:$PROJECT`:$MATERIAL"
$detailKey = "pm:prededuct:$PROJECT`:$MATERIAL"
docker exec bc-redis redis-cli -a $redisPwd --no-auth-warning DEL $stockKey $detailKey 2>&1 | Out-Null
docker exec bc-redis redis-cli -a $redisPwd --no-auth-warning SET $stockKey 1000000 2>&1 | Out-Null

# ---------------- 登录 ----------------
Set-Content -LiteralPath "$env:TEMP\bc-login.json" -Value '{"username":"admin","password":"admin123"}' -Encoding ASCII
$login = curl.exe -s -X POST "$gateway/system/auth/login" -H "tenant-id: 1" -H "Content-Type: application/json" --data-binary "@$env:TEMP\bc-login.json" | ConvertFrom-Json
if ($login.code -ne 0) { throw "登录失败: $($login.msg)" }
$token = $login.data.accessToken
Write-Host "[准备] 登录成功" -ForegroundColor Green

# ---------------- 单请求测量 ----------------
$createTimes = [System.Collections.Generic.List[long]]::new()
$submitTimes = [System.Collections.Generic.List[long]]::new()

$total = $Warmup + $Rounds
Write-Host "`n[测量] 预热 $Warmup 次 + 测量 $Rounds 次（串行）`n" -ForegroundColor Cyan

for ($i = 0; $i -lt $total; $i++) {
    $isWarmup = $i -lt $Warmup

    # ① 建单
    Set-Content -LiteralPath "$env:TEMP\bc-c.json" -Encoding UTF8 -NoNewline -Value "{`"projectId`":$PROJECT,`"items`":[{`"materialId`":$MATERIAL,`"quantity`":1}]}"
    $t0 = [Diagnostics.Stopwatch]::StartNew()
    $resp = curl.exe -s -X POST "$gateway/buildcloud-material/requisition/create" `
        -H "Authorization: Bearer $token" -H "tenant-id: 1" -H "Content-Type: application/json; charset=utf-8" `
        --data-binary "@$env:TEMP\bc-c.json"
    $t0.Stop()
    $createMs = $t0.ElapsedMilliseconds

    $createResult = $resp | ConvertFrom-Json
    if ($createResult.code -ne 0) {
        Write-Host "  #$($i+1) 建单失败: $($createResult.msg)" -ForegroundColor Red
        continue
    }
    $id = $createResult.data

    # ② 提交（V2 核心）
    $t1 = [Diagnostics.Stopwatch]::StartNew()
    $resp2 = curl.exe -s -X POST "$gateway/buildcloud-material/requisition/submit?id=$id" `
        -H "Authorization: Bearer $token" -H "tenant-id: 1"
    $t1.Stop()
    $submitMs = $t1.ElapsedMilliseconds

    $submitResult = $resp2 | ConvertFrom-Json

    if (-not $isWarmup) {
        $createTimes.Add($createMs)
        $submitTimes.Add($submitMs)
    }

    $mark = if ($isWarmup) { '预热' } else { '  #' + ($i - $Warmup + 1).ToString('00') }
    $ok = if ($submitResult.code -eq 0) { 'OK' } else { "ERR($($submitResult.code))" }
    Write-Host ("  {0}  建单={1,4}ms  提交={2,5}ms  {3}" -f $mark, $createMs, $submitMs, $ok)
}

# ---------------- 统计 ----------------
function Get-Stats([System.Collections.Generic.List[long]]$times) {
    if ($times.Count -eq 0) { return @{ P50 = 0; P95 = 0; Min = 0; Max = 0; Avg = 0 } }
    $sorted = $times | Sort-Object
    return @{
        P50 = $sorted[[Math]::Floor($sorted.Count * 0.50)]
        P95 = $sorted[[Math]::Min([Math]::Floor($sorted.Count * 0.95), $sorted.Count - 1)]
        Min = $sorted[0]
        Max = $sorted[$sorted.Count - 1]
        Avg = [Math]::Round(($times | Measure-Object -Average).Average, 1)
    }
}

$createStats = Get-Stats $createTimes
$submitStats = Get-Stats $submitTimes

Write-Host "`n================ 汇总 ================" -ForegroundColor Cyan
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '环节', 'P50', 'P95', 'Min', 'Max', 'Avg')
Write-Host ("-" * 56)
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '建单(ms)', $createStats.P50, $createStats.P95, $createStats.Min, $createStats.Max, $createStats.Avg)
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '提交V2(ms)', $submitStats.P50, $submitStats.P95, $submitStats.Min, $submitStats.Max, $submitStats.Avg)

# ---------------- 关键推算 ----------------
Write-Host "`n================ 关键推算 ================" -ForegroundColor Cyan
$singleP50 = $submitStats.P50
if ($singleP50 -gt 0) {
    $theoretical1 = [Math]::Round(1000.0 / $singleP50, 1)
    $theoretical100 = [Math]::Round(100 * 1000.0 / $singleP50, 0)

    Write-Host ("单请求 P50           : {0} ms" -f $singleP50)
    Write-Host ("单线程理论 QPS       : {0}" -f $theoretical1)
    Write-Host ("100 并发理论 QPS     : {0}   （假设完美并行）" -f $theoretical100)
    Write-Host ""
    Write-Host "对照实测（perf-report-first-round.md）：" -ForegroundColor Yellow
    $measuredQps = 44.87
    Write-Host ("  V2 100 并发实测 QPS : {0}" -f $measuredQps)
    $utilization = [Math]::Round($measuredQps / $theoretical100 * 100, 1)
    Write-Host ("  并发利用率           : {0}%   ← 越低说明串行化越严重" -f $utilization) -ForegroundColor $(if ($utilization -lt 20) { 'Red' } else { 'Green' })
    Write-Host ""
    if ($utilization -lt 20) {
        Write-Host "⚠️  并发利用率低于 20%，说明存在严重串行化瓶颈" -ForegroundColor Red
        Write-Host "    可能原因：连接池不足 / 锁竞争 / GC 停顿 / 单实例 CPU 饱和" -ForegroundColor Yellow
    }
} else {
    Write-Host "⚠️ 未采集到有效提交耗时" -ForegroundColor Red
}

# ---------------- 输出 JSON ----------------
$result = @{
    timestamp = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss')
    rounds = $Rounds
    warmup = $Warmup
    create = $createStats
    submit = $submitStats
    theoretical = @{
        singleThreadQps = if ($singleP50 -gt 0) { [Math]::Round(1000.0 / $singleP50, 1) } else { 0 }
        qpsAt100Concurrency = if ($singleP50 -gt 0) { [Math]::Round(100 * 1000.0 / $singleP50, 0) } else { 0 }
        measuredQps = 44.87
        utilizationPercent = if ($singleP50 -gt 0) { [Math]::Round(44.87 / (100 * 1000.0 / $singleP50) * 100, 1) } else { 0 }
    }
}
$outFile = Join-Path $ws 'scripts\perf\results\single-request-timing.json'
New-Item -ItemType Directory -Path (Split-Path $outFile) -Force | Out-Null
$result | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $outFile -Encoding UTF8
Write-Host "`n[输出] 结果已存 $outFile" -ForegroundColor Green
