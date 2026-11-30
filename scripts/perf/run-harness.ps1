<#
.SYNOPSIS
    编译并运行 PerfSubmitHarness（不引入新依赖：只用 JDK 17 + fat jar 里已有的 Jackson）。

.DESCRIPTION
    为什么从 fat jar 的 BOOT-INF/lib 里借 Jackson、而不是在 pom 里加依赖：
    AGENTS §6.4「不主动新增依赖」。harness 是测试工具，不该为它给业务工程加运行期依赖；
    而压测机本来就有一份业务服务的 fat jar（里面 BOOT-INF/lib/jackson-databind-*.jar 等都在）。
    这样 mvn package 与压测之间不需要任何额外步骤，也不会污染 material 模块的依赖树。

    产物位置：scripts/perf/target/classes（与源码目录分离，可随时整个删掉）。

.PARAMETER ClasspathJar
    用来借 Jackson 的 fat jar。默认取 material 服务的 fat jar。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\perf\run-harness.ps1 -Mode V1 -Concurrency 100 -MeasureSeconds 60

.NOTES
    踩坑记录（W6-P5 实证）：
    ① 本文件必须 UTF-8 **带 BOM**，否则 Windows PowerShell 5.1 按 ANSI 解析，
       中文字符串里的字节可能凑出引号，整份脚本语法崩掉（lessons L1-3）；
    ② 变量不要命名为 $Java / $Jar / $Host —— 它们在 PowerShell 里是内置/引擎变量，
       runspace 处于 UTF8NoBOM 配置时会在参数绑定阶段报
       "A positional parameter cannot be found that accepts argument '+'"
       （报错行号指向 param 块，其实跟 param 毫无关系，极易误判）。
#>
[CmdletBinding()]
param(
    [string]$JavaHome = 'D:\project\tools\jdk-17.0.21.1+2',
    [string]$ClasspathJar = '',
    [ValidateSet('V1', 'V2', 'UNKNOWN')]
    [string]$Mode = 'V1',
    [int]$Concurrency = 100,
    [int]$WarmupSeconds = 10,
    [int]$MeasureSeconds = 60,
    [long]$ProjectId = 8001,
    [long]$MaterialId = 8001,
    [long]$ApplicantUserId = 100,
    [string]$BaseUrl = 'http://127.0.0.1:48080',
    [string]$Token = '',
    [string]$LoginUsername = 'admin',
    [string]$LoginPassword = 'admin123',
    [string]$TenantId = '1',
    [string]$Label = '',
    [string]$Out = '',
    [switch]$CompileOnly,
    [switch]$PerTx,
    [switch]$DiagOnly,
    [switch]$SkipPrepare
)

$ErrorActionPreference = 'Stop'
$PerfDir = $PSScriptRoot
$RepoRoot = Split-Path -Parent (Split-Path -Parent $PerfDir)

$javacExe = Join-Path $JavaHome 'bin\javac.exe'
$javaExe = Join-Path $JavaHome 'bin\java.exe'
$jarExe = Join-Path $JavaHome 'bin\jar.exe'
foreach ($exe in @($javacExe, $javaExe, $jarExe)) {
    if (-not (Test-Path -LiteralPath $exe)) { throw "未找到 $exe：-JavaHome 需指向 JDK 17（本机默认 D:\project\tools\jdk-17.0.21.1+2）" }
}

if ([string]::IsNullOrEmpty($ClasspathJar)) {
    $candidate = Join-Path $RepoRoot 'buildcloud-module-material\buildcloud-module-material-server\target\buildcloud-module-material-server.jar'
    if (-not (Test-Path -LiteralPath $candidate)) {
        throw "未找到 $candidate。请先 mvn -DskipTests package 构建 material 服务（harness 从这里借 Jackson）。"
    }
    $ClasspathJar = $candidate
}

$outClasses = Join-Path $PerfDir 'target\classes'
$libDir = Join-Path $PerfDir 'target\lib'
New-Item -ItemType Directory -Force -Path $outClasses, $libDir | Out-Null

