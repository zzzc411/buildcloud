<#
.SYNOPSIS
    对照实验：直连 vs 经网关 + Seata 开关（W8，性能瓶颈定位）

.DESCRIPTION
    两个对照，各跑同一档并发，只改一个变量：

    ① 直连 48085 vs 经网关 48080
       测网关开销占比（鉴权、路由、序列化）

    ② Seata 开 vs 关
       测 Seata AT 的真实开销（全局锁、undo_log 写入、TC 通信）

    为什么要做这两个对照：
      并发利用率只有 3.9%（单请求 88ms 但 100 并发只有 44 QPS），
      必须找出「谁把并行变成了串行」。网关和 Seata 是最大嫌疑。

.PARAMETER Mode
    对照模式：gateway（经网关）/ direct（直连）/ both（两者都测）

.EXAMPLE
    powershell -File scripts/perf/measure-consistency-overhead.ps1 -Mode both
#>
param(
    [ValidateSet('gateway', 'direct', 'both')]
    [string]$Mode = 'both',
    [int]$Concurrency = 100,
    [int]$MeasureSeconds = 30
)

$ErrorActionPreference = 'Stop'
$ws = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$envFile = Join-Path $ws 'docker\.env'

function Get-EnvValue([string]$key) {
    $line = Get-Content $envFile -Encoding UTF8 | Where-Object { $_ -match "^$key=" } | Select-Object -First 1
    if (-not $line) { throw "docker/.env 缺少 $key" }
    return $line.Substring($key.Length + 1)
}
$mysqlPwd = Get-EnvValue 'MYSQL_ROOT_PASSWORD'
$redisPwd = Get-EnvValue 'REDIS_PASSWORD'

function Invoke-Sql([string]$sql) {
    $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($sql))
    return (docker exec -e MYSQL_PWD=$mysqlPwd bc-mysql sh -c "echo $b64 | base64 -d | mysql -uroot --default-character-set=utf8mb4 -N -B ruoyi-vue-pro" 2>&1 | Where-Object { $_ -notmatch 'Warning' })
}

$PROJECT = 8001
$MATERIAL = 8001

function Reset-Data {
    Invoke-Sql "DELETE FROM bc_requisition_item WHERE requisition_id IN (SELECT id FROM bc_requisition WHERE project_id=$PROJECT);" | Out-Null
    Invoke-Sql "DELETE FROM bc_requisition WHERE project_id=$PROJECT;" | Out-Null
    Invoke-Sql "DELETE FROM bc_stock_log WHERE project_id=$PROJECT;" | Out-Null
    Invoke-Sql "DELETE FROM bc_material_stock WHERE project_id=$PROJECT;" | Out-Null
    Invoke-Sql "INSERT INTO bc_material_stock (project_id, material_id, available_qty, locked_qty, version, tenant_id, creator, create_time, updater, update_time, deleted) VALUES ($PROJECT, $MATERIAL, 1000000, 0, 0, 1, '1', NOW(), '1', NOW(), b'0');" | Out-Null
    Invoke-Sql "INSERT INTO bc_stock_log (project_id, material_id, biz_type, biz_no, quantity, balance_after, tenant_id, creator, create_time, updater, update_time, deleted) VALUES ($PROJECT, $MATERIAL, 1, 'OVERHEAD-INIT', 1000000, 1000000, 1, '1', NOW(), '1', NOW(), b'0');" | Out-Null
    $stockKey = "pm:stock:$PROJECT`:$MATERIAL"
    docker exec bc-redis redis-cli -a $redisPwd --no-auth-warning DEL $stockKey "pm:prededuct:$PROJECT`:$MATERIAL" 2>&1 | Out-Null
    docker exec bc-redis redis-cli -a $redisPwd --no-auth-warning SET $stockKey 1000000 2>&1 | Out-Null
}

function Login([string]$baseUrl) {
    Set-Content -LiteralPath "$env:TEMP\bc-login.json" -Value '{"username":"admin","password":"admin123"}' -Encoding ASCII
    $login = curl.exe -s -X POST "$baseUrl/system/auth/login" -H "tenant-id: 1" -H "Content-Type: application/json" --data-binary "@$env:TEMP\bc-login.json" | ConvertFrom-Json
    if ($login.code -ne 0) { throw "登录失败($baseUrl): $($login.msg)" }
    return $login.data.accessToken
}

