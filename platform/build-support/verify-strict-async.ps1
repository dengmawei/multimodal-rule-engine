<#
在已准备的隔离验收环境执行三包安装、四服务运行、手动/自动调度与浏览器联验。
ConnectionFile 指向仓库外的既有非生产环境配置。示例包目录须有同批三个 ZIP。
脚本不发布 Nacos 配置，不安装中间件；验证进程和代理使用夹具自己的本机端口。
#>
[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$ConnectionFile,
  [Parameter(Mandatory)][string]$Nginx,
  [Parameter(Mandatory)][string]$Node,
  [string]$Maven = 'mvn.cmd',
  [string]$OperatorDirectory
)
$ErrorActionPreference = 'Stop'
$platform = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
if (-not $OperatorDirectory) {
  $OperatorDirectory = Join-Path $platform 'operator-examples/device-area-lookup/target'
}
$materials = (Resolve-Path -LiteralPath $OperatorDirectory).Path
foreach ($name in @('lookup-measurement-source','device-area-lookup','lookup-area-capture')) {
  $file = Join-Path $materials "$name.zip"
  if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "缺少算子验收制品 $name.zip" }
  Get-FileHash -LiteralPath $file -Algorithm SHA256 | Select-Object Hash,Path
}
$connection = (Resolve-Path -LiteralPath $ConnectionFile).Path
$proxy = (Resolve-Path -LiteralPath $Nginx).Path
$nodeExe = (Resolve-Path -LiteralPath $Node).Path
# 在同一 reactor 中生成并测试四个制品，避免控制服务和 Worker 引用不同的完成回执协议。
$arguments = @(
  '-f', (Join-Path $platform 'pom.xml'), 'verify',
  '-Dit.test=StrictAsyncApplicationsIT', '-Dfailsafe.failIfNoSpecifiedTests=false',
  "-Dt02.connections=$connection", '-Dwp14.browser=true', "-Dwp14.packages=$materials",
  "-Dt09.nginx=$proxy", "-Dt07.node=$nodeExe", '-Dgewu.fixture-service-startup-seconds=100'
)
& $Maven @arguments
exit $LASTEXITCODE
