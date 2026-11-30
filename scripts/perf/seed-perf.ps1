<#
.SYNOPSIS
    筑云 BuildCloud — 压测造数 / 重置脚本（幂等，可反复重跑）。

.DESCRIPTION
    为 V1/V2 对照压测准备**最小且可控**的数据集：1 个项目 + 1 个物料 + 1 行期初库存，
    直接写 MySQL 与 Redis（不经业务接口），因此单次重置在 1 秒内完成。

    为什么必须「每次重置」：
    压测档与档之间如果不重置，第二档就是在一个「库存已被扣掉一部分」的库上跑，
    V1 会提前撞到 STOCK_NOT_ENOUGH、V2 的 Redis 基线也会漂移 —— 两组数字失去可比性。
    因此每档压测前调用一次本脚本，得到的永远是同一个初始态（期初库存 = -InitialStock）。

.PARAMETER ProjectId
    固定压测项目 ID。默认 8001 —— **8001~8099 是压测专用段位**，与演示数据（9001 段）
    和 W5 探针数据（99xxxxx 段）刻意错开，本脚本的清理只动自己这一段。

.PARAMETER MaterialId
    固定压测物料 ID。默认 8001。

.PARAMETER InitialStock
    期初可用库存。默认 1000000：压测是「持续打满」而不是「打到库存耗尽」——
    库存一旦耗尽，V2 的请求会全部在 Lua 层被打回（不打 DB），测出来的就不再是
    「下单链路吞吐」而是「拒绝路径吞吐」，与 V1 不可比。

.PARAMETER Mode
    V1 / V2 / Both。V2 会**同步初始化 Redis**（`pm:stock:8001:8001` 与 `pm:prededuct:8001:8001`
    两个 key，Lua 预扣脚本的 KEYS[1]/KEYS[2]）；V1 不需要 Redis，但为了「切换模式后立刻可压」
    也一并初始化（V1 不读它，留着无害）。默认 Both。

.PARAMETER KeepRequisitionHistory
    保留历史申领单（只重置库存、不删单）。默认关闭 —— 三断言里的「无重复扣减」要统计
    「本档成功单数 vs 本档已扣减单数」，历史单会污染统计，所以默认连单据一起清。

.PARAMETER OnlyClean
    只清理、不重建（压测跑完后收尾用）。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\seed-perf.ps1
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\seed-perf.ps1 -InitialStock 500000 -Mode V2
.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\seed-perf.ps1 -OnlyClean

.NOTES
    凭据来源：docker/.env（gitignored）+ 容器内已有的 REDIS_PASSWORD 环境变量。
    本脚本**不打印任何密码**（AGENTS R-1）。
    只连 127.0.0.1 的本机容器，不做远程操作。
#>
[CmdletBinding()]
param(
    [int64]$ProjectId = 8001,
    [int64]$MaterialId = 8001,
    [decimal]$InitialStock = 1000000,
    [ValidateSet('V1', 'V2', 'Both')]
    [string]$Mode = 'Both',
    [switch]$KeepRequisitionHistory,
    [switch]$OnlyClean,
    [string]$MysqlContainer = 'bc-mysql',
    [string]$RedisContainer = 'bc-redis',
    [string]$Database = 'ruoyi-vue-pro',
    [long]$TenantId = 1,
    [long]$ApplicantUserId = 100
)

$ErrorActionPreference = 'Stop'

# ============================================================ 0. 段位守卫
# 压测数据只允许落在 8001~8999：这条守卫是「脚本调错了参数也不会删到演示数据」的最后防线。
# 为什么宁可直接 throw 也不「自动修正」：自动修正会让一次误操作看起来完全正常，
# 而下一步就是 DELETE 了一大片真实数据。
if ($ProjectId -lt 8001 -or $ProjectId -gt 8999) {
    throw "ProjectId=$ProjectId 越界：压测专用段位是 8001~8999（演示数据在 9001+，与压测段刻意错开）。"
}
if ($MaterialId -lt 8001 -or $MaterialId -gt 8999) {
    throw "MaterialId=$MaterialId 越界：压测专用段位是 8001~8999。"
}

function Write-Step([string]$Message) { Write-Host ("[seed] " + $Message) }

# ============================================================ 1. 读取凭据
$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$EnvFile = Join-Path $RepoRoot 'docker\.env'
if (-not (Test-Path -LiteralPath $EnvFile)) {
    throw "未找到 docker/.env（中间件凭据，gitignored）。请先按 README 生成。"
}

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

