param([string]$MysqlBin='D:/MySQL/MySQL Server 8.0/bin',[string]$Scratch,[ValidateRange(1024,65535)][int]$Port=4337,
  [ValidateRange(0,60000)][int]$PortOffset=0,[string]$BuildDirectory='.runtime',
  [ValidateRange(0,10000000)][int]$DemoRows=0,[switch]$LoadOnly,[switch]$SpringBoot,
  [ValidateRange(0,1000000)][int]$ScaleRows=0,[ValidateRange(1024,65535)][int]$ScaleIndexPort=33976,
  [ValidateRange(1,300)][int]$Clients=300,[ValidateRange(1,100)][int]$Rounds=3)
$ErrorActionPreference='Stop'
Set-Location -LiteralPath (Split-Path $PSScriptRoot -Parent)
$mysql=(Resolve-Path -LiteralPath (Join-Path $MysqlBin 'mysql.exe')).Path
$mysqld=(Resolve-Path -LiteralPath (Join-Path $MysqlBin 'mysqld.exe')).Path
$base=(Split-Path (Split-Path $mysqld -Parent) -Parent)
if(!$Scratch){$Scratch=Join-Path $PWD.Path '.runtime'}
$Scratch=[IO.Path]::GetFullPath($Scratch,$PWD.Path)
$runtime=Join-Path $Scratch ('mysql-test-'+[Guid]::NewGuid().ToString('n'))
[IO.Directory]::CreateDirectory($runtime)|Out-Null
$dir=Join-Path $runtime 'data'; $init=Join-Path $runtime 'bootstrap.sql'
$dbpass=[Guid]::NewGuid().ToString('n')+[Guid]::NewGuid().ToString('n')
$rootpass=[Guid]::NewGuid().ToString('n')+[Guid]::NewGuid().ToString('n')
$env:MYSQL_PWD=$dbpass
[IO.File]::WriteAllText($init,@"
ALTER USER 'root'@'localhost' IDENTIFIED BY '$rootpass';
CREATE DATABASE asap_test CHARACTER SET utf8mb4;
CREATE USER 'asap_demo'@'127.0.0.1' IDENTIFIED BY '$dbpass';
GRANT ALL ON asap_test.* TO 'asap_demo'@'127.0.0.1';
GRANT SHUTDOWN ON *.* TO 'asap_demo'@'127.0.0.1';
"@)
$p=$null
$ready=$false
$clientArgs=@('--no-defaults','--protocol=TCP','--host=127.0.0.1',"--port=$Port",'--user=asap_demo',
    '--database=asap_test','--default-character-set=utf8mb4','--batch','--skip-column-names')
try{
    & $mysqld --no-defaults --initialize-insecure "--basedir=$base" "--datadir=$dir" "--log-error=$runtime/init.log"
    if($LASTEXITCODE -ne 0){Get-Content -LiteralPath (Join-Path $runtime 'init.log') -ErrorAction SilentlyContinue;throw 'Isolated MySQL initialization failed.'}
    $opts=@('--no-defaults','--console','--bind-address=127.0.0.1',"--port=$Port",'--mysqlx=OFF','--skip-name-resolve',
        ('"--basedir='+$base+'"'),('"--datadir='+$dir+'"'),('"--init-file='+$init+'"'))
    if($ScaleRows){
        if($ScaleRows -lt 100000 -or $SpringBoot -or $DemoRows -or $LoadOnly){throw 'Scale testing requires 100000 to 1000000 rows in a separate run.'}
        $opts+=@('--innodb-buffer-pool-size=512M','--innodb-flush-log-at-trx-commit=2','--skip-log-bin','--innodb-redo-log-capacity=512M','--max-connections=240')
    }
    $console=Join-Path $runtime 'mysqld.err'
    $p=Start-Process -FilePath $mysqld -ArgumentList $opts -WorkingDirectory $runtime -WindowStyle Hidden -RedirectStandardError $console -RedirectStandardOutput (Join-Path $runtime 'mysqld.out') -PassThru
    for($i=0;$i -lt 100;$i++){
        if($p.HasExited){
            Get-Content -LiteralPath $console -ErrorAction SilentlyContinue | ForEach-Object {$_.Replace($dbpass,'***').Replace($rootpass,'***')}
            throw 'Isolated MySQL server exited.'
        }
        $value=& $mysql @clientArgs --execute='SELECT VERSION()' 2>$null
        if($LASTEXITCODE -eq 0){Write-Output ('Isolated MySQL server: '+$value);$ready=$true;break}
        Start-Sleep -Milliseconds 250
    }
    if(!$ready){throw 'MySQL did not become ready.'}
    if($ScaleRows){
        $env:CI_MYSQL_PASSWORD=$dbpass
        try{
            & node scripts/scale-fixture.mjs $runtime $mysql $Port $ScaleIndexPort $PortOffset $ScaleRows $Clients $Rounds
            if($LASTEXITCODE -ne 0){throw 'Scale test failed.'}
        }finally{Remove-Item Env:CI_MYSQL_PASSWORD -ErrorAction SilentlyContinue}
        return
    }
    if($SpringBoot){
        if($DemoRows -or $LoadOnly){throw 'Use the isolated Spring Boot test separately from data loading.'}
        $env:CI_MYSQL_PORT=[string]$Port
        $env:CI_MYSQL_PASSWORD=$dbpass
        $env:CI_PORT_OFFSET=[string]$PortOffset
        try{
            & node scripts/ci-runtime.mjs --mysql
            if($LASTEXITCODE -ne 0){throw 'Spring Boot integration failed.'}
        }finally{
            Remove-Item Env:CI_MYSQL_PORT,Env:CI_MYSQL_PASSWORD,Env:CI_PORT_OFFSET -ErrorAction SilentlyContinue
        }
        return
    }
    Get-ChildItem -LiteralPath 'spring-runtime/src/main/resources/db/migration' -File -Filter 'V*.sql' |
      Sort-Object Name | ForEach-Object {
        Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8 | & $mysql @clientArgs
        if($LASTEXITCODE -ne 0){throw "SQL migration $($_.Name) failed."}
      }
    $source=& $mysql @clientArgs --execute="SELECT JSON_EXTRACT(payload, '$.enabled') FROM asap_document WHERE bucket='sources' AND id='DS-TEMPLATE'"
    if($LASTEXITCODE -ne 0 -or $source -cne 'true'){throw 'Manual import registry migration failed.'}
    Write-Output 'PASS native MySQL schema and manual-source migration SQL (not Flyway execution).'
    $env:ASAP_DB_URL="jdbc:mysql://127.0.0.1:${Port}/asap_test?sslMode=DISABLED&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
    $env:ASAP_DB_USER='asap_demo';$env:ASAP_DB_PASSWORD=$dbpass
    if($DemoRows -gt 0){
        & (Join-Path $PSScriptRoot 'local.ps1') -UseMySql -PortOffset $PortOffset -BuildDirectory $BuildDirectory -DemoRows $DemoRows -LoadOnly:$LoadOnly
    }else{
        # Pre-v4 row in the disposable database. It must be backfilled without becoming public.
        & $mysql @clientArgs --execute="INSERT INTO asap_document VALUES ('scholars','S-legacy',JSON_OBJECT('scholarId','S-legacy','name','LegacyHiddenFixture','visibility','PRIVATE','fieldIds',JSON_ARRAY('F0701')))"
        if($LASTEXITCODE -ne 0){throw 'Legacy fixture creation failed.'}
        & (Join-Path $PSScriptRoot 'local.ps1') -Test -UseMySql -PortOffset $PortOffset -BuildDirectory $BuildDirectory
        $linked=& $mysql @clientArgs --execute="SELECT COUNT(*) FROM asap_scholar s JOIN asap_scholar_field f USING(scholar_id) WHERE s.scholar_id='S-legacy' AND s.visible=0 AND f.field_id='F0701'"
        if($LASTEXITCODE -ne 0 -or $linked -ne '1'){throw 'Catalog migration missed a private legacy row.'}
        Write-Output 'PASS V4 backfill and private scholar visibility.'
    }
}finally{
    if($ready){try{& $mysql @clientArgs --execute='SHUTDOWN' 2>$null | Out-Null; if($p){$p.WaitForExit(4500)|Out-Null}}catch{}}
    if($p -and !$p.HasExited){try{$p.Kill($true);$p.WaitForExit(5000)|Out-Null}catch{}}
    if(Test-Path -LiteralPath $init){Remove-Item -LiteralPath $init -Force}
    Remove-Item Env:MYSQL_PWD,Env:ASAP_DB_PASSWORD -ErrorAction SilentlyContinue
}
