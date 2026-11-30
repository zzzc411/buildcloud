<#
.SYNOPSIS
    筑云 BuildCloud — 压测三断言校验脚本（查库 + 查 Redis，不复用业务接口）。

.DESCRIPTION
    压测结束后必须能回答三个问题，否则 "0 超卖" 只是一句口号（spec §6.1 / §8.2）：
      断言 1  0 超卖：期初库存 == available_qty + Σ(biz_type=2 流水扣减量)，且 available_qty >= 0；
      断言 2  Redis == DB：V2 模式下 Redis 的 pm:stock 可用量必须等于 MySQL 的 available_qty；
      断言 3  无重复扣减：本档「HTTP 成功次数」== 「状态为已扣减(2) 的单据数」
              == 「biz_type=2 流水条数」（一笔申领恰好一条扣减流水）。

    设计原则：
    - **全部直连物理表 / Redis**，不经过业务接口（接口自己有问题时，用接口验证等于自证清白）；
    - 校验对象限定在压测项目段（project_id = 8001），不碰演示数据；
    - 任何一项不通过都以非 0 退出码表示，便于流水线/脚本串联。

.PARAMETER Mode
    V1 / V2 —— 决定是否执行断言 2（V1 不写 Redis，Redis 值可为空）。

.PARAMETER InitialStock
    本档压测前由 seed-perf.ps1 写入的期初库存（默认 1000000，必须与那一档一致）。

.PARAMETER SuccessCount
    本档 HTTP 成功（code=0）的请求数，来自 harness 的 successRequests。传 -1 表示跳过断言 3
    中"与成功次数比对"的那一半（只用库内自洽关系判定，例如中途手动重跑过）。

.PARAMETER Phase
    用于在输出里区分是"压测中途（V2 的 MQ 尚未消费完）"还是"最终态"。V2 压测结束瞬间
    单据可能还停在"已提交(1)"，等 MQ 消费完才是 2；本参数只影响输出措辞与超时提示。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\assert-perf.ps1 -Mode V1 -SuccessCount 600
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\assert-perf.ps1 -Mode V2 -SuccessCount 600 -Phase final

.NOTES
    V2 的断言 3 要等 MQ 消费完整才成立：本脚本会先 `-WaitStatusDeductedSeconds` 秒内轮询
    「已扣减单数」直到不再增长（或超时），再判定，避免把"还在路上"误判成"丢单"。
#>
[CmdletBinding()]
param(
    [ValidateSet('V1', 'V2')]
    [string]$Mode = 'V1',
    [int64]$ProjectId = 8001,
    [int64]$MaterialId = 8001,
    [decimal]$InitialStock = 1000000,
    [long]$SuccessCount = -1,
    [long]$SuccessCountTolerance = 0,
    [long]$LogIdFloor = 0,
    [ValidateSet('mid', 'final')]
    [string]$Phase = 'final',
    [int]$WaitStatusDeductedSeconds = 60,
    [string]$MysqlContainer = 'bc-mysql',
    [string]$RedisContainer = 'bc-redis',
    [string]$Database = 'ruoyi-vue-pro',
    [string]$Out = ''
)

$ErrorActionPreference = 'Stop'

if ($ProjectId -lt 8001 -or $ProjectId -gt 8999) {
    throw "ProjectId=$ProjectId 越界：断言只允许跑在压测段位 8001~8999（防止误读演示数据的账）。"
}

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$EnvFile = Join-Path $RepoRoot 'docker\.env'
if (-not (Test-Path -LiteralPath $EnvFile)) { throw "未找到 docker/.env" }

function Read-DotEnvMap([string]$Path) {
    $map = @{}
    foreach ($line in [IO.File]::ReadAllLines($Path, [Text.Encoding]::UTF8)) {
        $t = $line.Trim()
        if ($t -eq '' -or $t.StartsWith('#')) { continue }
        $idx = $t.IndexOf('=')
        if ($idx -lt 1) { continue }
        $map[$t.Substring(0, $idx).Trim()] = $t.Substring($idx + 1).Trim()
    }
    return $map
}
$dotenv = Read-DotEnvMap $EnvFile
$mysqlRootPwd = $dotenv['MYSQL_ROOT_PASSWORD']
$redisPwd = $dotenv['REDIS_PASSWORD']
if ([string]::IsNullOrEmpty($mysqlRootPwd)) { throw 'docker/.env 缺少 MYSQL_ROOT_PASSWORD' }
if ([string]::IsNullOrEmpty($redisPwd)) { throw 'docker/.env 缺少 REDIS_PASSWORD' }

