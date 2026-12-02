<#
.SYNOPSIS
    并发压测器（W8，性能瓶颈定位）—— 最简可靠版

.DESCRIPTION
    设计取舍：
      试过 Runspace 池和 Task 并发，在 PowerShell 5.1 下都有兼容/异常传播问题
      （W8 实测：Task.WaitAll 聚合异常、Synchronized 哈希表 $state.ok++ 报 pipeline 错误）。

      **最终方案：直接用 curl.exe 的 --parallel 特性**。
      curl 7.66+ 原生支持并行请求，性能好且不依赖 PowerShell 的并发模型。
      这是最稳、最少坑的方式。

    输出：每条请求的一行结果（JSON），最后统计。

.PARAMETER BaseUrl      服务基地址（含 /admin-api）
.PARAMETER Token        登录 token
.PARAMETER Concurrency  并发数
.PARAMETER Seconds      压测秒数
.PARAMETER IdFile       单据 ID 列表文件
.PARAMETER Label        标签
#>
param(
    [Parameter(Mandatory = $true)][string]$BaseUrl,
    [Parameter(Mandatory = $true)][string]$Token,
    [Parameter(Mandatory = $true)][int]$Concurrency,
    [Parameter(Mandatory = $true)][int]$Seconds,
    [Parameter(Mandatory = $true)][string]$IdFile,
    [string]$Label = 'run'
)

$ErrorActionPreference = 'Continue'

$ids = @([System.IO.File]::ReadAllLines($IdFile) | Where-Object { $_.Trim() -ne '' })
if ($ids.Count -eq 0) { throw "单据列表为空：$IdFile" }

# 计算本轮要提交多少张：并发 × 秒数 ÷ 预估单请求耗时（保守取 0.1s 即 10 QPS × 并发）
$maxRequests = [Math]::Min($ids.Count, [Math]::Max($Concurrency * 20, 100))
$batch = $ids[0..($maxRequests - 1)]

Write-Host "[$Label] $($batch.Count) 张单 × $Concurrency 并发，目标 $Seconds 秒" -ForegroundColor Cyan

# 生成 curl 配置文件（每行一个 url）
$cfgFile = Join-Path $env:TEMP "bc-curl-$Label.cfg"
$lines = foreach ($id in $batch) {
    "url = `"$BaseUrl/buildcloud-material/requisition/submit?id=$id`""
}
[System.IO.File]::WriteAllLines($cfgFile, $lines, [Text.Encoding]::ASCII)

$respFile = Join-Path $env:TEMP "bc-resp-$Label.txt"

$sw = [Diagnostics.Stopwatch]::StartNew()

# curl --parallel：所有请求并行发出，--parallel-max 控制同时在飞的连接数
$args = @(
    '-s', '--parallel', '--parallel-max', "$Concurrency",
    '-H', "Authorization: Bearer $Token",
    '-H', 'tenant-id: 1',
    '--max-time', '120',
    '-K', $cfgFile,
    '-o', $respFile
)

& curl.exe @args 2>&1 | Out-Null

$sw.Stop()
$elapsed = $sw.Elapsed.TotalSeconds

# 读结果统计
$raw = [System.IO.File]::ReadAllText($respFile, [Text.Encoding]::UTF8)
$okCount = ([regex]::Matches($raw, '"code"\s*:\s*0')).Count
$totalResp = ([regex]::Matches($raw, '"code"\s*:')).Count

$qps = if ($elapsed -gt 0) { [Math]::Round($okCount / $elapsed, 2) } else { 0 }
$avgMs = if ($okCount -gt 0) { [Math]::Round($elapsed * 1000 / $okCount, 1) } else { 0 }

$result = @{
    label           = $Label
    baseUrl         = $BaseUrl
    concurrency     = $Concurrency
    requested       = $batch.Count
    ok              = $okCount
    responses       = $totalResp
    elapsedSec      = [Math]::Round($elapsed, 2)
    qps             = $qps
    avgLatencyMs    = $avgMs
}

Write-Host ("[{0}] 请求={1} 成功={2} 耗时={3}s QPS={4} 平均延迟={5}ms" -f `
    $Label, $batch.Count, $okCount, $result.elapsedSec, $qps, $avgMs) -ForegroundColor Green

Remove-Item $cfgFile -ErrorAction SilentlyContinue
$result | ConvertTo-Json -Compress
