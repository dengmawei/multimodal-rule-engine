param(
  [Parameter(Mandatory=$true)][string]$Lab,
  [Parameter(Mandatory=$true)][string]$Nginx,
  [switch]$Panels
)
$ErrorActionPreference='Stop'
$root=(Resolve-Path -LiteralPath $Lab).Path
if(Test-Path "$root/.git"){throw 'Use a private archive directory'}
$env:TRIAL_UI=(Resolve-Path "$PSScriptRoot/../../..").Path
$env:TRIAL_NGINX=(Resolve-Path -LiteralPath $Nginx).Path
$env:TRIAL_PANELS=if($Panels){'true'}else{'false'}
$env:CANVAS_RUN=(New-Item -ItemType Directory -Path "$root/canvas-$([guid]::NewGuid())").FullName
Write-Host $env:CANVAS_RUN
$path="workbench-service/src/test/java/io/gewu/platform/workbench/preview/trial"
# Expose the existing test helpers only in the disposable archive.
$source=[IO.File]::ReadAllText("$env:TRIAL_UI/../$path/WindowFormTrialIT.java")
$fixture=$source.Replace('private static final class Host','static final class Host').Replace(
  'private static TrialCatalog.Bundle bundle','static TrialCatalog.Bundle bundle')
if($fixture -eq $source){throw 'Expected the original window fixture'}
[IO.File]::WriteAllText("$root/platform/$path/WindowFormTrialIT.java",$fixture,(New-Object Text.UTF8Encoding($false)))
Copy-Item -LiteralPath "$PSScriptRoot/CanvasTrialIT.java" -Destination "$root/platform/$path/CanvasTrialIT.java"
Push-Location "$root/platform"
try {
  mvn.cmd -o -B -ntp -pl workbench-service -am test '-Dscenario.archives=true' '-Dtest=CanvasTrialIT' '-Dsurefire.failIfNoSpecifiedTests=false'
  if($LASTEXITCODE -ne 0){throw 'Canvas joint verification failed'}
} finally {
  Pop-Location
}
