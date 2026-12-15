param(
  [Parameter(Mandatory)] [ValidateSet('Start','Restore','Stop')] [string] $Action,
  [Parameter(Mandatory)] [string] $FixtureRoot,
  [Parameter(Mandatory)] [string] $KafkaHome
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
if ((Split-Path $root -Parent) -ine $parent -or (Split-Path $root -Leaf) -notmatch '^wp17-kafka-restore-[a-f0-9-]{36}$') {
  throw '只允许本轮专用 Kafka 演练目录'
}
$homePath = (Resolve-Path -LiteralPath $KafkaHome).Path
if (-not (Test-Path -LiteralPath (Join-Path $homePath 'libs/kafka_2.13-4.1.2.jar') -PathType Leaf)) {
  throw '需要已取得的 Kafka 4.1.2 演练制品'
}
$java = (Get-Command java.exe).Source
$classpath = Join-Path $homePath 'libs/*'
$statePath = Join-Path $root 'fixture.json'

function Write-State($record) {
  $record | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $statePath -Encoding utf8
}

function Start-OwnedBroker($record, [string] $label, [string] $volume) {
  $config = Join-Path $root "$label.properties"
  @"
process.roles=broker,controller
node.id=1
controller.quorum.bootstrap.servers=127.0.0.1:$($record.controllerPort)
listeners=PLAINTEXT://127.0.0.1:$($record.port),CONTROLLER://127.0.0.1:$($record.controllerPort)
advertised.listeners=PLAINTEXT://127.0.0.1:$($record.port)
controller.listener.names=CONTROLLER
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
inter.broker.listener.name=PLAINTEXT
log.dirs=$($volume.Replace('\','/'))
num.partitions=1
offsets.topic.replication.factor=1
offsets.topic.num.partitions=3
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
group.initial.rebalance.delay.ms=0
auto.create.topics.enable=false
delete.topic.enable=false
"@ | Set-Content -LiteralPath $config -Encoding ascii
  if ($label -eq 'source') {
    & $java -Xmx192m -cp $classpath kafka.tools.StorageTool format --standalone -t $record.clusterId -c $config *> (Join-Path $root 'format.log')
    if ($LASTEXITCODE -ne 0) { throw 'Kafka 初始化失败，见演练日志' }
  }

  $process = Start-Process -FilePath $java -ArgumentList "-Xms128m -Xmx384m -cp `"$classpath`" kafka.Kafka `"$config`"" `
    -WorkingDirectory $root -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput (Join-Path $root "$label.log") -RedirectStandardError (Join-Path $root "$label-error.log")
  $record.processId = $process.Id
  $record.started = $process.StartTime.ToFileTimeUtc().ToString()
  $record.label = $label
  Write-State $record
  $deadline = [DateTime]::UtcNow.AddSeconds(45)
  do {
    if ($process.HasExited) { throw 'Kafka 在启动完成前退出' }
    $listener = Get-NetTCPConnection -State Listen -LocalAddress '127.0.0.1' -LocalPort $record.port -ErrorAction SilentlyContinue
    if ($listener.OwningProcess -eq $process.Id) { return }
    Start-Sleep -Milliseconds 500
  } while ([DateTime]::UtcNow -lt $deadline)
  throw 'Kafka 启动等待超时'
}

function Stop-OwnedBroker($record) {
  $process = Get-Process -Id $record.processId -ErrorAction SilentlyContinue
  if ($null -eq $process) { return }
  $command = Get-CimInstance Win32_Process -Filter "ProcessId=$($record.processId)"
  $config = Join-Path $root "$($record.label).properties"
  if ($record.label -notin 'source','restored' -or $process.Path -ine $java -or
      $process.StartTime.ToFileTimeUtc().ToString() -ne $record.started -or
      -not $command.CommandLine.Contains($config, [StringComparison]::OrdinalIgnoreCase)) {
    throw '进程身份和演练所有权不匹配'
  }
  Stop-Process -InputObject $process
  if (-not $process.WaitForExit(12000)) { throw '原 Kafka 进程仍然存活' }
}

function Inventory([string] $volume) {
  if ((Get-Item -LiteralPath $volume).Attributes -band [IO.FileAttributes]::ReparsePoint) {
    throw '演练卷根目录包含链接'
  }
  Get-ChildItem -LiteralPath $volume -Recurse -Force | Sort-Object FullName | ForEach-Object {
    if ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw '演练数据目录包含链接' }
    if (-not $_.PSIsContainer) {
      $name = [IO.Path]::GetRelativePath($volume,$_.FullName)
      "$name $($_.Length) $((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash)"
    }
  }
}

if ($Action -eq 'Start') {
  New-Item -Path $root -ItemType Directory | Out-Null
  $listeners = @(1..2 | ForEach-Object { [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0) })
  try {
    $ports = @($listeners | ForEach-Object { $_.Start(); $_.LocalEndpoint.Port })
  } finally { $listeners | ForEach-Object { $_.Stop() } }
  $cluster = (& $java -Xmx128m -cp $classpath kafka.tools.StorageTool random-uuid | Select-Object -Last 1).Trim()
  if ($LASTEXITCODE -ne 0 -or $cluster -notmatch '^[A-Za-z0-9_-]{22}$') { throw 'Kafka 集群身份生成失败' }
  $record = [pscustomobject]@{ bootstrap="127.0.0.1:$($ports[0])"; port=$ports[0]; controllerPort=$ports[1];
    clusterId=$cluster; processId=0; started=''; label='source' }
  Start-OwnedBroker $record 'source' (Join-Path $root 'source-volume')
  return
}

if ((Get-Item -LiteralPath $root).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw '演练根目录包含链接' }
$record = Get-Content -LiteralPath $statePath -Raw | ConvertFrom-Json
if ($Action -eq 'Stop') { Stop-OwnedBroker $record; return }
if ($record.label -ne 'source') { throw '恢复演练只能从本轮原 broker 开始' }

$start = [DateTime]::UtcNow
$oldProcess = $record.processId
Stop-OwnedBroker $record
if (Get-NetTCPConnection -State Listen -LocalPort @($record.port,$record.controllerPort) -ErrorAction SilentlyContinue) {
  throw '接入或选主端口仍在监听，无法证明故障窗口'
}
$original = Join-Path $root 'source-volume'
$archive = Join-Path $root 'archive-volume'
$restored = Join-Path $root 'restored-volume'
if ((Test-Path -LiteralPath $archive) -or (Test-Path -LiteralPath $restored)) { throw '备份和恢复目的目录必须为新目录' }
$sourceFiles = @(Inventory $original)
Copy-Item -LiteralPath $original -Destination $archive -Recurse -Force
Copy-Item -LiteralPath $archive -Destination $restored -Recurse -Force
if ($sourceFiles.Count -eq 0 -or ($sourceFiles -join "`n") -cne ((Inventory $archive) -join "`n") -or
    ($sourceFiles -join "`n") -cne ((Inventory $restored) -join "`n")) {
  throw '归档或恢复卷的相对路径、长度或摘要变化'
}
$sourceFiles | Set-Content -LiteralPath (Join-Path $root 'archive-sha256.txt') -Encoding utf8
Start-OwnedBroker $record 'restored' $restored
[ordered]@{ oldProcess=$oldProcess; newProcess=$record.processId; originalClusterId=$record.clusterId;
  matchedFiles=$sourceFiles.Count; offlineMillis=[long]([DateTime]::UtcNow-$start).TotalMilliseconds } |
  ConvertTo-Json | Set-Content -LiteralPath (Join-Path $root 'recovery.json') -Encoding utf8
