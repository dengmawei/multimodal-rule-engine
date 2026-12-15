param(
  [Parameter(Mandatory)] [ValidateSet('Start','Stop')] [string] $Action,
  [Parameter(Mandatory)] [string] $FixtureRoot,
  [Parameter(Mandatory)] [string] $ArtifactProof
)

$ErrorActionPreference = 'Stop'
# 演练只能使用管理员显式指定的仓库外专用父目录，禁止从输入路径推导授权。
if ([string]::IsNullOrWhiteSpace($env:GEWU_IT_RECOVERY_ROOT) -or
    $env:GEWU_IT_RECOVERY_ROOT -notmatch '^[a-zA-Z]:[\\/]' -or
    -not (Test-Path -LiteralPath $env:GEWU_IT_RECOVERY_ROOT -PathType Container)) {
  throw '请设置 GEWU_IT_RECOVERY_ROOT 为已授权的本机演练目录'
}
$parent = (Resolve-Path -LiteralPath $env:GEWU_IT_RECOVERY_ROOT).Path
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
if ($parent -eq [IO.Path]::GetPathRoot($parent) -or $parent -ieq $project -or
    $parent.StartsWith($project + '\', [StringComparison]::OrdinalIgnoreCase)) {
  throw '演练目录不能是磁盘根目录或项目内目录'
}
$root = [IO.Path]::GetFullPath($FixtureRoot)
if ((Split-Path $root -Parent) -ine $parent -or (Split-Path $root -Leaf) -notmatch '^wp17-minio-restore-[a-f0-9]{32}$') {
  throw '只允许本轮专用 MinIO 演练目录'
}
$proof = Get-Content -LiteralPath $ArtifactProof -Raw | ConvertFrom-Json
$binary = (Resolve-Path -LiteralPath $proof.artifact).Path
$build = Split-Path $binary -Parent
if ((Split-Path $build -Parent) -ine $parent -or (Split-Path $build -Leaf) -notmatch '^wp17-minio-build-[a-f0-9-]{36}$' -or
    (Split-Path $binary -Leaf) -ine 'minio.exe' -or
    (Get-FileHash -LiteralPath $binary -Algorithm SHA256).Hash -cne $proof.sha256) {
  throw '本机 MinIO 制品位置或摘要不符合验证记录'
}
$state = Join-Path $root 'object-fixture.json'
$volume = Join-Path $root 'volume'

function Stop-OwnedMinio($record) {
  $process = Get-CimInstance Win32_Process -Filter "ProcessId=$([int]$record.processId)"
  # PowerShell 可能把 JSON 时间读成 DateTime。按 UTC 时间值比较，避免区域格式影响进程归属判断。
  $startedAt = ([datetime]$record.startedAt).ToUniversalTime()
  if ($process -and $process.ExecutablePath -ieq $binary -and
      $process.CreationDate.ToUniversalTime().Ticks -eq $startedAt.Ticks -and
      $process.CommandLine.Contains($volume)) {
    $owned = Get-Process -Id $record.processId -ErrorAction Stop
    Stop-Process -InputObject $owned -ErrorAction Stop
    if (!$owned.WaitForExit(10000)) { throw '演练 MinIO 仍在运行' }
  } elseif ($process) {
    throw 'MinIO 进程与演练记录不一致'
  }
}

if ($Action -eq 'Stop') {
  if ((Get-Item -LiteralPath $root).Attributes -band [IO.FileAttributes]::ReparsePoint) {
    throw '演练根目录包含链接'
  }
  Stop-OwnedMinio (Get-Content -LiteralPath $state -Raw | ConvertFrom-Json)
  return
}

if (Test-Path -LiteralPath $root) { throw '恢复演练必须使用新的空卷' }
$null = New-Item -Path $root -ItemType Directory
$null = New-Item -Path $volume -ItemType Directory
$api = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$console = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
try {
  $api.Start()
  $console.Start()
  $port = ([Net.IPEndPoint]$api.LocalEndpoint).Port
  $consolePort = ([Net.IPEndPoint]$console.LocalEndpoint).Port
} finally {
  $api.Stop()
  $console.Stop()
}

$accessKey = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(16))
$secretKey = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
$endpoint = "http://127.0.0.1:$port"
$prefix = "wp17-restore-$([guid]::NewGuid().ToString('N'))/"
$process = Start-Process -FilePath $binary -ArgumentList @(
  'server', ('"{0}"' -f $volume), '--address', "127.0.0.1:$port", '--console-address', "127.0.0.1:$consolePort"
) -Environment @{
  MINIO_ROOT_USER = $accessKey
  MINIO_ROOT_PASSWORD = $secretKey
  MINIO_UPDATE = 'off'
  MINIO_BROWSER = 'off'
} -WindowStyle Hidden -PassThru -WorkingDirectory $root `
  -RedirectStandardOutput (Join-Path $root 'server.out') -RedirectStandardError (Join-Path $root 'server.err')
$ownProcess = Get-CimInstance Win32_Process -Filter "ProcessId=$($process.Id)"
if (!$ownProcess) { throw '本机 MinIO 启动后已退出，详情见演练目录' }
$record = [ordered]@{
  processId = $process.Id
  startedAt = $ownProcess.CreationDate.ToUniversalTime().ToString('o')
  endpoint = $endpoint
  prefix = $prefix
  artifactSha256 = $proof.sha256
}
$record | ConvertTo-Json | Set-Content -LiteralPath $state -Encoding utf8

try {
  $deadline = [DateTime]::UtcNow.AddSeconds(45)
  do {
    $process.Refresh()
    if ($process.HasExited) { throw '本机 MinIO 进程提前退出，详情见演练目录' }
    try {
      $status = (Invoke-WebRequest -Uri "$endpoint/minio/health/ready" -TimeoutSec 2).StatusCode
    } catch {
      $status = 0
      Start-Sleep -Milliseconds 350
    }
  } until ($status -eq 200 -or [DateTime]::UtcNow -ge $deadline)
  if ($status -ne 200) { throw '本机 MinIO 就绪超时' }
  $listener = Get-NetTCPConnection -State Listen -LocalAddress '127.0.0.1' -LocalPort $port
  if ($listener.OwningProcess -ne $process.Id) { throw 'MinIO 就绪响应来自其他进程' }

  # 两项凭据仅存于仓库外的演练连接文件。正式恢复动作从该文件取得配置。
  @(
    "s3.endpoint=$endpoint"
    "s3.access-key=$accessKey"
    "s3.secret-key=$secretKey"
    's3.bucket=gewu-it-packages'
    "s3.prefix=$prefix"
  ) | Set-Content -LiteralPath (Join-Path $root 'restored-s3.properties') -Encoding utf8
  $record | ConvertTo-Json
} catch {
  Stop-OwnedMinio $record
  throw
}
