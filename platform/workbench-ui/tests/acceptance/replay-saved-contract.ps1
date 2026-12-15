param(
  [Parameter(Mandatory)][string]$Connections,
  [Parameter(Mandatory)][string]$Nginx,
  [string]$Node = (Get-Command node).Source,
  [ValidateSet('SavedContract','NodeSample')][string]$Scenario = 'SavedContract',
  [string]$Reactor,
  [string]$Packages
)
$ErrorActionPreference = 'Stop'
$platform = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$report = Join-Path $platform 'build-verification/target/failsafe-reports/TEST-io.gewu.platform.verification.StrictAsyncApplicationsIT.xml'
$suite = [xml](Get-Content -Encoding utf8 -Raw -LiteralPath $report)
$classpath = ($suite.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$engine = ($classpath -split [IO.Path]::PathSeparator | Where-Object { $_ -match 'junit-platform-engine-[\d.]+\.jar$' } | Select-Object -First 1)
$launcher = $engine.Replace('junit-platform-engine','junit-platform-launcher')
if (!(Test-Path -LiteralPath $launcher)) {throw "JUnit Platform Launcher missing: $launcher"}
$classpath += [IO.Path]::PathSeparator + $launcher
if ($Reactor) {
  $platform = (Resolve-Path -LiteralPath $Reactor).Path
  $modules = @('build-verification/target/test-classes','execution-plan/target/classes','contracts/target/classes','operator-sdk/target/classes','contract-json/target/classes')
  $classpath = (($modules | ForEach-Object {Join-Path $platform $_}) -join [IO.Path]::PathSeparator) + [IO.Path]::PathSeparator + $classpath
}
$run = Join-Path $platform ('target/wp15-contract-browser-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $run | Out-Null
$source = Join-Path $run 'Replay.java'
@'
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
public class Replay {
  public static void main(String[] args) {
    var request = LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectMethod(
      "io.gewu.platform.verification."+args[0],args[1])).build();
    var listener = new SummaryGeneratingListener();
    LauncherFactory.create().execute(request,listener);
    var summary = listener.getSummary();
    var out = new java.io.PrintWriter(System.out,true);
    summary.printTo(out);
    summary.printFailuresTo(out);
    if (summary.getTestsSucceededCount() != 1 || summary.getTestsFailedCount() != 0) System.exit(1);
  }
}
'@ | Set-Content -Encoding utf8 -LiteralPath $source
$jars = @('package-service','workbench-service','control-service','worker-service') | ForEach-Object {
  Join-Path $platform "$_/target/$_-0.1.0-SNAPSHOT.jar"
}
$inputs = @($jars) + @(Get-ChildItem -File (Join-Path $platform 'workbench-ui/dist/assets') | ForEach-Object FullName)
$hashes = $inputs | Get-FileHash -Algorithm SHA256
$hashes | Select-Object Path,Hash | ConvertTo-Json | Set-Content -Encoding utf8 (Join-Path $run 'artifacts.json')
Push-Location $platform
try {
  & javac -encoding UTF-8 -cp $classpath -d $run $source
  if ($LASTEXITCODE) {exit $LASTEXITCODE}
  Write-Output "Evidence: $run"
  $log = Join-Path $run 'integration.log'
  $case = if ($Scenario -eq 'NodeSample') {@('NodeSampleApplicationsIT','incompleteSavedRevisionRunsOnlyTheSelectedNodeThroughBoundPorts')} else {@('StrictAsyncApplicationsIT','installedLookupAllowsControlledStepsAndVerifiesItsConfigurationPage')}
  $packageOption = @()
  if ($Scenario -eq 'NodeSample') {$packageOption += '-Dwp11.planning-budget-millis=75000'}
  if ($Packages) {$packageOption += "-Dwp14.packages=$Packages"}
  & java '-Dfile.encoding=UTF-8' '-Dwp14.browser=true' "-Dt09.nginx=$Nginx" "-Dt07.node=$Node" "-Dt02.connections=$Connections" '-Dgewu.fixture-service-startup-seconds=120' @packageOption -cp ($run+[IO.Path]::PathSeparator+$classpath) Replay @case *> $log
  $code = $LASTEXITCODE
  if (Compare-Object $hashes ($inputs | Get-FileHash -Algorithm SHA256) -Property Path,Hash) {throw '制品摘要在复测期间发生变化。'}
  Get-Content -Encoding utf8 -Tail 30 -LiteralPath $log
  exit $code
} finally {
  Pop-Location
}
