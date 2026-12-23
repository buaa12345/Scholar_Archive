param([string]$OutputDirectory='.runtime')
$ErrorActionPreference='Stop'
Set-Location -LiteralPath (Split-Path $PSScriptRoot -Parent)
$runtime=if([IO.Path]::IsPathRooted($OutputDirectory)){[IO.Path]::GetFullPath($OutputDirectory)}else{[IO.Path]::GetFullPath((Join-Path $PWD.Path $OutputDirectory))}
[IO.Directory]::CreateDirectory($runtime)|Out-Null
$classes=Join-Path $runtime 'classes'
[IO.Directory]::CreateDirectory($classes)|Out-Null
$repository=Join-Path $HOME '.m2/repository/com/fasterxml/jackson/core'
$modules=@('jackson-databind','jackson-core','jackson-annotations')
$available=@{}
foreach($module in $modules){
  $available[$module]=@(Get-ChildItem -LiteralPath (Join-Path $repository $module) -Recurse -File -Filter '*.jar' -ErrorAction SilentlyContinue |
    Where-Object {$_.Name -match '^[a-z-]+-2\.\d+(\.\d+)?\.jar$'} |
    Sort-Object -Property @{Expression={[version]$_.BaseName.Substring($module.Length+1)}} -Descending)
}
$deps=@()
foreach($databind in $available['jackson-databind']){
  $release=([version]$databind.BaseName.Substring('jackson-databind-'.Length)).ToString(2)
  $prefix=[regex]::Escape($release)
  $chosen=@(foreach($module in $modules){
    $available[$module] | Where-Object {$_.BaseName -match "-$prefix(\.\d+)?$"} | Select-Object -First 1
  })
  if($chosen.Count -eq $modules.Count){$deps=@($chosen.FullName);break}
}
if(!$deps){throw 'No compatible cached Jackson release; use the normal Maven build with registry access.'}
$sources=@(Get-ChildItem -LiteralPath 'core/src/main/java' -Recurse -File -Filter '*.java' | ForEach-Object {$_.FullName})
$sep=[IO.Path]::PathSeparator
& javac -encoding UTF-8 --release 17 -cp ($deps -join $sep) -d $classes @sources
if($LASTEXITCODE -ne 0){throw 'Java 17 compilation failed'}
[IO.File]::WriteAllText((Join-Path $runtime 'classpath.txt'),(@($classes)+$deps -join $sep))
Write-Output "Compiled $($sources.Count) Java sources. Offline harness contains no Node.js backend."
