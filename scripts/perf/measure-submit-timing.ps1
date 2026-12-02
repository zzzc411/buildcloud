# =============================================================================
# V2 提交端点单请求耗时测量（W8，定位 10 秒延迟）
#
# 背景：100 并发压测 P50 = 10560ms，但同一个服务的 get 端点只要 2.7ms。
#       说明延迟在 submit 端点内部。本脚本用**单线程串行**测 submit，
#       如果串行也慢 → 说明是固定开销（不是并发竞争）；
#       如果串行快但并发慢 → 说明是资源竞争/排队。
#
# 关键：同时记录 Redis 库存变化，验证是否大量走 NEED_INIT 回填路径。
#
# 用法：
#   powershell -File scripts/perf/measure-submit-timing.ps1 -Rounds 10
# =============================================================================
param(
    [int]$Rounds = 10,
    [string]$BaseUrl = 'http://127.0.0.1:48085/admin-api',
    [int]$ProjectId = 8001,
    [int]$MaterialId = 8001
)

$ErrorActionPreference = 'Stop'
$ws = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

function Import-DotEnv {
    $envFile = Join-Path $ws 'docker\.env'
    Get-Content $envFile -Encoding UTF8 | Where-Object { $_ -match '^[A-Z_]+=' } | ForEach-Object {
        $p = $_ -split '=', 2
        [Environment]::SetEnvironmentVariable($p[0], $p[1], 'Process')
    }
}
Import-DotEnv

function Invoke-Sql([string]$sql) {
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($sql))
    return (docker exec -e MYSQL_PWD=$env:MYSQL_ROOT_PASSWORD bc-mysql sh -c "echo $b64 | base64 -d | mysql -uroot --default-character-set=utf8mb4 -N -B ruoyi-vue-pro" 2>&1 | Where-Object { $_ -notmatch 'Warning' })
}

function Get-Stock {
    $v = docker exec bc-redis redis-cli -a $env:REDIS_PASSWORD --no-auth-warning GET "pm:stock:${ProjectId}:${MaterialId}" 2>&1 | Where-Object { $_ -notmatch 'Warning' }
    if ($v -eq '' -or $null -eq $v) { return 'MISSING' }
    return $v
}

# ---------------- 重置 ----------------
Write-Host "[准备] 重置数据..." -ForegroundColor Cyan
Invoke-Sql "DELETE FROM bc_requisition_item WHERE requisition_id IN (SELECT id FROM bc_requisition WHERE project_id=$ProjectId);" | Out-Null
Invoke-Sql "DELETE FROM bc_requisition WHERE project_id=$ProjectId;" | Out-Null
Invoke-Sql "DELETE FROM bc_stock_log WHERE project_id=$ProjectId;" | Out-Null
Invoke-Sql "UPDATE bc_material_stock SET available_qty=1000000, locked_qty=0 WHERE project_id=$ProjectId AND material_id=$MaterialId;" | Out-Null
$stockKey = "pm:stock:${ProjectId}:${MaterialId}"
docker exec bc-redis redis-cli -a $env:REDIS_PASSWORD --no-auth-warning DEL $stockKey "pm:prededuct:${ProjectId}:${MaterialId}" 2>&1 | Out-Null
docker exec bc-redis redis-cli -a $env:REDIS_PASSWORD --no-auth-warning SET $stockKey 1000000 2>&1 | Out-Null
Write-Host "[准备] Redis 库存=$((Get-Stock))" -ForegroundColor Green

# ---------------- 登录 ----------------
Set-Content -LiteralPath "$env:TEMP\bc-login.json" -Value '{"username":"admin","password":"admin123"}' -Encoding ASCII
$login = curl.exe -s -X POST "http://127.0.0.1:48080/admin-api/system/auth/login" -H "tenant-id: 1" -H "Content-Type: application/json" --data-binary "@$env:TEMP\bc-login.json" | ConvertFrom-Json
if ($login.code -ne 0) { throw "登录失败: $($login.msg)" }
$token = $login.data.accessToken
Write-Host "[准备] 登录成功" -ForegroundColor Green

# ---------------- 测量 ----------------
$createTimes = [System.Collections.Generic.List[long]]::new()
$submitTimes = [System.Collections.Generic.List[long]]::new()

