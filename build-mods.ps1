# Builds every mod that changed, bumps its version, and collects the jars in dist\.
# The newest jar of each mod is in dist\, older ones are in dist\old_mods\.
#   .\build-mods.ps1          only mods with changed files
#   .\build-mods.ps1 -All     every mod
param([switch]$All)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$dist = Join-Path $root 'dist'
$old = Join-Path $dist 'old_mods'
New-Item -ItemType Directory -Force $dist, $old | Out-Null
$gradlew = if ($env:OS -eq 'Windows_NT') { 'gradlew.bat' } else { 'gradlew' }

foreach ($mod in Get-ChildItem $root -Directory | Where-Object { Test-Path (Join-Path $_.FullName 'build.gradle') }) {
	$name = $mod.Name
	$current = @(Get-ChildItem $dist -File -Filter "$name-*.jar")
	$files = @(Get-ChildItem (Join-Path $mod.FullName 'src') -Recurse -File)
	$files += Get-Item (Join-Path $mod.FullName 'build.gradle'), (Join-Path $mod.FullName 'gradle.properties')
	$changed = ($files | Sort-Object LastWriteTimeUtc | Select-Object -Last 1).LastWriteTimeUtc
	if (-not $All -and $current -and $changed -le ($current | Sort-Object LastWriteTimeUtc | Select-Object -Last 1).LastWriteTimeUtc) {
		Write-Host "$name unchanged"
		continue
	}

	# next version: 1.3.0 -> 1.4.0
	$properties = Join-Path $mod.FullName 'gradle.properties'
	$before = [IO.File]::ReadAllText($properties)
	if ($before -notmatch 'mod_version=(\d+)\.(\d+)\.\d+') { throw "No mod_version in $properties" }
	$version = '{0}.{1}.0' -f $Matches[1], ([int]$Matches[2] + 1)
	[IO.File]::WriteAllText($properties, ($before -replace 'mod_version=[\d.]+', "mod_version=$version"))

	Write-Host "Building $name $version"
	Push-Location $mod.FullName
	try { & (Join-Path $mod.FullName $gradlew) build -q } finally { Pop-Location }
	$jar = Join-Path $mod.FullName "build/libs/$name-$version.jar"
	if ($LASTEXITCODE -ne 0 -or -not (Test-Path $jar)) {
		[IO.File]::WriteAllText($properties, $before)
		throw "$name did not build, its version is left as it was"
	}

	$current | Move-Item -Destination $old -Force
	Copy-Item $jar $dist
	(Get-Item (Join-Path $dist "$name-$version.jar")).LastWriteTimeUtc = [DateTime]::UtcNow
}
Write-Host "Latest jars are in $dist"

# upload to the Minecraft server once .env has the FTP password (see README, Deploy mods)
$envFile = Join-Path $root '.env'
if ((Test-Path $envFile) -and (Select-String -Path $envFile -Pattern '^FTP_PASSWORD=.+' -Quiet)) {
	python (Join-Path $root 'deploy-mods.py')
	if ($LASTEXITCODE -ne 0) { throw 'The upload failed, the jars are still in dist' }
}