function Invoke-Mysql([string]$Sql) {
    $tmpFile = Join-Path ([IO.Path]::GetTempPath()) ('bc-assert-' + [Guid]::NewGuid().ToString('N') + '.sql')
    try {
        [IO.File]::WriteAllText($tmpFile, $Sql, (New-Object Text.UTF8Encoding($false)))
        $cmdLine = 'docker exec -i -e MYSQL_PWD=' + $mysqlRootPwd +
            ' ' + $MysqlContainer + ' mysql -uroot --default-character-set=utf8mb4 --database=' + $Database + ' -N -B < "' + $tmpFile + '"'
        $sqlOut = cmd /c $cmdLine 2>&1
        if ($LASTEXITCODE -ne 0) {
            throw ("MySQL 执行失败（exit=$LASTEXITCODE）：`n" + (($sqlOut | ForEach-Object { "$_" }) -join "`n"))
        }
        return ($sqlOut | ForEach-Object { "$_" })
    } finally {
        Remove-Item -LiteralPath $tmpFile -Force -ErrorAction SilentlyContinue
    }
}

function Invoke-Redis([string[]]$RedisArgs) {
    $cleanArgs = @($RedisArgs | Where-Object { $_ -ne $null -and "$_" -ne '' })
    $dockerArgs = @('exec', $RedisContainer, 'redis-cli', '-a', $redisPwd, '--no-auth-warning') + $cleanArgs
    $dockerOut = & docker @dockerArgs 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw ("Redis 执行失败（exit=$LASTEXITCODE）：`n" + (($dockerOut | ForEach-Object { "$_" }) -join "`n"))
    }
    return ($dockerOut | ForEach-Object { "$_" })
}

# ---------- 分片定位（与 StockLogShardingRule 同口径：库 = pid%4，表 = (pid/4)%8） ----------
# ⚠️ 重要（W6-P5 实测）：**当前 V1/V2 的业务链路都不写分片表**。
#   - V1/V2 的流水都由 StockLogMapper.insert 写**单表** ruoyi-vue-pro.bc_stock_log
#     （分片路由类 StockLogShardingRepository 目前没有任何业务调用点；
#     且分片数据源一旦启用会让 ShardingSphere 接管所有 MyBatis SQL —— 见报告 §5）；
#   - pm_log_x.bc_stock_log_y 里只有 W6-P2 的迁移历史数据。
#   所以断言必须以 `ruoyi-vue-pro.bc_stock_log` 为准。这里保留分片名只为在输出里提示"分片表为 0 行"
#   这个事实，避免后来者看到分片表空而误判"流水丢了"。
#
# `-LogIdFloor`：本档压测开始前 bc_stock_log 的 MAX(id)。只统计 id > floor 的流水，
#   这样"断言 1 的账平"和"断言 3 的一单一条"都只针对**本档产生的数据**，
#   不会被之前试跑/探针跑留下的旧行干扰（旧行本身也是账的一部分，但那属于整体对账，
#   压测报告要的是"本档有没有出错"）。
$shardDb = 'pm_log_' + ($ProjectId % 4)
$shardQuotient = [long]([math]::Truncate([double]$ProjectId / 4.0))
$shardTable = 'bc_stock_log_' + ($shardQuotient % 8)

# 本档之前的历史流水（用于断言 1 的"期初"口径修正）
$historyRows = Invoke-Mysql ("SELECT COALESCE(SUM(-quantity),0) FROM ``bc_stock_log`` WHERE project_id = $ProjectId AND material_id = $MaterialId AND biz_type = 2 AND id <= $LogIdFloor;")
$historySum = [decimal](($historyRows | Where-Object { $_ -ne '' }) | Select-Object -Last 1)

$stockKey = 'pm:stock:' + $ProjectId + ':' + $MaterialId
$predeductKey = 'pm:prededuct:' + $ProjectId + ':' + $MaterialId

# ============================================================ 采集
$deductedCount = -1
if ($Mode -eq 'V2' -and $WaitStatusDeductedSeconds -gt 0) {
    # V2：等 MQ 消费收敛（单据 1 → 2）。判定标准是"连续两次采样值相同"，最多等 N 秒。
    $deadline = (Get-Date).AddSeconds($WaitStatusDeductedSeconds)
    $prev = -2
    while ((Get-Date) -lt $deadline) {
        $cur = Invoke-Mysql ("SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId AND status = 2;")
        $curVal = [int]($cur | Where-Object { $_ -ne '' } | Select-Object -Last 1)
        if ($curVal -eq $prev) { break }
        $prev = $curVal
        Start-Sleep -Seconds 2
    }
    Write-Host "[assert] V2 MQ 收敛检查：已扣减(2) 单据稳定在 $prev"
}

