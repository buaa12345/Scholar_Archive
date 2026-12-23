param(
  [string]$DataRoot='D:/ScholarArchive-million',
  [string]$MySqlHome='D:/MySQL/MySQL Server 8.0',
  [switch]$NoBuild,
  [switch]$SearchOnly
)
$ErrorActionPreference='Stop'
$DataRoot=(Resolve-Path -LiteralPath $DataRoot).Path
$searchHome=Join-Path $DataRoot 'elasticsearch-7.17.29'
$baseUrl='http://127.0.0.1:4341'

if($SearchOnly){
  $env:ES_JAVA_OPTS='-Xms1g -Xmx1g'
  Set-Location -LiteralPath $searchHome
  $searchArgs=@('-Ediscovery.type=single-node','-Enetwork.host=127.0.0.1','-Ehttp.port=4341','-Etransport.port=4342',
    '-Expack.security.enabled=false','-Expack.ml.enabled=false','-Ecluster.name=scholar-archive-local')
  & (Join-Path $searchHome 'bin/elasticsearch.bat') @searchArgs
  exit $LASTEXITCODE
}

if(!(Test-Path -LiteralPath (Join-Path $DataRoot 'ready.json'))){throw 'The local DBLP corpus has not been published and verified.'}
$config=Join-Path $DataRoot 'client.ini'
$passwordLine=Get-Content -LiteralPath $config | Where-Object {$_ -match '^password='} | Select-Object -First 1
if(!$passwordLine){throw 'Missing credentials for the local corpus database.'}
$db=Join-Path $MySqlHome 'bin/mysql.exe'
function Test-CatalogDatabase {
  $reply=& $db "--defaults-extra-file=$config" -N -B 'scholar_archive' -e "SELECT payload->>'$.records' FROM asap_document WHERE bucket='meta' AND id='dblpMillionImport';" 2>$null
  return $LASTEXITCODE -eq 0 -and $reply -contains '1000000'
}
if(!(Test-CatalogDatabase)){
  $mysqlDir=Join-Path $DataRoot 'mysql'
  $dbProcess=Start-Process -FilePath (Join-Path $MySqlHome 'bin/mysqld.exe') -ArgumentList @(
    '--no-defaults','--console','--bind-address=127.0.0.1','--port=4340','--mysqlx=OFF','--skip-name-resolve',
    '--innodb-buffer-pool-size=768M',('"--basedir='+$MySqlHome+'"'),('"--datadir='+$mysqlDir+'"')
  ) -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $DataRoot 'mysqld.log') -RedirectStandardError (Join-Path $DataRoot 'mysqld.err')
  for($attempt=0;$attempt -lt 60;$attempt++){
    if(Test-CatalogDatabase){break}
    if($dbProcess.HasExited){throw 'The local catalog database could not start. See mysqld.err.'}
    Start-Sleep -Milliseconds 400
  }
  if(!(Test-CatalogDatabase)){throw 'The local catalog database did not become ready.'}
}
function Get-CatalogSearch {
  try {return Invoke-RestMethod -Uri $baseUrl -TimeoutSec 1}
  catch {return $null}
}
$search=Get-CatalogSearch
if(!$search){
  $searchProcess=Start-Process -FilePath (Get-Command pwsh.exe).Source -ArgumentList @(
    '-NoProfile','-ExecutionPolicy','Bypass','-File',('"'+$PSCommandPath+'"'),'-DataRoot',('"'+$DataRoot+'"'),'-SearchOnly'
  ) -WorkingDirectory $searchHome -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $DataRoot 'search.log') -RedirectStandardError (Join-Path $DataRoot 'search.err')
  for($attempt=0;$attempt -lt 90;$attempt++){
    $search=Get-CatalogSearch
    if($search){break}
    if($searchProcess.HasExited){throw 'The local search service could not start. See search.err.'}
    Start-Sleep -Milliseconds 400
  }
}
if($search.cluster_name -ne 'scholar-archive-local'){throw 'The expected search cluster is unavailable on port 4341.'}
$env:ASAP_DB_URL='jdbc:mysql://127.0.0.1:4340/scholar_archive?useUnicode=true&characterEncoding=UTF-8&sslMode=DISABLED&allowPublicKeyRetrieval=true'
$env:ASAP_DB_USER='asap_local'
$env:ASAP_DB_PASSWORD=$passwordLine.Substring('password='.Length)
$env:ASAP_CSS_URL=$baseUrl
$env:ASAP_CSS_INDEX='asap-achievements-million-v1'
& (Join-Path $PSScriptRoot 'local.ps1') -UseMySql -UseSearch -OnlineHeap '5g' -NoBuild:$NoBuild