Write-Host "`n[测量] 串行 $Rounds 次（每轮：建单 → 提交）`n" -ForegroundColor Cyan
Write-Host ("{0,-6} {1,10} {2,12} {3,12} {4,10}" -f '#', '建单(ms)', '提交(ms)', 'Redis库存', '状态')
Write-Host ("-" * 56)

for ($i = 0; $i -lt $Rounds; $i++) {
    $stockBefore = Get-Stock

    # 建单
    Set-Content -LiteralPath "$env:TEMP\bc-c.json" -Encoding UTF8 -NoNewline -Value "{`"projectId`":$ProjectId,`"items`":[{`"materialId`":$MaterialId,`"quantity`":1}]}"
    $t0 = [Diagnostics.Stopwatch]::StartNew()
    $r1 = curl.exe -s -X POST "$BaseUrl/buildcloud-material/requisition/create" `
        -H "Authorization: Bearer $token" -H "tenant-id: 1" -H "Content-Type: application/json; charset=utf-8" `
        --data-binary "@$env:TEMP\bc-c.json" | ConvertFrom-Json
    $t0.Stop()
    $createMs = $t0.ElapsedMilliseconds

    if ($r1.code -ne 0) {
        Write-Host ("{0,-6} 建单失败: {1}" -f ($i + 1), $r1.msg) -ForegroundColor Red
        continue
    }
    $id = $r1.data

    # 提交
    $t1 = [Diagnostics.Stopwatch]::StartNew()
    $r2 = curl.exe -s -X POST "$BaseUrl/buildcloud-material/requisition/submit?id=$id" `
        -H "Authorization: Bearer $token" -H "tenant-id: 1" | ConvertFrom-Json
    $t1.Stop()
    $submitMs = $t1.ElapsedMilliseconds

    $stockAfter = Get-Stock
    $createTimes.Add($createMs)
    $submitTimes.Add($submitMs)

    $status = if ($r2.code -eq 0) { 'OK' } else { "ERR($($r2.code)): $($r2.msg)" }
    Write-Host ("{0,-6} {1,10} {2,12} {3,12} {4,10}" -f ($i + 1), $createMs, $submitMs, "$stockBefore→$stockAfter", $status)
}

# ---------------- 汇总 ----------------
function Get-Stats($times) {
    if ($times.Count -eq 0) { return @{ P50 = 0; P95 = 0; Min = 0; Max = 0; Avg = 0 } }
    $s = $times | Sort-Object
    return @{
        P50 = $s[[Math]::Floor($s.Count * 0.50)]
        P95 = $s[[Math]::Min([Math]::Floor($s.Count * 0.95), $s.Count - 1)]
        Min = $s[0]
        Max = $s[$s.Count - 1]
        Avg = [Math]::Round(($times | Measure-Object -Average).Average, 1)
    }
}

$cs = Get-Stats $createTimes
$ss = Get-Stats $submitTimes

Write-Host "`n================ 串行汇总 ================" -ForegroundColor Cyan
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '环节', 'P50', 'P95', 'Min', 'Max', 'Avg')
Write-Host ("-" * 56)
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '建单(ms)', $cs.P50, $cs.P95, $cs.Min, $cs.Max, $cs.Avg)
Write-Host ("{0,-12} {1,8} {2,8} {3,8} {4,8} {5,8}" -f '提交V2(ms)', $ss.P50, $ss.P95, $ss.Min, $ss.Max, $ss.Avg)

Write-Host "`n================ 诊断 ================" -ForegroundColor Cyan
if ($ss.P50 -gt 3000) {
    Write-Host ("⚠️ 串行 P50 = {0}ms，超过 3 秒 —— 说明**单请求本身就慢**，不是并发竞争" -f $ss.P50) -ForegroundColor Red
    Write-Host "   嫌疑：NEED_INIT 回填路径 / MQ 事务消息等待 / 锁等待" -ForegroundColor Yellow
} elseif ($ss.P50 -lt 500) {
    Write-Host ("✅ 串行 P50 = {0}ms，正常 —— 说明瓶颈在**并发排队**，不是单请求" -f $ss.P50) -ForegroundColor Green
    Write-Host "   嫌疑：连接池 / 线程池 / 锁竞争" -ForegroundColor Yellow
} else {
    Write-Host ("串行 P50 = {0}ms，中等 —— 需要进一步 profiling" -f $ss.P50) -ForegroundColor Yellow
}
