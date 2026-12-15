[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$ConnectionFile,
  [Parameter(Mandatory)][string]$Nginx,
  [Parameter(Mandatory)][string]$Node,
  [string]$Maven = 'mvn.cmd',
  [string]$ServiceArtifacts,
  [ValidateSet('templates','strict','node','all')][string]$Suite = 'all'
)
$ErrorActionPreference = 'Stop'
$platform = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$fixtures = Join-Path $platform 'operator-examples'
$classes = @()
if ($Suite -in 'all','templates') {
  $classes += 'PeriodApplicationsIT#installedStageExchangeTemperatureAlarm+installedGridAlignmentSealsAllMembersBeforeBoundedCompletion+installedGridCancellationSettlesBothEndMarkers+installedMeterShiftCompletesViaBoundedStageExchange+installedModeDurationCompletesViaBoundedStageExchange'
}
if ($Suite -in 'all','strict') {
  $classes += 'StrictAsyncApplicationsIT#isolatedDebugLookupUsesFrozenClockAndChromeCancelsInFlightWithoutExternalRead'
}
if ($Suite -in 'all','node') { $classes += 'NodeSampleApplicationsIT' }

# 仅在指定的非生产库、对象存储前缀与本机临时端口执行。每个业务图使用真实算子包。
$arguments = @('-B','-ntp','-f', (Join-Path $platform 'pom.xml'), 'verify',
  "-Dit.test=$($classes -join ',')", '-Dfailsafe.failIfNoSpecifiedTests=false',
  "-Dt02.connections=$((Resolve-Path -LiteralPath $ConnectionFile).Path)",
  "-Dt09.nginx=$((Resolve-Path -LiteralPath $Nginx).Path)",
  "-Dt07.node=$((Resolve-Path -LiteralPath $Node).Path)", "-Dt04.ui-root=$platform/workbench-ui",
  '-Dgewu.fixture-service-startup-seconds=100', '-Dt05.fixture-reconcile-admission=true',
  '-Dwp15.templates=true','-Dwp10.alarm=true','-Dwp11.grid=true','-Dwp12.meter=true','-Dwp13.mode=true',
  '-Dwp11.planning-budget-millis=75000', '-Dwp14.browser=true',
  "-Dwp10.operator-dir=$fixtures/group-temperature-alarm/target/wp10-dev/verified/packages",
  "-Dwp11.operator-dir=$fixtures/grid-alignment/target/packages", "-Dwp12.operator-dir=$fixtures/meter-shift/target/packages",
  "-Dwp13.operator-dir=$fixtures/mode-duration/target/packages", "-Dwp14.packages=$platform/target/wp14-release-20261208/operators")
if ($ServiceArtifacts) { $arguments += "-Dverification.service-artifacts=$((Resolve-Path -LiteralPath $ServiceArtifacts).Path)" }
& $Maven @arguments
exit $LASTEXITCODE
