param([switch]$Test,[switch]$NoBuild,[switch]$UseMySql,[switch]$BackendOnly,[switch]$UseSearch,
  [ValidatePattern('^[1-9][0-9]*[mg]$')][string]$OnlineHeap='512m',[ValidateRange(0,60000)][int]$PortOffset=0,
  [string]$BuildDirectory='.runtime',[ValidateRange(0,10000000)][int]$DemoRows=0,[switch]$LoadOnly)
$ErrorActionPreference='Stop'
Set-Location -LiteralPath (Split-Path $PSScriptRoot -Parent)
if($DemoRows -gt 0 -and (!$UseMySql -or $Test -or $UseSearch)){throw 'Use scripts/test-mysql.ps1 -DemoRows with disposable MySQL and local indexing.'}
if(!$NoBuild){ & (Join-Path $PSScriptRoot 'build-offline.ps1') -OutputDirectory $BuildDirectory }
$runtime=(Join-Path $PWD.Path '.runtime')
$buildFull=if([IO.Path]::IsPathRooted($BuildDirectory)){[IO.Path]::GetFullPath($BuildDirectory)}else{[IO.Path]::GetFullPath((Join-Path $PWD.Path $BuildDirectory))}
$cp=[IO.File]::ReadAllText((Join-Path $buildFull 'classpath.txt')).Trim()
if($UseMySql){
  if([string]::IsNullOrWhiteSpace($env:ASAP_DB_URL)){throw 'Set the explicitly authorized local MySQL URL and test credentials first.'}
  $jdbc=Get-ChildItem -Path "$HOME/.m2/repository/mysql/mysql-connector-java/*/*.jar","$HOME/.m2/repository/com/mysql/mysql-connector-j/*/*.jar" -File -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
  if(!$jdbc){throw 'No cached MySQL connector.'}
  $cp+=';'+$jdbc.FullName
}else{Remove-Item Env:ASAP_DB_URL -ErrorAction SilentlyContinue}
if($Test -or $DemoRows -gt 0){
  Remove-Item Env:ASAP_ORCID_CLIENT_ID,Env:ASAP_ORCID_CLIENT_SECRET,Env:ASAP_ORCID_REDIRECT -ErrorAction SilentlyContinue
}
$env:ASAP_MODE='local'; $env:ASAP_SEED='true'; $env:ASAP_BIND='127.0.0.1'
$env:ASAP_DB_MIGRATE='true'; $env:ASAP_ENABLE_LIVE_SOURCES='false'
$env:ASAP_PORT_OFFSET=[string]$PortOffset
$env:ASAP_ORIGIN='http://127.0.0.1:'+(4320+$PortOffset)
$env:ASAP_BLOB_MODE='file'
if($UseSearch){
  if([string]::IsNullOrWhiteSpace($env:ASAP_CSS_URL)){throw 'Set ASAP_CSS_URL for the explicitly selected local search index.'}
  $env:ASAP_CSS_INITIALIZE='true'
}else{
  Remove-Item Env:ASAP_CSS_URL -ErrorAction SilentlyContinue
  Remove-Item Env:ASAP_CSS_INITIALIZE -ErrorAction SilentlyContinue
}
$env:ASAP_CONTRACT=Join-Path $PWD.Path 'contract/openapi.json'
$env:ASAP_DATA_DIR=if($DemoRows -gt 0){Join-Path $runtime ('mysql-demo-'+[Guid]::NewGuid().ToString('n'))}elseif($Test){Join-Path $runtime ('test-'+[Guid]::NewGuid().ToString('n'))}else{Join-Path $runtime 'local-java-db'}
$vueOutput=Join-Path $PWD.Path 'web/dist'
$usingVue=Test-Path -LiteralPath (Join-Path $vueOutput 'index.html')
$env:ASAP_SITE_DIR=if($usingVue){$vueOutput}else{(Resolve-Path -LiteralPath 'web/public').Path}
if($DemoRows -gt 0){
  Write-Output ("Isolated offline catalog: "+$env:ASAP_DATA_DIR)
  & java -Xmx512m -cp $cp asap.OfflineCatalog mysql $env:ASAP_DATA_DIR $DemoRows
  if($LASTEXITCODE -ne 0){throw 'Offline MySQL load failed.'}
  if($LoadOnly){return}
}
[IO.Directory]::CreateDirectory($env:ASAP_DATA_DIR)|Out-Null
$roles=[ordered]@{online=4331;search=4332;'crawl-control'=4333;'crawl-executor'=4334;'data-executor'=4335;gateway=4320}
foreach($role in @($roles.Keys)){$roles[$role]+=$PortOffset}
if($BackendOnly){if($Test){throw 'The smoke test needs the Java gateway.'};$roles.Remove('gateway')}
$java=(Get-Command java.exe -ErrorAction Stop).Source
# Oracle's javapath launcher can leave a child JVM behind when only the launcher is stopped.
$homeLine=& $java -XshowSettings:properties -version 2>&1 | Select-String '^\s*java\.home\s*=\s*(.+)$'
if($homeLine){
  $directJava=Join-Path $homeLine.Matches[0].Groups[1].Value.Trim() 'bin/java.exe'
  if(Test-Path -LiteralPath $directJava){$java=$directJava}
}
foreach($port in $roles.Values){
  $probe=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$port)
  try{$probe.ExclusiveAddressUse=$true; $probe.Start()}
  catch{throw "Cannot bind 127.0.0.1:$port. Choose a different -PortOffset."}
  finally{$probe.Stop()}
}
$children=@()
try{
  foreach($pair in $roles.GetEnumerator()){
    $env:ASAP_PORT=[string]$pair.Value
    $stdout=Join-Path $env:ASAP_DATA_DIR ($pair.Key+'.log')
    $stderr=Join-Path $env:ASAP_DATA_DIR ($pair.Key+'.err')
    $heap=if($pair.Key -eq 'online'){'-Xmx'+$OnlineHeap}elseif($pair.Key -in @('gateway','crawl-control')){'-Xmx512m'}else{'-Xmx192m'}
    $p=Start-Process -FilePath $java -ArgumentList @('-Xms24m',$heap,'-cp',('"'+$cp+'"'),'asap.PortableMain',$pair.Key) -WorkingDirectory $PWD.Path -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
    $children+=$p
    $expected=$pair.Key.Replace('-','_').ToUpperInvariant()
    $ready=$false
    for($try=0;$try -lt 50;$try++){
      if($p.HasExited){Get-Content -LiteralPath $stderr -ErrorAction SilentlyContinue;throw "$($pair.Key) exited. See $stderr"}
      try{
        $readyReply=Invoke-RestMethod -Uri "http://127.0.0.1:$($pair.Value)/healthz" -TimeoutSec 1
        if($readyReply.role -eq $expected -and $readyReply.runtime -eq 'JAVA17'){$ready=$true; break}
      }catch{}
      Start-Sleep -Milliseconds 160
    }
    if(!$ready){throw "$($pair.Key) did not become ready"}
    Write-Output "$($pair.Key) ready on $($pair.Value) (Java PID $($p.Id))."
  }
  if($Test){
    & node scripts/smoke.mjs
    if($LASTEXITCODE -ne 0){throw 'Plan C smoke tests failed.'}
    & node scripts/harvest-smoke.mjs
    if($LASTEXITCODE -ne 0){throw 'Authorized metadata and governance tests failed.'}
    $checkClasses=Join-Path $env:ASAP_DATA_DIR 'test-classes'
    [IO.Directory]::CreateDirectory($checkClasses)|Out-Null
    & javac -encoding UTF-8 --release 17 -cp $cp -d $checkClasses 'core/src/test/java/asap/HarvestBatchCheck.java' 'core/src/test/java/asap/StatisticsCheck.java'
    if($LASTEXITCODE -ne 0){throw 'Core fixture checks did not compile.'}
    & $java -cp ($checkClasses+[IO.Path]::PathSeparator+$cp) asap.HarvestBatchCheck $env:ASAP_DATA_DIR
    if($LASTEXITCODE -ne 0){throw 'Harvest batch checkpoint and reconciliation tests failed.'}
    & $java -cp ($checkClasses+[IO.Path]::PathSeparator+$cp) asap.StatisticsCheck $env:ASAP_DATA_DIR
    if($LASTEXITCODE -ne 0){throw 'Statistics scope and revision tests failed.'}
  }else{
    if($BackendOnly){Write-Output "Java services ready for the Node/Vite development server at $env:ASAP_ORIGIN."}
    else {
      Write-Output ("View $env:ASAP_ORIGIN/ ; data: "+$env:ASAP_DATA_DIR)
    if(!$usingVue){Write-Output 'Vue dist is not built. Run npm ci and npm run build in web to use the browser application.'}
    }
    Write-Output 'Press Ctrl+C in this session to stop the owned Java processes.'
    while($true){
      Start-Sleep -Seconds 3
      if($children|Where-Object {$_.HasExited}){throw 'One of the Java processes exited. See the service logs.'}
    }
  }
}finally{
  foreach($p in $children){
    if($p.HasExited){continue}
    try{
      if($PSVersionTable.PSVersion.Major -ge 7){$p.Kill($true)}else{$p.Kill()}
      if(!$p.WaitForExit(5000)){Write-Warning "Java PID $($p.Id) did not stop in time."}
    }catch{if(!$p.HasExited){Write-Warning "Failed to stop Java PID $($p.Id): $_"}}
  }
}
