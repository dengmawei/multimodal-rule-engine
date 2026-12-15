param(
  [Parameter(Mandatory)][string]$PlatformSnapshot,
  [Parameter(Mandatory)][string]$ConnectionFile,
  [string]$TestClasspath
)
$ErrorActionPreference = 'Stop'
$platform = (Resolve-Path (Join-Path $PSScriptRoot '../../../../..')).Path
$snapshot = (Resolve-Path -LiteralPath $PlatformSnapshot).Path
$connections = (Resolve-Path -LiteralPath $ConnectionFile).Path
$driver = Join-Path ([IO.Path]::GetTempPath()) ('gewu-control-restart-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $driver | Out-Null

# 复用已构建的联验基础设施。新 JVM 使用固定源码和本次私有类目录。
if (-not $TestClasspath) {
  $reports = Join-Path $platform 'build-verification/target/failsafe-reports'
  $report = Get-ChildItem -LiteralPath $reports -Filter 'TEST-*PeriodApplicationsIT*.xml' |
      Sort-Object LastWriteTime -Descending | Select-Object -First 1
  if (-not $report) { throw '请提供含 build-verification 测试类与全部依赖的 -TestClasspath。' }
  [xml]$result = Get-Content -LiteralPath $report.FullName -Raw
  $dependencyPath = ($result.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
  $TestClasspath = (Join-Path $platform 'build-verification/target/test-classes') + [IO.Path]::PathSeparator + $dependencyPath
}
& javac -encoding UTF-8 -cp $TestClasspath -d $driver (Join-Path $PSScriptRoot 'RestartControlCheck.java')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Push-Location -LiteralPath $snapshot
try {
  & java '-Dfile.encoding=UTF-8' "-Dt02.connections=$connections" '-Dgewu.fixture-service-startup-seconds=120' '-Dwp11.planning-budget-millis=120000' -cp ($driver + [IO.Path]::PathSeparator + $TestClasspath) io.gewu.platform.verification.RestartControlCheck
  $resultCode=$LASTEXITCODE
} finally { Pop-Location }
exit $resultCode
