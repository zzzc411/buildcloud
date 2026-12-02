<#
.SYNOPSIS
    全接口端到端验证（W8-P10）

.DESCRIPTION
    逐一调用四大自研模块（project / material / report）的所有核心接口，
    验证「前端页面能正常工作的后端前提」是否成立。

    为什么用 PowerShell 而不是 Java 测试：
      · 走的是真实 HTTP + 网关 + Nacos 服务发现，等同于浏览器行为
      · 能覆盖「网关路由配置是否正确」这类集成问题（单测测不到）
      · 结果直接可读，便于逐条核对

.PARAMETER BaseUrl
    网关地址（默认 http://127.0.0.1:48080/admin-api）

.EXAMPLE
    powershell -File scripts/e2e-api-test.ps1
#>
param(
    [string]$BaseUrl = 'http://127.0.0.1:48080/admin-api'
)

$ErrorActionPreference = 'Continue'
$ws = Split-Path -Parent $PSScriptRoot
$results = [System.Collections.Generic.List[object]]::new()

function Invoke-Api {
    param(
        [string]$Name,
        [string]$Method,
        [string]$Path,
        [string]$Body = $null,
        [string]$ContentType = 'application/json; charset=utf-8'
    )
    $url = "$BaseUrl$Path"
    $args = @('-s', '-X', $Method, $url,
              '-H', "Authorization: Bearer $script:token",
              '-H', 'tenant-id: 1')
    if ($Body) {
        Set-Content -LiteralPath "$env:TEMP\bc-body.json" -Value $Body -Encoding UTF8 -NoNewline
        $args += @('-H', "Content-Type: $ContentType", '--data-binary', "@$env:TEMP\bc-body.json")
    }

    $sw = [Diagnostics.Stopwatch]::StartNew()
    $raw = & curl.exe @args 2>&1
    $sw.Stop()

    $code = $null
    $msg = ''
    $data = $null
    try {
        $obj = ($raw -join '') | ConvertFrom-Json
        $code = $obj.code
        $msg = $obj.msg
        $data = $obj.data
    } catch {
        $msg = 'JSON 解析失败: ' + ($raw -join '').Substring(0, [Math]::Min(120, ($raw -join '').Length))
    }

    $ok = ($code -eq 0)
    $mark = if ($ok) { '✅' } else { '❌' }
    $detail = if ($ok) { '' } else { "  [$msg]" }
    Write-Host ("{0} {1,-42} {2,-6} {3,4}ms{4}" -f $mark, $Name, $Method, $sw.ElapsedMilliseconds, $detail)

    $results.Add([pscustomobject]@{
        Name = $Name; Method = $Method; Path = $Path
        Code = $code; Msg = $msg; Ms = $sw.ElapsedMilliseconds; Ok = $ok
    })
    return $data
}

# ---------------- 登录 ----------------
Write-Host "`n========== 0. 登录 ==========" -ForegroundColor Cyan
Set-Content -LiteralPath "$env:TEMP\bc-login.json" -Value '{"username":"admin","password":"admin123"}' -Encoding ASCII
$loginRaw = & curl.exe -s -X POST "$BaseUrl/system/auth/login" -H 'tenant-id: 1' -H 'Content-Type: application/json' --data-binary "@$env:TEMP\bc-login.json" 2>&1
$login = ($loginRaw -join '') | ConvertFrom-Json
if ($login.code -ne 0) {
    Write-Host "❌ 登录失败：$($login.msg)" -ForegroundColor Red
    exit 1
}
$script:token = $login.data.accessToken
Write-Host "✅ 登录成功（token ${($script:token.Substring(0,8))}...）" -ForegroundColor Green

# ---------------- 1. 项目域 ----------------
Write-Host "`n========== 1. 项目域（project 48084）==========" -ForegroundColor Cyan
$suffix = Get-Date -Format 'HHmmss'
# 字段与 ProjectSaveReqVO 对齐：status 必填（0=草案），日期字段名是 planStartDate/planEndDate
# W8 踩坑：一开始按前端直觉写了 startDate/endDate，后端报「项目状态不能为空」后才去核对 VO
$projBody = @{
    projectNo = "E2E-$suffix"
    projectName = "端到端测试项目-$suffix"
    projectType = 1
    status = 0
    contractAmount = 5000000
    planStartDate = '2026-12-03'
    planEndDate = '2027-12-31'
    managerId = 1
    managerName = '周梓聪'
    remark = 'E2E 自动创建'
} | ConvertTo-Json -Depth 5 -Compress