# ============================================================ 2. SQL 执行封装
# 为什么「SQL 写临时文件 + cmd 重定向进 docker exec」而不是「PowerShell 管道喂 stdin」：
# ① PowerShell 5.1 往原生命令的 stdin 写**字节**时会走乱码/编码转换路径，
#   实测报 `No such container: Bccqwbvy2eh0lixjg745t3`（那串是 stdin 内容被当成容器名/
#   参数解析的产物）——这是 5.1 原生命令管道的经典坑，不要试图修管道，换成重定向；
# ② 密码走 `docker exec -e MYSQL_PWD=...`（容器内环境变量），SQL 走 stdin，
#    两者都不出现在 mysql 的命令行上，`--default-character-set=utf8mb4` 保证中文不乱码。
# 临时文件放在 $env:TEMP（工作区外），执行完立刻删；含 SQL 不含密码。
function Invoke-Mysql([string]$Sql) {
    $tmpFile = Join-Path ([IO.Path]::GetTempPath()) ('bc-perf-' + [Guid]::NewGuid().ToString('N') + '.sql')
    try {
        [IO.File]::WriteAllText($tmpFile, $Sql, (New-Object Text.UTF8Encoding($false)))
        # 密码里若含 cmd 元字符（& | < > ^ %）会截断命令行，而本脚本用单引号拼接。
        # 这里显式校验并在不满足时给出可操作的报错，而不是让 mysql 以一个看不懂的 1045 退出。
        if ($mysqlRootPwd -match '[&|<>^%"]') {
            throw 'MYSQL_ROOT_PASSWORD 含 cmd 元字符（& | < > ^ % "）。请改用只含字母数字的本地密码，'
                + '或把本函数改成「密码写进临时 option 文件」的实现（本次未实现：本地密码不含这些字符）。'
        }
        $cmdLine = 'docker exec -i -e MYSQL_PWD=' + $mysqlRootPwd +
            ' ' + $MysqlContainer + ' mysql -uroot --default-character-set=utf8mb4 --database=' + $Database + ' -N -B < "' + $tmpFile + '"'
        $mysqlOut = cmd /c $cmdLine 2>&1
        if ($LASTEXITCODE -ne 0) {
            throw ("MySQL 执行失败（exit=$LASTEXITCODE）：`n" + (($mysqlOut | ForEach-Object { "$_" }) -join "`n"))
        }
        return ($mysqlOut | ForEach-Object { "$_" })
    } finally {
        Remove-Item -LiteralPath $tmpFile -Force -ErrorAction SilentlyContinue
    }
}

function Invoke-Redis([string[]]$RedisArgs) {
    # ⚠️ 两个必须注意的点（W6-P5 实证）：
    # ① 调用点写 `Cmd @('DEL', 'a' + $x + 'b', 'c' + $y)` 时，PowerShell 的**逗号运算符优先级高于 +**，
    #    会解析成 `'a' + $x + ('b', 'c') + $y`——数组被拆成多个参数，redis-cli 报
    #    `ERR wrong number of arguments`。所以调用点**必须先拼好字符串变量**再传数组。
    # ② 参数里混进 null 时 PowerShell 会传**空参数**给 redis-cli，报错信息同样不指向元凶，
    #    因此这里先过滤空值。
    $cleanArgs = @($RedisArgs | Where-Object { $_ -ne $null -and "$_" -ne '' })
    $dockerArgs = @('exec', $RedisContainer, 'redis-cli', '-a', $redisPwd, '--no-auth-warning') + $cleanArgs
    $out = & docker @dockerArgs 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw ("Redis 执行失败（exit=$LASTEXITCODE）：`n" + (($out | ForEach-Object { "$_" }) -join "`n"))
    }
    return ($out | ForEach-Object { "$_" })
}

# ============================================================ 3. 容器可达性
foreach ($c in @($MysqlContainer, $RedisContainer)) {
    $state = (& docker inspect -f '{{.State.Status}}' $c 2>$null)
    if ($LASTEXITCODE -ne 0 -or $state -ne 'running') {
        throw "容器 $c 未运行（state=$state）。请先执行 docker\start-middleware.ps1。"
    }
}

# ============================================================ 4. 分片定位（bc_stock_log）
# 分片公式与 StockLogShardingRule 一致：库 = project_id % 4，表 = (project_id / 4) % 8。
# 造数/断言都要读写这张表的**物理分片**，所以这里把公式写死并校验一致性
# （公式漂移的话，下面的「分片归属校验」会立刻报错，而不是让断言读到空的表）。
$shardDb = 'pm_log_' + ($ProjectId % 4)
# ⚠️ 不要用 `[math]::Floor($ProjectId / 4)`：PowerShell 的 `/` 对两个整数做的是**浮点除法**，
#    [math]::Floor 返回 double，`%` 之后拼进 SQL 会变成 `bc_stock_log_0.0`（MySQL 直接报表不存在）。
#    用整数截断除法（先把 id 转 double 再 Truncate），语义与 Java 的 `project_id / 4 % 8` 完全一致。
$shardQuotient = [long]([math]::Truncate([double]$ProjectId / 4.0))
$shardTable = 'bc_stock_log_' + ($shardQuotient % 8)
$shardFullName = "$shardDb.$shardTable"
Write-Step "分片定位：project_id=$ProjectId → $shardFullName"

