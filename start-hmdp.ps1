<#
  城觅(hm-dianping) 一键启动：MySQL + Redis + Nginx + 后端
  用法：
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1            # 用已编译的 class 启动
    powershell -ExecutionPolicy Bypass -File .\start-hmdp.ps1 -Rebuild   # 先重新编译再启动
  备注：本机只有 JDK 25，IDEA/Maven 的 Lombok 注解处理在 JDK 25 下不可用，
        因此这里用 javac + 离线 classpath 编译（已验证可用）。
        依赖清单保存在 target\run-classpath.txt，新增依赖后需重新生成。
#>
param(
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"
$Proj    = Split-Path -Parent $MyInvocation.MyCommand.Definition
$Nginx   = "D:\BaiduNetdiskDownload\nginx-1.18.0"
$JdkHome = "C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot"
$Javac   = Join-Path $JdkHome "bin\javac.exe"
$Java    = Join-Path $JdkHome "bin\java.exe"
$Lombok  = Join-Path $env:USERPROFILE ".m2\repository\org\projectlombok\lombok\1.18.46\lombok-1.18.46.jar"
$CpFile  = Join-Path $Proj "target\run-classpath.txt"
$Log     = Join-Path $Proj "target\run.log"
$ErrLog  = Join-Path $Proj "target\run.err.log"

function Get-ListenerPid([int]$Port) {
    # 用 netstat 解析，避免 Get-NetTCPConnection 在部分环境下漏报
    $row = netstat -ano | Select-String ":$Port\s" | Select-String "LISTENING" | Select-Object -First 1
    if (-not $row) { return 0 }
    $parts = ($row.Line.Trim() -split '\s+')
    return [int]$parts[$parts.Count - 1]
}
function Test-Listening([int]$Port) {
    return (Get-ListenerPid $Port) -gt 0
}

Write-Host "== 1/5 检查 MySQL / Redis 服务 ==" -ForegroundColor Cyan
foreach ($svc in @("MySQL80", "Redis")) {
    $s = Get-Service $svc -ErrorAction SilentlyContinue
    if (-not $s) { Write-Warning "未找到服务 $svc"; continue }
    if ($s.Status -ne "Running") {
        Write-Host "   启动服务 $svc ..."
        Start-Service $svc
    }
    Write-Host "   $svc = $((Get-Service $svc).Status)"
}

Write-Host "== 2/5 检查 Nginx(8080) ==" -ForegroundColor Cyan
if (Test-Listening 8080) {
    & (Join-Path $Nginx "nginx.exe") -p "$Nginx\" -c "conf\nginx.conf" -s reload 2>&1 | Out-Null
    Write-Host "   Nginx 已在运行，已重载配置"
} else {
    Start-Process -FilePath (Join-Path $Nginx "nginx.exe") -WorkingDirectory $Nginx -WindowStyle Hidden
    Start-Sleep -Seconds 2
    Write-Host "   Nginx 已启动 (http://localhost:8080)"
}

Write-Host "== 3/5 编译后端 ==" -ForegroundColor Cyan
$MainClass = Join-Path $Proj "target\classes\com\hmdp\HmDianPingApplication.class"
if ($Rebuild -or -not (Test-Path $MainClass)) {
    if (-not (Test-Path $CpFile)) { throw "缺少依赖清单 $CpFile，请先手动生成一次" }
    if (-not (Test-Path $Lombok)) { throw "缺少 Lombok jar：$Lombok" }
    $deps = (Get-Content $CpFile -Raw).Trim()
    $srcList = Join-Path $Proj "target\sources.txt"
    Get-ChildItem (Join-Path $Proj "src\main\java") -Recurse -Filter *.java |
        ForEach-Object { '"' + $_.FullName + '"' } |
        Set-Content -Path $srcList -Encoding ascii
    Write-Host "   编译源码中 ..."
    & $Javac -proc:full -processorpath "$Lombok" -cp "$deps" -source 1.8 -target 1.8 -encoding UTF-8 -nowarn -d (Join-Path $Proj "target\classes") "@$srcList" 2>&1 |
        Where-Object { $_ -notmatch "Unsafe|bootstrap class path|source value 1.8|target value 1.8|deprecat" } |
        ForEach-Object { Write-Host "   $_" }
    if ($LASTEXITCODE -ne 0) { throw "编译失败（exit=$LASTEXITCODE）" }
    Write-Host "   编译完成"
} else {
    Write-Host "   已有编译产物，跳过（需要重编请加 -Rebuild）"
}

Write-Host "== 4/5 关闭占用 8081 的旧后端进程 ==" -ForegroundColor Cyan
$oldPid = Get-ListenerPid 8081
if ($oldPid -gt 0) {
    $p = Get-Process -Id $oldPid -ErrorAction SilentlyContinue
    if ($p -and $p.ProcessName -eq "java") {
        Write-Host "   结束旧后端进程 PID=$oldPid（避免继续跑旧代码）"
        Stop-Process -Id $oldPid -Force
        Start-Sleep -Seconds 2
    } else {
        Write-Warning "8081 被非 java 进程占用（PID=$oldPid），请自行确认"
    }
}

Write-Host "== 5/5 启动后端 ==" -ForegroundColor Cyan
$deps = (Get-Content $CpFile -Raw).Trim()
$runCp = "$(Join-Path $Proj 'target\classes');$(Join-Path $Proj 'src\main\resources');$deps"
$javaArgs = @(
    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
    "--add-opens", "java.base/java.util=ALL-UNNAMED",
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
    "--add-opens", "java.base/java.io=ALL-UNNAMED",
    "-Dfile.encoding=UTF-8",
    "-cp", $runCp,
    "com.hmdp.HmDianPingApplication"
)
Start-Process -FilePath $Java -ArgumentList $javaArgs -WorkingDirectory $Proj -WindowStyle Hidden -RedirectStandardOutput $Log -RedirectStandardError $ErrLog

$ok = $false
for ($i = 0; $i -lt 60; $i++) {
    Start-Sleep -Seconds 1
    if (Test-Listening 8081) { $ok = $true; break }
    if (-not (Get-Process -Name java -ErrorAction SilentlyContinue)) { break }
}
if (-not $ok) {
    Write-Host "后端未能在 60 秒内启动，日志尾部：" -ForegroundColor Red
    Get-Content $Log -Tail 20 -ErrorAction SilentlyContinue
    Get-Content $ErrLog -Tail 20 -ErrorAction SilentlyContinue
    exit 1
}
Write-Host "   后端已启动 (127.0.0.1:8081)" -ForegroundColor Green

Write-Host ""
Write-Host "===== 环境就绪 =====" -ForegroundColor Green
Write-Host "  前端页面： http://localhost:8080/login.html"
Write-Host "  后端日志： $Log"
Write-Host "  提示：若页面样式/脚本异常，浏览器按 Ctrl+F5 强制刷新一次"