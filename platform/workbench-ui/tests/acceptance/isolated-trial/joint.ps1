param(
  [Parameter(Mandatory=$true)][string]$Lab,
  [Parameter(Mandatory=$true)][string]$Nginx
)
$ErrorActionPreference='Stop'
$labRoot=(Resolve-Path -LiteralPath $Lab).Path
$env:TRIAL_UI=(Resolve-Path "$PSScriptRoot/../../..").Path
$env:TRIAL_LAB=$labRoot
$env:TRIAL_NGINX=(Resolve-Path -LiteralPath $Nginx).Path
$env:GEWU_JOURNAL_KAFKA_LIBS="$labRoot/libs"
$utf8=New-Object System.Text.UTF8Encoding($false)
# 在当前候选的临时归档上装配，不在服务模块加入 UI 测试或修改原联验断言。
if (Test-Path "$labRoot/.git") {throw 'Use a private archive directory'}
$tests="$labRoot/platform/workbench-service/src/test/java/io/gewu/platform"
$worker="$tests/worker/commit"
$original=[IO.File]::ReadAllText("$worker/TrialJournalIT.java")
if(!$original.Contains('TrialReplayIT.exercise(root);')){throw 'Expected original journal probe'}
$probe=$original.Replace('TrialJournalIT','BrowserJournalIT').Replace('TrialReplayIT','BrowserTrial')
$probe=$probe.Replace('assertEquals(before, capture(journal, delivery, a, b));',
  'assertEquals(before, capture(journal, delivery, a, b));
        Files.writeString(Path.of("target/browser-after.json"),capture(journal, delivery, a, b));')
$probe=$probe.Replace('target/trial-journal.json','target/browser-journal.json')
[IO.File]::WriteAllText("$worker/BrowserJournalIT.java",$probe,$utf8)
Copy-Item -LiteralPath "$PSScriptRoot/BrowserTrial.java" -Destination "$tests/workbench/preview/trial/BrowserTrial.java"

Push-Location "$labRoot/platform"
try {
  $artifacts=@{
    'window-aggregation/window-statistics'='8d74d42ff3a7e6dd03e865bf19fb45dfddc34574b164de87880e92aaa2cfbe6c'
    'window-aggregation/same-window'='318d9a873108ef08a4d326b44090852996655e0bd38a2d6e8c01d20856244e01'
    'condition-routing/named-condition'='d4d70c753b9fbe597a5ec6efaa1745fc7b2e3334eb5607d9b84114ab7bc00d75'
    'sustained-alarm/sustained-alarm'='736ca4ef64ba0e7ad5ff1a89d056995f29f51ace1bdb23e2f69b1834b1f4a4c2'
  }
  foreach($key in $artifacts.Keys){
    $zip='operator-examples/'+$key.Replace('/','/target/packages/')+'-1.0.0.zip'
    if((Get-FileHash -LiteralPath $zip).Hash -ne $artifacts[$key]){throw "Archive mismatch $key"}
  }
  mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dsampling.trial.joint' '-Dtest=BrowserJournalIT' '-Dsurefire.failIfNoSpecifiedTests=false'
  if($LASTEXITCODE -ne 0){throw 'Browser journal verification failed'}
  $target='workbench-service/target'
  $journal=Get-Content "$target/browser-journal.json" -Raw -Encoding UTF8 | ConvertFrom-Json
  $journal | Add-Member -MemberType NoteProperty -Name after -Value (Get-Content "$target/browser-after.json" -Raw -Encoding UTF8 | ConvertFrom-Json)
  [IO.File]::WriteAllText("$labRoot/journal.json",($journal | ConvertTo-Json -Depth 64),$utf8)
} finally {
  Pop-Location
}
