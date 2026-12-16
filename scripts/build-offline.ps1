$ErrorActionPreference='Stop'
Set-Location -LiteralPath (Split-Path $PSScriptRoot -Parent)
$runtime=Join-Path $PWD.Path '.runtime'
[IO.Directory]::CreateDirectory($runtime)|Out-Null
$classes=Join-Path $runtime 'classes'
[IO.Directory]::CreateDirectory($classes)|Out-Null
$repository=Join-Path $HOME '.m2/repository/com/fasterxml/jackson/core'
$deps=@()
foreach($m in @('jackson-annotations','jackson-core','jackson-databind')){
  $d=Get-ChildItem -LiteralPath (Join-Path $repository $m) -Recurse -File -Filter '*.jar' -ErrorAction SilentlyContinue |
    Where-Object {$_.Name -match '^[a-z-]+-2\.[0-9]+\.[0-9]+\.jar$'} |
    Sort-Object -Property @{Expression={[version]$_.BaseName.Substring($m.Length+1)}} -Descending |
    Select-Object -First 1
  if(!$d){throw "No cached $m; use the normal Maven build with registry access."}
  $deps+=$d.FullName
}
$sources=@(Get-ChildItem -LiteralPath 'core/src/main/java' -Recurse -File -Filter '*.java' | ForEach-Object {$_.FullName})
$sep=[IO.Path]::PathSeparator
& javac -encoding UTF-8 --release 17 -cp ($deps -join $sep) -d $classes @sources
if($LASTEXITCODE -ne 0){throw 'Java 17 compilation failed'}
[IO.File]::WriteAllText((Join-Path $runtime 'classpath.txt'),(@($classes)+$deps -join $sep))
Write-Output "Compiled $($sources.Count) Java sources. Offline harness contains no Node.js backend."
