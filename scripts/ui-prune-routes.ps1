# =============================================================================
# 裁剪前端路由：移除指向已删除模块的路由块
#
# 背景：删除了 src/views 下的 16 个业务模块后，src/router/modules/remaining.ts
#       里仍有 80+ 处 import 指向它们，导致 vite 预转换报 "Failed to resolve import"。
#
# 做法：解析 remaining.ts 的 RouteRecordRaw 数组，按元素边界切块，
#       丢弃 component 指向已删除模块的整块。比正则逐行删更安全——
#       逐行删很容易留下孤立的 { } 或逗号，导致语法错误。
#
# 已删模块（不在 views 目录里了）：
#   crm erp fms hrm im iot mall mes oa pay pms report wms member mp ai1
#
# 用法：
#   powershell -File scripts/ui-prune-routes.ps1 -DryRun    # 只看会删什么
#   powershell -File scripts/ui-prune-routes.ps1            # 实际执行
# =============================================================================
param(
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$ws = Split-Path -Parent $PSScriptRoot
$uiRoot = Join-Path $ws 'yudao-ui\yudao-ui-admin-vue3'
$viewsDir = Join-Path $uiRoot 'src\views'
$routeFile = Join-Path $uiRoot 'src\router\modules\remaining.ts'

if (-not (Test-Path $routeFile)) { throw "找不到 $routeFile" }

# 实际存在的 views 顶层目录 = 保留白名单
$existing = @(Get-ChildItem $viewsDir -Directory | ForEach-Object { $_.Name })
Write-Host "[信息] 当前 views 保留模块：$($existing -join ', ')" -ForegroundColor Cyan

$content = [System.IO.File]::ReadAllText($routeFile, [Text.Encoding]::UTF8)
$lines = $content -split "`r?`n"

# ---- 收集要丢弃的行号区间 ----
# 策略：找到每个 "@@views/{module}/..." 的引用，判断 module 是否还在；
#       不在则向前找最近的 "{" 开始行、向后找到匹配的 "}", 把整块丢弃。
$dropRanges = New-Object System.Collections.Generic.List[object]

for ($i = 0; $i -lt $lines.Count; $i++) {
    $line = $lines[$i]
    if ($line -notmatch "@/views/([a-zA-Z0-9_]+)/") { continue }
    $module = $Matches[1]
    # 【判断依据修正】不按模块目录是否存在，而是看**被引用的那个 .vue 文件还在不在**。
    # 原因：report 目录下有基座 ajreport（已删）和我们要新建的报表（还没建），
    # 只看模块名会误判。文件级判断才是准的。
    $relPath = $line -replace '.*@/views/([^"'']+).*', '$1'
    $targetFile = Join-Path (Join-Path $uiRoot 'src\views') ($relPath -replace '/', '\')
    if (Test-Path $targetFile) { continue }

    # 向前找路由对象起始：块开始必然是单独一行的 "{"（upstream 格式如此）。
    # 【修正】原实现先判断 "},"，会在已经是块中间时误判——
    #   例如引用行上方是 "}," 时，$k+1 可能仍是本块内部，导致起点偏后、末尾多留一个 "}"。
    $start = $i
    for ($k = $i; $k -ge 0; $k--) {
        if ($lines[$k].Trim() -eq '{') { $start = $k; break }
    }

    # 向后找花括号配平
    $depth = 0
    $foundOpen = $false
    $end = $i
    for ($k = $start; $k -lt $lines.Count; $k++) {
        foreach ($ch in $lines[$k].ToCharArray()) {
            if ($ch -eq '{') { $depth++; $foundOpen = $true }
            elseif ($ch -eq '}') { $depth-- }
        }
        if ($foundOpen -and $depth -eq 0) {
            $end = $k
            # 若下一行是 "}," 就一并吃掉
            if ($k + 1 -lt $lines.Count -and $lines[$k + 1].Trim() -eq '},') {
                $end = $k + 1
            }
            break
        }
    }

    $dropRanges.Add([pscustomobject]@{ Module = $module; Start = $start; End = $end; RefLine = $i })
    $i = $end   # 跳过已处理块
}

if ($dropRanges.Count -eq 0) {
    Write-Host "[信息] 没有需要删除的路由块" -ForegroundColor Green
    return
}

Write-Host "`n[计划] 将删除 $($dropRanges.Count) 个路由块：" -ForegroundColor Yellow
$dropRanges | Group-Object Module | Sort-Object Count -Descending | ForEach-Object {
    Write-Host ("  {0,-10} {1} 块" -f $_.Name, $_.Count)
}

if ($DryRun) {
    Write-Host "`n[DryRun] 不实际修改。涉及的块：" -ForegroundColor Cyan
    $dropRanges | Select-Object -First 10 | ForEach-Object {
        Write-Host ("  {0}: L{1}-L{2}" -f $_.Module, ($_.Start + 1), ($_.End + 1))
    }
    return
}

# ---- 执行删除 ----
$dropSet = New-Object 'System.Collections.Generic.HashSet[int]'
foreach ($r in $dropRanges) {
    for ($k = $r.Start; $k -le $r.End; $k++) { [void]$dropSet.Add($k) }
}

$kept = New-Object System.Collections.Generic.List[string]
for ($i = 0; $i -lt $lines.Count; $i++) {
    if ($dropSet.Contains($i)) { continue }
    $kept.Add($lines[$i])
}

# ---- 语法自检：花括号必须配平 ----
$newContent = ($kept -join "`r`n")
$open = ([regex]::Matches($newContent, '\{')).Count
$close = ([regex]::Matches($newContent, '\}')).Count
if ($open -ne $close) {
    throw "花括号不配平！{ =$open, } =$close。已中止，原文件未修改。"
}

# 备份
$bak = "$routeFile.bak"
if (-not (Test-Path $bak)) { Copy-Item $routeFile $bak }

[System.IO.File]::WriteAllText($routeFile, $newContent, (New-Object Text.UTF8Encoding($false)))

Write-Host "`n[完成] 删除 $($dropSet.Count) 行，剩余 $($kept.Count) 行（花括号配平 {=$open }=$close）" -ForegroundColor Green
Write-Host "[备份] $bak" -ForegroundColor DarkGray