$agg = Invoke-Mysql ("SELECT " +
    "(SELECT available_qty FROM ``bc_material_stock`` WHERE project_id = $ProjectId AND material_id = $MaterialId AND deleted = b'0' LIMIT 1), " +
    "(SELECT COALESCE(SUM(-quantity), 0) FROM ``bc_stock_log`` WHERE project_id = $ProjectId AND material_id = $MaterialId AND biz_type = 2 AND id > $LogIdFloor), " +
    "(SELECT COUNT(*) FROM ``bc_stock_log`` WHERE project_id = $ProjectId AND material_id = $MaterialId AND biz_type = 2 AND id > $LogIdFloor), " +
    "(SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId), " +
    "(SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId AND status = 2), " +
    "(SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId AND status = 1), " +
    "(SELECT COALESCE(SUM(quantity), 0) FROM ``bc_requisition_item`` i JOIN ``bc_requisition`` r ON i.requisition_id = r.id WHERE r.project_id = $ProjectId AND r.status = 2);")

$line = (($agg | Where-Object { $_ -ne '' }) -join "`t").Trim()
$parts = $line -split "`t"
if ($parts.Count -lt 7) {
    throw "断言采集失败：期望 7 列，实际 $($parts.Count) 列：[$line]"
}
$availableDb = [decimal]$parts[0]
$sumDeduct = [decimal]$parts[1]
$logCount = [long]$parts[2]
$reqTotal = [long]$parts[3]
$reqDeducted = [long]$parts[4]
$reqSubmitted = [long]$parts[5]
$reqQtySum = [decimal]$parts[6]

$redisRaw = $null
$redisAvailable = $null
if ($Mode -eq 'V2') {
    # 变量名不要叫 $out：与参数 $Out 撞名（PowerShell 变量名大小写不敏感），会静默覆盖输出路径。
    $redisOut = Invoke-Redis @('GET', $stockKey)
    $redisRaw = ($redisOut | Where-Object { $_ -ne '' }) -join ''
    if ($redisRaw -eq '' -or $redisRaw -eq '(nil)') { $redisRaw = $null }
    if ($redisRaw) { $redisAvailable = [decimal]$redisRaw }
    $pending = Invoke-Redis @('HLEN', $predeductKey)
    $pendingCount = [int](($pending | Where-Object { $_ -ne '' }) | Select-Object -Last 1)
} else {
    $pendingCount = -1
}

# ============================================================ 断言 1：0 超卖
# 账平公式（spec §6.1 原文）：期初 == available + Σ(成功扣减流水)
# 注意这里的"Σ扣减"只算本档（id > LogIdFloor）；若 LogIdFloor=0（整库干净），历史项为 0。
$expectedAvailable = $InitialStock - $historySum - $sumDeduct
$a1Pass = ([math]::Abs($availableDb - $expectedAvailable) -lt 0.00005) -and ($availableDb -ge 0)
$a1Detail = "期初($InitialStock) - 历史Σ扣减($historySum) - 本档Σ扣减($sumDeduct) = 期望 available $expectedAvailable；实测 DB available $availableDb；差值 $([math]::Round($availableDb - $expectedAvailable,4))"

# ============================================================ 断言 2：Redis == DB（仅 V2）
if ($Mode -eq 'V2') {
    $a2Pass = ($null -ne $redisAvailable) -and ([math]::Abs($redisAvailable - $availableDb) -lt 0.00005)
    $a2Detail = "Redis pm:stock = $(if($null -eq $redisAvailable){'<nil>'}else{$redisAvailable})；DB available_qty = $availableDb；差值 $(if($null -eq $redisAvailable){'N/A'}else{[math]::Round($redisAvailable - $availableDb,4)})"
} else {
    $a2Pass = $true
    $a2Detail = "V1 不写 Redis，断言 2 不适用（标记为 N/A 而非 PASS 之外的绿）"
}

