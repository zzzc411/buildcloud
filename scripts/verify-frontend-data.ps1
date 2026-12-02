<#
.SYNOPSIS
    前端页面数据链路验证（W8-P10）

.DESCRIPTION
    为什么单独一个脚本：
      e2e-api-test.ps1 验证的是「接口能不能调通」，
      本脚本验证的是「前端每个页面首屏要的数据能不能拿到」。
      两者关注点不同——页面可能接口通了但缺字段导致渲染空白。

    对每个前端页面，调用它首屏实际会发起的接口，检查：
      1. code == 0
      2. 返回结构符合页面预期（list / total 存在）
      3. 关键字段非空（避免页面显示一片「-」）

.EXAMPLE
    powershell -File scripts/verify-frontend-data.ps1
#>
param(
    [string]$BaseUrl = 'http://127.0.0.1:48080/admin-api'
)

$ErrorActionPreference = 'Continue'
$ws = Split-Path -Parent $PSScriptRoot
$checks = [System.Collections.Generic.List[object]]::new()

function Check-Page {
    param(
        [string]$Page,
        [string]$ApiPath,
        [string[]]$ExpectFields = @()
    )
    $url = "$BaseUrl$ApiPath"
    $raw = & curl.exe -s $url -H "Authorization: Bearer $script:token" -H 'tenant-id: 1' 2>&1
    $obj = $null
    try { $obj = ($raw -join '') | ConvertFrom-Json } catch {}

    $ok = ($obj -and $obj.code -eq 0)
    $issues = @()

    if ($ok) {
        $d = $obj.data
        # 分页接口应有 list/total
        if ($d -and ($null -ne $d.PSObject.Properties['list'])) {
            if ($null -eq $d.list) { $issues += 'list 为 null' }
        }
        # 检查关键字段
        if ($ExpectFields.Count -gt 0 -and $d -and $d.list -and $d.list.Count -gt 0) {
            $first = $d.list[0]
            foreach ($f in $ExpectFields) {
                if ($null -eq $first.PSObject.Properties[$f]) { $issues += "缺字段 $f" }
            }
        }
    } else {
        $issues += "code=$($obj.code) msg=$($obj.msg)"
    }

    $finalOk = $ok -and ($issues.Count -eq 0)
    $mark = if ($finalOk) { '✅' } else { '⚠️' }
    $rowCount = if ($ok -and $obj.data -and $obj.data.list) { $obj.data.list.Count } else { '-' }
    $detail = if ($issues.Count -gt 0) { '  ' + ($issues -join '; ') } else { '' }
    Write-Host ("{0} {1,-22} 数据 {2,4} 条{3}" -f $mark, $Page, $rowCount, $detail)

    $checks.Add([pscustomobject]@{ Page = $Page; Api = $ApiPath; Ok = $finalOk; Rows = $rowCount; Issues = ($issues -join '; ') })
}

# ---------------- 登录 ----------------
Set-Content -LiteralPath "$env:TEMP\bc-login.json" -Value '{"username":"admin","password":"admin123"}' -Encoding ASCII
$login = (& curl.exe -s -X POST "$BaseUrl/system/auth/login" -H 'tenant-id: 1' -H 'Content-Type: application/json' --data-binary "@$env:TEMP\bc-login.json" 2>&1 | Out-String) | ConvertFrom-Json
if ($login.code -ne 0) { Write-Host "❌ 登录失败" -ForegroundColor Red; exit 1 }
$script:token = $login.data.accessToken
$name = (& curl.exe -s "$BaseUrl/system/auth/get-permission-info" -H "Authorization: Bearer $script:token" -H 'tenant-id: 1' 2>&1 | Out-String) | ConvertFrom-Json
Write-Host "✅ 登录：$($name.data.user.nickname)  菜单 $($name.data.menus.Count) 个`n" -ForegroundColor Green

# ---------------- 逐页面校验 ----------------
Write-Host "========== 项目管理 ==========" -ForegroundColor Cyan
Check-Page -Page '项目台账' -ApiPath '/buildcloud-project/project/page?pageNo=1&pageSize=10' `
    -ExpectFields @('id', 'projectNo', 'projectName', 'projectType', 'status', 'contractAmount')
Check-Page -Page '合同管理' -ApiPath '/buildcloud-project/contract/page?pageNo=1&pageSize=10'
Check-Page -Page '收付款计划' -ApiPath '/buildcloud-project/contract/payment-plan/page?pageNo=1&pageSize=10'

Write-Host "`n========== 材料管理 ==========" -ForegroundColor Cyan
Check-Page -Page '申领管理' -ApiPath '/buildcloud-material/requisition/page?pageNo=1&pageSize=10' `
    -ExpectFields @('id', 'reqNo', 'projectId', 'status')
Check-Page -Page '库存查询' -ApiPath '/buildcloud-material/stock/page?pageNo=1&pageSize=10' `
    -ExpectFields @('id', 'projectId', 'materialId', 'availableQty', 'lockedQty')