# ---------------------------------------------------------------- 抽出需要的 jar
# 只解出 harness 真正用到的三个 jar（jackson-core / databind / annotations），
# 不解整个 BOOT-INF/lib（fat jar 里 200+ 个 jar，全解要几秒且没必要）。
$wanted = @('jackson-databind', 'jackson-core', 'jackson-annotations')
$extracted = @()
foreach ($prefix in $wanted) {
    $existing = Get-ChildItem -LiteralPath $libDir -Filter "$prefix-*.jar" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($existing) { $extracted += $existing.FullName; continue }

    $entries = & $jarExe tf $ClasspathJar
    if ($LASTEXITCODE -ne 0) { throw "java -jar tf $ClasspathJar 失败" }
    $entry = @($entries | Where-Object { $_ -match "^BOOT-INF/lib/$prefix-[0-9].*\.jar$" })[0]
    if (-not $entry) { throw "fat jar $ClasspathJar 的 BOOT-INF/lib 下没有 $prefix-*.jar" }

    Push-Location $libDir
    try {
        & $jarExe xf $ClasspathJar $entry
        if ($LASTEXITCODE -ne 0) { throw "解出 $entry 失败" }
        $flat = Split-Path -Leaf $entry
        Move-Item -LiteralPath (Join-Path $libDir ('BOOT-INF\lib\' + $flat)) -Destination (Join-Path $libDir $flat) -Force
        Remove-Item -LiteralPath (Join-Path $libDir 'BOOT-INF') -Recurse -Force -ErrorAction SilentlyContinue
        $extracted += (Join-Path $libDir $flat)
    } finally {
        Pop-Location
    }
}
$cpJars = ($extracted -join ';')
Write-Host "[harness] jackson: $cpJars"

# ---------------------------------------------------------------- 编译
$srcFiles = Get-ChildItem -LiteralPath (Join-Path $PerfDir 'src') -Recurse -Filter '*.java' -File
Write-Host "[harness] javac $($srcFiles.Count) 个源文件"
& $javacExe -encoding UTF-8 -Xlint:none -d $outClasses -cp $cpJars $srcFiles.FullName
if ($LASTEXITCODE -ne 0) { throw "javac 失败（exit=$LASTEXITCODE）" }
Write-Host "[harness] 编译完成：$outClasses"

if ($CompileOnly) { return }

# ---------------------------------------------------------------- 运行
if ([string]::IsNullOrEmpty($Label)) { $Label = "$Mode-$Concurrency" }
$runCp = $outClasses + ';' + $cpJars
$harnessArgs = @(
    '-Xms256m', '-Xmx1g',
    '-cp', $runCp,
    'com.buildcloud.perf.PerfSubmitHarness',
    "--base-url=$BaseUrl",
    "--mode=$Mode",
    "--concurrency=$Concurrency",
    "--warmup-seconds=$WarmupSeconds",
    "--measure-seconds=$MeasureSeconds",
    "--project-id=$ProjectId",
    "--material-id=$MaterialId",
    "--applicant-user-id=$ApplicantUserId",
    "--tenant-id=$TenantId",
    "--label=$Label"
)
if (-not [string]::IsNullOrEmpty($Token)) { $harnessArgs += "--token=$Token" }
if ($PerTx) { $harnessArgs += '--per-tx=true' }
if ($DiagOnly) { $harnessArgs += '--diag-only=true' }
if ($SkipPrepare) { $harnessArgs += '--skip-prepare=true' }
if (-not [string]::IsNullOrEmpty($LoginUsername)) {
    # 不传 -Token 时由 harness 自己登录：基座 access token 约 30 分钟过期，
    # 一轮对照压测（造数 + 多档 + 预热）必然跨过，长跑必须每档重取一次。
    $harnessArgs += "--login-username=$LoginUsername"
    $harnessArgs += "--login-password=$LoginPassword"
}
if (-not [string]::IsNullOrEmpty($Out)) {
    $outFull = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $outFull) | Out-Null
    $harnessArgs += "--out=$outFull"
}

Write-Host "[harness] 启动：mode=$Mode concurrency=$Concurrency warmup=${WarmupSeconds}s measure=${MeasureSeconds}s"
& $javaExe @harnessArgs 2>&1
if ($LASTEXITCODE -ne 0) { throw "harness 运行失败（exit=$LASTEXITCODE）" }