Invoke-Api -Name '项目-分页查询' -Method 'GET' -Path '/buildcloud-project/project/page?pageNo=1&pageSize=10' | Out-Null
$projId = Invoke-Api -Name '项目-创建' -Method 'POST' -Path '/buildcloud-project/project/create' -Body $projBody
if ($projId) {
    Invoke-Api -Name "项目-详情(id=$projId)" -Method 'GET' -Path "/buildcloud-project/project/get?id=$projId" | Out-Null
    $updBody = @{
        id = $projId; projectNo = "E2E-$suffix"; projectName = "端到端测试项目-已更新"
        projectType = 2; status = 0; contractAmount = 6000000
        planStartDate = '2026-12-03'; planEndDate = '2027-12-31'
        managerId = 1; managerName = '周梓聪'; remark = 'E2E 更新'
    } | ConvertTo-Json -Depth 5 -Compress
    Invoke-Api -Name '项目-更新' -Method 'PUT' -Path '/buildcloud-project/project/update' -Body $updBody | Out-Null
    Invoke-Api -Name '项目-状态流转选项' -Method 'GET' -Path '/buildcloud-project/project/list-next-status?status=0' | Out-Null
    Invoke-Api -Name '项目-更新状态(0→1)' -Method 'PUT' -Path '/buildcloud-project/project/update-status' `
        -Body (@{ id = $projId; status = 1 } | ConvertTo-Json -Compress) | Out-Null
}

# 合同
Invoke-Api -Name '合同-分页查询' -Method 'GET' -Path '/buildcloud-project/contract/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '合同-付款计划' -Method 'GET' -Path '/buildcloud-project/contract/payment-plan/page?pageNo=1&pageSize=10' | Out-Null
# 里程碑 / 成员
Invoke-Api -Name '里程碑-分页查询' -Method 'GET' -Path '/buildcloud-project/milestone/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '项目成员-分页查询' -Method 'GET' -Path '/buildcloud-project/member/page?pageNo=1&pageSize=10' | Out-Null

# ---------------- 2. 材料域 ----------------
Write-Host "`n========== 2. 材料域（material 48085）==========" -ForegroundColor Cyan
Invoke-Api -Name '物料分类-列表' -Method 'GET' -Path '/buildcloud-material/category/list' | Out-Null
Invoke-Api -Name '物料-分页查询' -Method 'GET' -Path '/buildcloud-material/material/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '供应商-分页查询' -Method 'GET' -Path '/buildcloud-material/supplier/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '申领-分页查询' -Method 'GET' -Path '/buildcloud-material/requisition/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '库存-分页查询' -Method 'GET' -Path '/buildcloud-material/stock/page?pageNo=1&pageSize=10' | Out-Null
# 必须带 projectId：bc_stock_log 按 project_id 分 32 片，缺分片键会广播所有分片（设计上的保护）
Invoke-Api -Name '库存流水-分页查询' -Method 'GET' -Path '/buildcloud-material/stock/stock-log/page?pageNo=1&pageSize=10&projectId=8001' | Out-Null

# 申领全链路（创建 → 提交）
$reqBody = @{
    projectId = 8001
    reqDate = '2026-12-03'
    remark = 'E2E 申领'
    items = @(@{ materialId = 8001; quantity = 1 })
} | ConvertTo-Json -Depth 5 -Compress
$reqId = Invoke-Api -Name '申领-创建草稿' -Method 'POST' -Path '/buildcloud-material/requisition/create' -Body $reqBody
if ($reqId) {
    Invoke-Api -Name "申领-详情(id=$reqId)" -Method 'GET' -Path "/buildcloud-material/requisition/get?id=$reqId" | Out-Null
    Invoke-Api -Name '申领-提交(V2链路)' -Method 'POST' -Path "/buildcloud-material/requisition/submit?id=$reqId" | Out-Null
}

# ---------------- 3. 报表域 ----------------
Write-Host "`n========== 3. 报表域（report 48086）==========" -ForegroundColor Cyan
Invoke-Api -Name '报表任务-分页查询' -Method 'GET' -Path '/buildcloud-report/job/page?pageNo=1&pageSize=10' | Out-Null
Invoke-Api -Name '报表汇总-项目成本' -Method 'GET' -Path '/buildcloud-report/summary/project-cost' | Out-Null

# ---------------- 4. 基座域（确认联调基础） ----------------
Write-Host "`n========== 4. 基座域（system / infra / bpm）==========" -ForegroundColor Cyan
Invoke-Api -Name '系统-用户列表' -Method 'GET' -Path '/system/user/page?pageNo=1&pageSize=5' | Out-Null
Invoke-Api -Name '系统-角色列表' -Method 'GET' -Path '/system/role/page?pageNo=1&pageSize=5' | Out-Null
Invoke-Api -Name '系统-菜单列表' -Method 'GET' -Path '/system/menu/list' | Out-Null
Invoke-Api -Name '基础设施-文件列表' -Method 'GET' -Path '/infra/file/page?pageNo=1&pageSize=5' | Out-Null
Invoke-Api -Name '工作流-待办任务' -Method 'GET' -Path '/bpm/task/todo-page?pageNo=1&pageSize=5' | Out-Null

# ---------------- 汇总 ----------------
Write-Host "`n================ 汇总 ================" -ForegroundColor Cyan
$total = $results.Count
$passed = ($results | Where-Object { $_.Ok }).Count
$failed = $total - $passed
Write-Host ("总计 {0} 个接口：成功 {1}，失败 {2}" -f $total, $passed, $failed) -ForegroundColor $(if ($failed -eq 0) { 'Green' } else { 'Yellow' })

if ($failed -gt 0) {
    Write-Host "`n失败的接口：" -ForegroundColor Red
    $results | Where-Object { -not $_.Ok } | ForEach-Object {
        Write-Host ("  {0}  {1} {2}  → code={3} msg={4}" -f $_.Name, $_.Method, $_.Path, $_.Code, $_.Msg) -ForegroundColor Red
    }
}

$avgMs = [Math]::Round(($results | Measure-Object -Property Ms -Average).Average, 1)
Write-Host ("`n平均响应时间: {0}ms" -f $avgMs) -ForegroundColor Cyan

# 输出 JSON
$outFile = Join-Path $ws 'scripts\perf\results\e2e-api-result.json'
New-Item -ItemType Directory -Path (Split-Path $outFile) -Force | Out-Null
@{ timestamp = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'); total = $total; passed = $passed; failed = $failed; avgMs = $avgMs; results = $results } |
    ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $outFile -Encoding UTF8
Write-Host "[输出] $outFile" -ForegroundColor DarkGray