Check-Page -Page '库存流水' -ApiPath '/buildcloud-material/stock/stock-log/page?pageNo=1&pageSize=10&projectId=8001' `
    -ExpectFields @('id', 'bizType', 'bizNo', 'quantity', 'balanceAfter')
Check-Page -Page '物料管理' -ApiPath '/buildcloud-material/material/page?pageNo=1&pageSize=10' `
    -ExpectFields @('id', 'materialNo', 'name', 'unit')
Check-Page -Page '供应商管理' -ApiPath '/buildcloud-material/supplier/page?pageNo=1&pageSize=10'
$cat = & curl.exe -s "$BaseUrl/buildcloud-material/category/list" -H "Authorization: Bearer $script:token" -H 'tenant-id: 1' 2>&1
$catObj = ($cat -join '') | ConvertFrom-Json
$catCount = if ($catObj.code -eq 0) { if ($catObj.data -is [array]) { $catObj.data.Count } else { $catObj.data.list.Count } } else { '-' }
$catMark = if ($catObj.code -eq 0) { '✅' } else { '⚠️' }
Write-Host ("{0} {1,-22} 数据 {2,4} 条" -f $catMark, '物料分类', $catCount)
$checks.Add([pscustomobject]@{ Page = '物料分类'; Api = '/material/category/list'; Ok = ($catObj.code -eq 0); Rows = $catCount; Issues = '' })

Write-Host "`n========== 报表中心 ==========" -ForegroundColor Cyan
Check-Page -Page '报表任务' -ApiPath '/buildcloud-report/job/page?pageNo=1&pageSize=10' `
    -ExpectFields @('id', 'reportType', 'status')

Write-Host "`n========== 基座页面 ==========" -ForegroundColor Cyan
Check-Page -Page '用户管理' -ApiPath '/system/user/page?pageNo=1&pageSize=5' -ExpectFields @('id', 'username', 'nickname')
Check-Page -Page '角色管理' -ApiPath '/system/role/page?pageNo=1&pageSize=5' -ExpectFields @('id', 'name', 'code')
$menuRaw = & curl.exe -s "$BaseUrl/system/menu/list" -H "Authorization: Bearer $script:token" -H 'tenant-id: 1' 2>&1
$menuObj = ($menuRaw -join '') | ConvertFrom-Json
$menuCount = if ($menuObj.code -eq 0) { $menuObj.data.Count } else { '-' }
$menuMark = if ($menuObj.code -eq 0) { '✅' } else { '⚠️' }
Write-Host ("{0} {1,-22} 数据 {2,4} 条" -f $menuMark, '菜单管理', $menuCount)
Check-Page -Page '文件管理' -ApiPath '/infra/file/page?pageNo=1&pageSize=5'
Check-Page -Page '待办任务' -ApiPath '/bpm/task/todo-page?pageNo=1&pageSize=5'

# ---------------- 汇总 ----------------
$total = $checks.Count
$passed = ($checks | Where-Object { $_.Ok }).Count
Write-Host "`n================ 汇总 ================" -ForegroundColor Cyan
Write-Host ("页面数据链路：{0}/{1} 正常" -f $passed, $total) -ForegroundColor $(if ($passed -eq $total) { 'Green' } else { 'Yellow' })

$bad = $checks | Where-Object { -not $_.Ok }
if ($bad) {
    Write-Host "`n需要关注：" -ForegroundColor Yellow
    $bad | ForEach-Object { Write-Host ("  {0}: {1}" -f $_.Page, $_.Issues) -ForegroundColor Yellow }
}

$outFile = Join-Path $ws 'scripts\perf\results\frontend-data-check.json'
New-Item -ItemType Directory -Path (Split-Path $outFile) -Force | Out-Null
@{ timestamp = (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'); total = $total; passed = $passed; checks = $checks } |
    ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $outFile -Encoding UTF8
Write-Host "`n[输出] $outFile" -ForegroundColor DarkGray
