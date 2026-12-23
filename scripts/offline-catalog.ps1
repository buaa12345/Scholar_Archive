param([ValidateSet('demo','shards')][string]$Mode='demo',
  [ValidateRange(1,10000000)][int]$Rows=10000,
  [ValidatePattern('^[A-Za-z0-9_-]+$')][string]$Name='catalog-demo')
$ErrorActionPreference='Stop'
Set-Location -LiteralPath (Split-Path $PSScriptRoot -Parent)
$root=Join-Path $PWD.Path '.runtime'
$destination=Join-Path $root $Name
if(Test-Path -LiteralPath $destination){throw 'Choose a new -Name. Existing snapshots are never overwritten.'}
if($Rows -gt 20000 -and $Mode -eq 'demo'){throw 'Use -Mode shards or scripts/test-mysql.ps1 -DemoRows for large runs.'}
& (Join-Path $PSScriptRoot 'build-offline.ps1') -OutputDirectory $root
$cp=[IO.File]::ReadAllText((Join-Path $root 'classpath.txt')).Trim()
& java -Xmx768m -cp $cp asap.OfflineCatalog $Mode $destination $Rows
if($LASTEXITCODE -ne 0){throw 'Offline synthetic catalog failed.'}
Write-Output ("Catalog output: "+$destination)