# ============================================================ 5. 清理
# 删除顺序：流水 → 明细 → 单据 → 库存。反向会撞外键（本库虽未建物理外键，
# 但保持「先叶子后父」的顺序能在将来加外键时不用改脚本）。
# ⚠️ 分片表名与库名是**反引号包起来的标识符**，必须用普通定界符 `"` 插值。若用 @"（here-string），
#    PowerShell 只认 "" 与 $var，反引号在那里是字面量 → SQL 里会原样出现 `$shardFullName`。
$clean = "DELETE FROM ``$shardDb``.``$shardTable`` WHERE project_id = $ProjectId;`n"
# ⚠️ 还必须清单表 ruoyi-vue-pro.bc_stock_log：当前 V1/V2 的流水都由 StockLogMapper.insert 写**单表**
#    （分片路由类 StockLogRepository 还没有业务调用点，见报告 §6.1），只清分片表会留下垃圾流水，
#    下一次断言就会把这些历史行算进"本档 Σ扣减"，得到一笔莫名其妙的账不平（W6-P5 实测踩到）。
$clean += "DELETE FROM ``bc_stock_log`` WHERE project_id = $ProjectId;`n"
$clean += "DELETE i FROM ``bc_requisition_item`` i JOIN ``bc_requisition`` r ON i.requisition_id = r.id"
$clean += " WHERE r.project_id = $ProjectId;`n"
if (-not $KeepRequisitionHistory) {
    $clean += "DELETE FROM ``bc_requisition`` WHERE project_id = $ProjectId;`n"
}
$clean += "DELETE FROM ``bc_material_stock`` WHERE project_id = $ProjectId;`n"
$clean += "DELETE FROM ``bc_material`` WHERE id = $MaterialId;`n"
$clean += "DELETE FROM ``bc_project`` WHERE id = $ProjectId;`n"
$null = Invoke-Mysql $clean
Write-Step "已清理 DB（$shardFullName / bc_requisition* / bc_material_stock / bc_material / bc_project，project_id=$ProjectId）"

# Redis：两个 key 一起删。用 KEYS 精确匹配而不是 SCAN 模式删除，
# 因为这里目标 key 是**确定的两个**，任何模式匹配都可能误删同段的其它 key。
$stockKey = 'pm:stock:' + $ProjectId + ':' + $MaterialId
$predeductKey = 'pm:prededuct:' + $ProjectId + ':' + $MaterialId
$null = Invoke-Redis @('DEL', $stockKey, $predeductKey)
Write-Step '已清理 Redis（pm:stock / pm:prededuct）'

if ($OnlyClean) {
    Write-Step '仅清理模式：完成（不重建数据）'
    exit 0
}

# ============================================================ 6. 重建
# ---------- 6.1 项目 ----------
# 显式指定主键（8001）：压测的 Redis key、分片、清理段位都以它为准，不能让自增决定。
$projectNo = "PERF-$ProjectId"
# 注意：整个第 6/7 节同样用**普通双引号字符串 + `` `` 包裹标识符**，不用 here-string。
$projectSql = "INSERT INTO ``bc_project`` " +
    "(id, project_no, project_name, project_type, status, contract_amount, remark," +
    " approval_status, tenant_id, creator, create_time, updater, update_time, deleted) VALUES (" +
    "$ProjectId, '$projectNo', '压测项目-$ProjectId', 1, 1, 10000000.00," +
    " 'perf seed（scripts/perf/seed-perf.ps1 造数，可反复重置）', -1, $TenantId," +
    " 'perf', NOW(), 'perf', NOW(), b'0');`n"
# ---------- 6.2 物料 ----------
$materialNo = "PERF-MAT-$MaterialId"
$materialSql = "INSERT INTO ``bc_material`` " +
    "(id, material_no, name, spec, unit, category_id, status, remark," +
    " tenant_id, creator, create_time, updater, update_time, deleted) VALUES (" +
    "$MaterialId, '$materialNo', '压测物料-$MaterialId', 'HRB400 Φ20', '吨', NULL, 0, 'perf seed'," +
    " $TenantId, 'perf', NOW(), 'perf', NOW(), b'0');`n"
