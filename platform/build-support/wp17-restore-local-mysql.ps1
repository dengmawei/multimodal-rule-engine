param(
  [Parameter(Mandatory)] [string] $MySqlBin,
  [Parameter(Mandatory)] [string] $SourceFacts,
  [Parameter(Mandatory)] [string] $TargetFacts,
  [Parameter(Mandatory)] [string] $PrivateBackupDirectory,
  [Parameter(Mandatory)] [string] $EvidenceFile
)

$ErrorActionPreference = 'Stop'
$source = Get-Content -Raw -LiteralPath $SourceFacts | ConvertFrom-Json
$target = Get-Content -Raw -LiteralPath $TargetFacts | ConvertFrom-Json
$database = 'gewu_it'
$MySqlBin = (Resolve-Path -LiteralPath $MySqlBin).Path
$mysql = Join-Path $MySqlBin 'mysql.exe'
$dump = Join-Path $MySqlBin 'mysqldump.exe'

function Get-PrivateClient($fixture) {
  $path = Join-Path $fixture.privateDirectory 'client.cnf'
  $content = Get-Content -Raw -LiteralPath $path
  if ($fixture.schema -cne $database -or
      $content -notmatch '(?m)^host=127\.0\.0\.1\s*$' -or
      $content -notmatch "(?m)^port=$($fixture.port)\s*$") {
    throw '恢复演练只可访问明确绑定到回环的隔离实例'
  }
  $listener = Get-NetTCPConnection -State Listen -LocalAddress '127.0.0.1' -LocalPort $fixture.port
  if ($listener.OwningProcess -ne $fixture.pid -or
      (Get-Process -Id $fixture.pid).Path -ine (Join-Path $MySqlBin 'mysqld.exe')) {
    throw '回环端口的当前进程与本次隔离演练不符'
  }
  return "--defaults-extra-file=$path"
}

function Read-Only($client, [string] $query) {
  $lines = & $mysql $client --batch --skip-column-names --default-character-set=utf8mb4 $database -e $query
  if ($LASTEXITCODE -ne 0) { throw '隔离演练的证据读取失败' }
  return $lines
}

if ($source.port -eq $target.port -or $source.privateDirectory -eq $target.privateDirectory) {
  throw '源与恢复目标必须为不同的实例和数据目录'
}
$sourceClient = Get-PrivateClient $source
$targetClient = Get-PrivateClient $target
if ((Read-Only $targetClient 'SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()') -ne '0') {
  throw '恢复目标库已经包含数据表'
}

if (-not (Test-Path -LiteralPath $PrivateBackupDirectory)) {
  throw '请提供本次演练专用的仓库外备份目录'
}
$privateRoot = (Resolve-Path -LiteralPath $PrivateBackupDirectory).Path
$workspace = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
if ($privateRoot.Equals($workspace, [StringComparison]::OrdinalIgnoreCase) -or
    $privateRoot.StartsWith($workspace + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
  throw '原始备份不能保存到工作区'
}
$backup = Join-Path $privateRoot ('platform-' + [Guid]::NewGuid() + '.sql')
if ($backup -notmatch '^[A-Za-z]:[\\/][A-Za-z0-9_.\\/-]+\.sql$') {
  throw '备份路径须是受控的 ASCII 路径，以便 MySQL 客户端按原文件读取'
}

# 快照前调用方须确认源应用已冻结。dump 只读源实例，恢复写入已确认空白的另一实例。
$started = Get-Date
$dumpArgs = @($sourceClient, '--single-transaction', '--skip-lock-tables', '--skip-add-drop-table', '--no-tablespaces',
  '--set-gtid-purged=OFF', '--column-statistics=0', '--hex-blob', '--default-character-set=utf8mb4',
  "--result-file=$backup", $database)
& $dump @dumpArgs
if ($LASTEXITCODE -ne 0) { throw '隔离 MySQL 一致快照失败' }
$snapshotReady = Get-Date
& $mysql $targetClient --batch --default-character-set=utf8mb4 $database -e ("SOURCE " + $backup.Replace('\','/'))
if ($LASTEXITCODE -ne 0) { throw '快照写入空白的恢复实例失败' }
$restoreReady = Get-Date

$tables = @('operator_package_catalog', 'package_run_reference', 'rule_graph_snapshot', 'task_run_start',
  'task_run_package_reference', 'task_run_gate', 'task_unit_assignment', 'task_time_input_material',
  'task_time_execution_frame', 'task_time_delivery_effect', 'task_kafka_source_checkpoint')
$counts = [ordered]@{}
foreach ($table in $tables) {
  $before = Read-Only $sourceClient "SELECT COUNT(*) FROM $table"
  $after = Read-Only $targetClient "SELECT COUNT(*) FROM $table"
  if ($before -ne $after) { throw "恢复前后记录数量不同 $table" }
  $counts[$table] = [int64] $after
}

$runQuery = 'SELECT operation_id, run_scope, run_spec_fingerprint, phase FROM task_run_start ORDER BY operation_id'
$checkpoints = 'SELECT operation_id, source_id, next_offset, admitted FROM task_kafka_source_checkpoint ORDER BY operation_id, source_id'
$frames = 'SELECT operation_id, stage_id, unit_id, state_seq, frame_digest FROM task_time_execution_frame ORDER BY operation_id, stage_id, unit_id, state_seq'
$effects = 'SELECT operation_id, effect_id, payload_digest, state, receipt_id FROM task_time_delivery_effect ORDER BY operation_id, effect_id'
foreach ($query in @($runQuery, $checkpoints, $frames, $effects)) {
  $original = @(Read-Only $sourceClient $query)
  $restored = @(Read-Only $targetClient $query)
  if (($original -join "`n") -cne ($restored -join "`n")) {
    throw '恢复实例中的控制身份、Kafka 位点、状态帧或待交付效果与原值不同'
  }
}

[ordered]@{
  snapshotTimeMillis = [long] ($snapshotReady - $started).TotalMilliseconds
  restoreTimeMillis = [long] ($restoreReady - $snapshotReady).TotalMilliseconds
  digest = (Get-FileHash -LiteralPath $backup -Algorithm SHA256).Hash
  sourcePort = [int] $source.port
  targetPort = [int] $target.port
  verifiedRowCounts = $counts
  controlIdentityAndKafkaCheckpointsMatch = $true
  frameAndDeliveryEvidenceMatch = $true
} | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $EvidenceFile -Encoding utf8
