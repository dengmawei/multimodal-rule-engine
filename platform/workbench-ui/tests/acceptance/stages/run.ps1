param([Parameter(Mandatory)][string]$Nginx,[Parameter(Mandatory)][string]$OutputDir)
$ErrorActionPreference='Stop'
# Reuse the tested control classpath and the same candidate's package service.
$test='../control-service/target/surefire-reports/TEST-io.gewu.platform.control.api.StageObservationControllerTest.xml'
$report=[xml](Get-Content -Raw -Encoding UTF8 $test)
$cp=($report.testsuite.properties.property | Where-Object name -eq 'java.class.path').value
$root=Join-Path $env:TEMP ("gewu-stage-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $root | Out-Null
$cp=("$root;../package-service/target/classes;$cp").Replace('\','/')
$arg=Join-Path $root 'classpath.args'
[IO.File]::WriteAllText($arg,('-cp "' + $cp + '"'),[Text.UTF8Encoding]::new($false))
javac --release 17 -parameters -encoding UTF-8 "@$arg" -d $root tests/acceptance/stages/StageHost.java
if ($LASTEXITCODE) {exit $LASTEXITCODE}
node tests/acceptance/stages/proxy.mjs $Nginx $OutputDir $root
exit $LASTEXITCODE
