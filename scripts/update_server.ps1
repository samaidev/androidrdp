# LiteRDP 本机更新服务
# 用法:
#   powershell -ExecutionPolicy Bypass -File scripts\update_server.ps1 [-Port 8090] [-Notes "更新说明"] [-Apk path\to\androidRDP.apk] [-Stop]
# 作用:
#   1. 读取 androidRDP.apk 与 AndroidManifest 里的 versionCode / versionName
#   2. 生成 update.json (versionCode/versionName/url/size/sha256/notes)
#   3. 在指定端口启动一个只共享该 APK 的 HTTP 服务 (默认 8090)
# 电视端 App 启动时会访问 http://<本机IP>:<端口>/update.json, 有新版本就弹窗提示下载安装。
param(
    [int]$Port = 8090,
    [string]$Notes = "",
    [string]$Apk = "",
    [switch]$Stop
)

$ErrorActionPreference = 'Stop'
$projectDir = Split-Path -Parent $PSScriptRoot
$shareDir = Join-Path $env:TEMP 'literdp_update_share'
$pidFile = Join-Path $shareDir 'server.pid'

function Stop-OldServer {
    if (Test-Path -LiteralPath $pidFile) {
        $oldPid = 0
        try { $oldPid = [int](Get-Content -LiteralPath $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1) } catch {}
        if ($oldPid -gt 0) {
            try {
                $p = Get-Process -Id $oldPid -ErrorAction SilentlyContinue
                if ($p -and $p.ProcessName -match 'python') { Stop-Process -Id $oldPid -Force -ErrorAction SilentlyContinue }
            } catch {}
        }
        Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue
    }
}

if ($Stop) {
    Stop-OldServer
    Write-Host "update server stopped."
    exit 0
}

if (-not $Apk) { $Apk = Join-Path $projectDir 'androidRDP.apk' }
if (-not (Test-Path -LiteralPath $Apk)) { throw "APK not found: $Apk" }

# 1. 读取版本号
$manifest = Join-Path $projectDir 'app\AndroidManifest.xml'
$versionCode = 0
$versionName = ''
$xml = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8
if ($xml -match 'android:versionCode="(\d+)"') { $versionCode = [int]$Matches[1] }
if ($xml -match 'android:versionName="([^"]+)"') { $versionName = $Matches[1] }
if ($versionCode -le 0) { throw "cannot read versionCode from $manifest" }

# 2. 生成更新目录
New-Item -ItemType Directory -Path $shareDir -Force | Out-Null
$dstApk = Join-Path $shareDir 'androidRDP.apk'
Copy-Item -LiteralPath $Apk -Destination $dstApk -Force
$fi = Get-Item -LiteralPath $dstApk
$sha = (Get-FileHash -LiteralPath $dstApk -Algorithm SHA256).Hash.ToLowerInvariant()

$meta = [ordered]@{
    versionCode = $versionCode
    versionName = $versionName
    url         = 'androidRDP.apk'
    size        = $fi.Length
    sha256      = $sha
    notes       = $Notes
}
$json = $meta | ConvertTo-Json -Depth 3
[System.IO.File]::WriteAllText((Join-Path $shareDir 'update.json'), $json, (New-Object System.Text.UTF8Encoding($false)))

# 3. 启动 HTTP 服务
Stop-OldServer

# 查找 python
$pyCmd = Get-Command python -ErrorAction SilentlyContinue
$py = if ($pyCmd) { $pyCmd.Source } else { '' }
if (-not $py -or -not (Test-Path -LiteralPath $py)) {
    $cand = Get-ChildItem -Path (Join-Path $env:LOCALAPPDATA 'DoubaoWork\User Data\sandbox_runtime\bases') -Directory -ErrorAction SilentlyContinue |
        ForEach-Object { Join-Path $_.FullName 'python\python.exe' } |
        Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    $py = $cand
}
if (-not $py) { throw "python not found; cannot start update server" }

$proc = Start-Process -FilePath $py -ArgumentList '-m', 'http.server', "$Port", '--bind', '0.0.0.0', '--directory', "`"$shareDir`"" -WindowStyle Hidden -PassThru
Set-Content -LiteralPath $pidFile -Value $proc.Id -Encoding ASCII
Start-Sleep -Seconds 2
if ($proc.HasExited) { throw "update server exited unexpectedly (port $Port in use?)" }

# 4. 打印访问地址
$ips = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -notlike '127.*' -and $_.IPAddress -notlike '169.254.*' } |
    Select-Object -ExpandProperty IPAddress -Unique
Write-Host "update server running (pid $($proc.Id))"
Write-Host "version: $versionName ($versionCode), apk size: $($fi.Length) bytes, sha256: $sha"
foreach ($ip in $ips) { Write-Host "http://${ip}:${Port}/update.json" }
try {
    $r = Invoke-WebRequest -Uri "http://127.0.0.1:${Port}/update.json" -UseBasicParsing -TimeoutSec 5
    Write-Host "self-check: $($r.Content)"
} catch {
    Write-Host "self-check failed: $($_.Exception.Message)"
}