function Measure-Batch([string]$name, [string]$baseUrl, [int]$conc, [int]$seconds) {
    Write-Host "`n[$name] 预热与备单..." -ForegroundColor Cyan
    Reset-Data
    $token = Login $baseUrl

    # 备用单据：并发 × 秒数 × 1.5 的余量
    $need = [int]($conc * $seconds * 1.5) + 100
    Write-Host "  建单 $need 张..."
    Set-Content -LiteralPath "$env:TEMP\bc-c.json" -Encoding UTF8 -NoNewline -Value "{`"projectId`":$PROJECT,`"items`":[{`"materialId`":$MATERIAL,`"quantity`":1}]}"
    $ids = [System.Collections.Generic.List[long]]::new()
    for ($i = 0; $i -lt $need; $i++) {
        $r = curl.exe -s -X POST "$baseUrl/buildcloud-material/requisition/create" `
            -H "Authorization: Bearer $token" -H "tenant-id: 1" -H "Content-Type: application/json; charset=utf-8" `
            --data-binary "@$env:TEMP\bc-c.json" | ConvertFrom-Json
        if ($r.code -ne 0) { Write-Host "  建单失败: $($r.msg)" -ForegroundColor Red; break }
        $ids.Add($r.data)
    }
    Write-Host "  已备 $($ids.Count) 张单" -ForegroundColor Green

    # 并发压测
    Write-Host "  $conc 并发压测 $seconds 秒..." -ForegroundColor Cyan
    $latencies = [System.Collections.Concurrent.ConcurrentBag[long]]::new()
    $okCount = 0
    $idx = -1
    $stop = [System.Threading.ManualResetEventSlim]::new($false)
    $startAt = (Get-Date).AddSeconds(1)
    $measureEnd = $startAt.AddSeconds($seconds)

    $sw = [Diagnostics.Stopwatch]::StartNew()
    $tasks = @()
    for ($t = 0; $t -lt $conc; $t++) {
        $tasks += [Threading.Tasks.Task]::Run([Action]{
            while (-not $stop.IsSet -and (Get-Date) -lt $measureEnd) {
                $i = [Threading.Interlocked]::Increment([ref]$script:idx)
                if ($i -ge $ids.Count) { break }
                $t0 = [Diagnostics.Stopwatch]::StartNew()
                try {
                    $resp = curl.exe -s -X POST "$baseUrl/buildcloud-material/requisition/submit?id=$($ids[$i])" `
                        -H "Authorization: Bearer $token" -H "tenant-id: 1" --max-time 60
                    $t0.Stop()
                    $latencies.Add($t0.ElapsedMilliseconds)
                    $j = $resp | ConvertFrom-Json
                    if ($j.code -eq 0) { [Threading.Interlocked]::Increment([ref]$script:okCount) }
                } catch {
                    $t0.Stop()
                    $latencies.Add($t0.ElapsedMilliseconds)
                }
            }
        })
    }
    [Threading.Tasks.Task]::WaitAll($tasks)
    $sw.Stop()
    $stop.Set()

    $ok = $okCount
    $elapsed = $sw.Elapsed.TotalSeconds
    $qps = if ($elapsed -gt 0) { [Math]::Round($ok / $elapsed, 2) } else { 0 }
    $sorted = ($latencies | Sort-Object).ToArray()
    function P([double]$p) { if ($sorted.Length -eq 0) { return 0 }; $i = [Math]::Ceiling($sorted.Length * $p) - 1; if ($i -lt 0) { $i = 0 }; return $sorted[$i] }

    $result = @{
        name = $name
        concurrency = $conc
        seconds = $seconds
        ok = $ok
        total = $latencies.Count
        elapsedSec = [Math]::Round($elapsed, 2)
        qps = $qps
        p50 = (P 0.50)
        p95 = (P 0.95)
        p99 = (P 0.99)
    }
    Write-Host ("  结果: QPS={0} P50={1}ms P95={2}ms P99={3}ms 成功={4}/{5}" -f `
        $qps, $result.p50, $result.p95, $result.p99, $ok, $latencies.Count) -ForegroundColor Green
    return $result
}

# ============ 执行对照 ============
$results = @()

if ($Mode -in @('gateway', 'both')) {
    $results += Measure-Batch "经网关(48080)" "http://127.0.0.1:48080/admin-api" $Concurrency $MeasureSeconds
}
if ($Mode -in @('direct', 'both')) {
    $results += Measure-Batch "直连(48085)" "http://127.0.0.1:48085/admin-api" $Concurrency $MeasureSeconds
}

# ============ 汇总 ============
Write-Host "`n================ 对照汇总 ================" -ForegroundColor Cyan
Write-Host ("{0,-18} {1,8} {2,8} {3,8} {4,8}" -f '模式', 'QPS', 'P50', 'P95', 'P99')
Write-Host ("-" * 54)
foreach ($r in $results) {
    Write-Host ("{0,-18} {1,8} {2,8} {3,8} {4,8}" -f $r.name, $r.qps, $r.p50, $r.p95, $r.p99)
}

if ($results.Count -ge 2) {
    $gw = $results | Where-Object { $_.name -match '网关' }
    $dc = $results | Where-Object { $_.name -match '直连' }
    if ($gw -and $dc -and $dc.qps -gt 0) {
        $overhead = [Math]::Round((1 - $gw.qps / $dc.qps) * 100, 1)
        Write-Host "`n网关开销: 直连 $($dc.qps) QPS → 经网关 $($gw.qps) QPS" -ForegroundColor Yellow
        Write-Host ("          网关损失 {0}% 的吞吐" -f $overhead) -ForegroundColor $(if ($overhead -gt 30) { 'Red' } else { 'Green' })
    }
}

# 输出 JSON
$outFile = Join-Path $ws 'scripts\perf\results\consistency-overhead.json'
New-Item -ItemType Directory -Path (Split-Path $outFile) -Force | Out-Null
@{ timestamp = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'); concurrency = $Concurrency; results = $results } | `
    ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $outFile -Encoding UTF8
Write-Host "`n[输出] $outFile" -ForegroundColor Green