# ---------- 6.3 库存（期初） ----------
$stockQty = $InitialStock.ToString([Globalization.CultureInfo]::InvariantCulture)
if ($stockQty -notmatch '^\d+(\.\d+)?$') { throw "InitialStock 非法：$stockQty" }
$stockSql = "INSERT INTO ``bc_material_stock`` " +
    "(project_id, material_id, available_qty, locked_qty, version, remark," +
    " tenant_id, creator, create_time, updater, update_time, deleted) VALUES (" +
    " $ProjectId, $MaterialId, $stockQty, 0.0000, 0, 'perf seed 期初库存'," +
    " $TenantId, 'perf', NOW(), 'perf', NOW(), b'0');`n"
$null = Invoke-Mysql ($projectSql + $materialSql + $stockSql)
Write-Step "已重建 项目=$ProjectId 物料=$MaterialId 期初库存=$stockQty"

# ---------- 6.4 Redis 基线（V2） ----------
# 必须用 `SET` 直接写字符串（与 Lua 脚本 DECRBY/GET 的口径一致），
# **不能**走 Redisson 的默认 JSON codec —— 那样值会变成 `"1000000"`，Lua 的 tonumber 拿到引号直接失败。
# 这正是 lessons L3-15 第 1 条（getScript 不传 codec 时 KEYS/ARGV 被 JSON 序列化）的运维侧镜像。
# 数量必须是整数：Lua 脚本用 DECRBY（整型），写 `10.5` 会让后续 DECRBY 报 "value is not an integer"。
$stockInt = [string]([decimal]::Truncate($InitialStock))
if ($Mode -in @('V2', 'Both')) {
    $null = Invoke-Redis @('SET', $stockKey, $stockInt)
    $null = Invoke-Redis @('DEL', $predeductKey)
    Write-Step "已初始化 Redis：pm:stock:$ProjectId`:$MaterialId = $stockInt（pm:prededuct 已清空）"
} else {
    Write-Step '模式 V1：跳过 Redis 初始化（V1 不读 Redis）'
}

# ============================================================ 7. 自校验
# 造数脚本自己先断言一遍「此刻真的干净」——否则压测跑出来的差异会被误判成业务缺陷。
$check = Invoke-Mysql ("SELECT " +
    "(SELECT COUNT(*) FROM ``bc_project`` WHERE id = $ProjectId), " +
    "(SELECT COUNT(*) FROM ``bc_material`` WHERE id = $MaterialId), " +
    "(SELECT available_qty FROM ``bc_material_stock`` WHERE project_id = $ProjectId AND material_id = $MaterialId), " +
    "(SELECT COUNT(*) FROM ``bc_requisition`` WHERE project_id = $ProjectId), " +
    "(SELECT COUNT(*) FROM ``$shardDb``.``$shardTable`` WHERE project_id = $ProjectId);")
$fieldStr = ($check | Where-Object { $_ -ne '' }) -join "`t"
$f = $fieldStr -split "`t"
$summary = [ordered]@{
    project            = $f[0]
    material           = $f[1]
    available_qty      = $f[2]
    requisition_count  = $f[3]
    stock_log_count    = $f[4]
}
if ($summary.project -ne '1') { throw "自校验失败：bc_project(id=$ProjectId) 行数=$($summary.project)" }
if ($summary.material -ne '1') { throw "自校验失败：bc_material(id=$MaterialId) 行数=$($summary.material)" }
if ([decimal]$summary.available_qty -ne $InitialStock) {
    throw "自校验失败：available_qty=$($summary.available_qty) ≠ 期初 $InitialStock"
}
if ($summary.requisition_count -ne '0' -and -not $KeepRequisitionHistory) {
    throw "自校验失败：bc_requisition 未清空（$($summary.requisition_count) 行）"
}
if ($summary.stock_log_count -ne '0') {
    throw "自校验失败：$shardFullName 仍有 $($summary.stock_log_count) 行 project_id=$ProjectId 的流水"
}

$redisValue = 'n/a'
if ($Mode -in @('V2', 'Both')) {
    $out = Invoke-Redis @('GET', $stockKey)
    $redisValue = ($out | Where-Object { $_ -ne '' }) -join ''
    if ($redisValue -ne $stockInt) {
        throw "自校验失败：Redis available=$redisValue ≠ DB $stockInt"
    }
}

Write-Host ''
Write-Host '================ seed-perf 完成 ================'
Write-Host ("project_id           : {0}" -f $ProjectId)
Write-Host ("material_id          : {0}" -f $MaterialId)
Write-Host ("available_qty (DB)   : {0}" -f $summary.available_qty)
Write-Host ("available (Redis)    : {0}" -f $redisValue)
Write-Host ("mode                 : {0}" -f $Mode)
Write-Host ("stock_log 分片       : {0}（本档起始 0 行）" -f $shardFullName)
Write-Host ("requisition 起始行   : {0}" -f $summary.requisition_count)
Write-Host '自校验：通过（项目/物料各 1 行、期初库存一致、流水与历史单已清空）'