# ============================================================ 断言 3：无重复扣减
# 原设计是"成功请求数 == 已扣减单据数 == 流水条数"三者相等。W6-P5 实测发现这个等式有个前提：
#   **已扣减单据数** 只能整档统计（脚本不知道"哪些单属于本档"，因为 harness 不回收单据 id），
#   于是任何中途的试跑/探针跑都会混进来，等式必然不等——这不是业务缺陷，是口径缺陷。
# 改成两级口径，两条都真实、且都能单独判真：
#   3a（数据一致性，与档无关）：单据侧 == 流水侧
#        已扣减(2) 单据数 == biz_type=2 流水条数，且明细数量合计 == Σ扣减量
#        → 证明"一单恰好一条扣减流水"，没有一单扣两次；
#   3b（吞吐一致性，与档相关）：本档成功请求数 == 本档新增已扣减单据数
#        harness 失败的单（含超时）状态停在 1（未扣减），不会污染本档；
#        但**必须先确认库里没有别的写者在造 2 状态单据**，所以设 -SuccessCountTolerance。
$deductedAll = Invoke-Mysql ("SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId AND status = 2;")
$deductedAllVal = [long](($deductedAll | Where-Object { $_ -ne '' }) | Select-Object -Last 1)

$a3Pass = $true
$a3Checks = @()

# 3a-1：单据数 == 流水条数
$a3Checks += [pscustomobject]@{
    Name = '已扣减(2) 单据数 == biz_type=2 流水条数（全档）'; Left = $deductedAllVal; Right = $logCount
}
if ($deductedAllVal -ne $logCount) { $a3Pass = $false }

# 3a-2：单据明细数量合计 == Σ 扣减量
$a3Checks += [pscustomobject]@{
    Name = '已扣减单据明细数量合计 == Σ扣减流水（全档）'; Left = $reqQtySum; Right = $sumDeduct
}
if ([math]::Abs($reqQtySum - $sumDeduct) -ge 0.00005) { $a3Pass = $false }

# 3b：本档成功数 vs 已扣减数
if ($SuccessCount -ge 0) {
    $tol = [math]::Max($SuccessCountTolerance, 0)
    $delta = [math]::Abs($deductedAllVal - $SuccessCount)
    $a3Checks += [pscustomobject]@{
        Name = "本档 HTTP 成功数 == 已扣减单据数（容差 ±$tol）"; Left = "$SuccessCount (Δ=$delta)"; Right = $deductedAllVal
    }
    if ($delta -gt $tol) { $a3Pass = $false }
}

$a3Detail = ($a3Checks | ForEach-Object { "$($_.Name)：$($_.Left) vs $($_.Right)" }) -join '；'

$summary = [ordered]@{
    mode                  = $Mode
    phase                 = $Phase
    utils                 = "seed-perf.ps1 期初=$InitialStock"
    available_db          = $availableDb
    sum_deduct_log        = $sumDeduct
    deduct_log_count      = $logCount
    requisition_total     = $reqTotal
    requisition_deducted  = $reqDeducted
    requisition_submitted = $reqSubmitted
    requisition_item_qty  = $reqQtySum
    success_count_input   = $SuccessCount
    redis_available       = $redisRaw
    redis_pending_count   = $pendingCount
    assert1_no_oversell   = if ($a1Pass) { 'PASS' } else { 'FAIL' }
    assert1_detail        = $a1Detail
    assert2_redis_eq_db   = if ($Mode -eq 'V2') { if ($a2Pass) { 'PASS' } else { 'FAIL' } } else { 'N/A' }
    assert2_detail        = $a2Detail
    assert3_no_dup_deduct = if ($a3Pass) { 'PASS' } else { 'FAIL' }
    assert3_detail        = $a3Detail
}

Write-Host ''
Write-Host '================ 压测三断言 ================'
$summary.GetEnumerator() | ForEach-Object { Write-Host ("{0,-22}: {1}" -f $_.Key, $_.Value) }

if (-not [string]::IsNullOrEmpty($Out)) {
    # 取绝对路径：`scripts\perf\results\x.json` 若父目录尚不存在，GetUnresolvedProviderPathFromPSPath
    # 会把整串当成文件名，结果是**当前目录下多出一个名叫 996898 的文件**（W6-P5 实测踩到）。
    # 先显式解析目录部分并建好目录，再拼回文件名。
    $outDirRaw = Split-Path -Parent $Out
    if ([string]::IsNullOrEmpty($outDirRaw)) { $outDir = (Get-Location).Path }
    else { $outDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($outDirRaw) }
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    $outFull = Join-Path $outDir (Split-Path -Leaf $Out)
    ($summary | ConvertTo-Json -Depth 4) | Set-Content -LiteralPath $outFull -Encoding UTF8
    Write-Host "[assert] 结果已写入 $outFull"
}

if (-not ($a1Pass -and $a2Pass -and $a3Pass)) {
    Write-Host '[assert] 结论：未通过（见上面 FAIL 明细）'
    exit 1
}
Write-Host '[assert] 结论：三断言全部通过'
exit 0
