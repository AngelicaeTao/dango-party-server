# Build dango-party-server.
#
# Since MC 26.1 Mojang ships unobfuscated jars, so no Loom / mappings / remap are
# needed: compile with javac against the server's own jars and pack a plain mod jar.
#
#   powershell -File build.ps1            # build only
#   powershell -File build.ps1 -Deploy    # build and copy into the server mods/
param(
    [switch]$Deploy,
    [string]$Server = 'D:\MCResources\servers\fabric-26-3-0-20-1-6fec-5084ca59',
    [string]$JavaHome = 'C:\Users\Hutao1st\AppData\Roaming\.minecraft\runtime\java-runtime-epsilon'
)
$ErrorActionPreference = 'Stop'

$proj    = $PSScriptRoot
$javac   = Join-Path $JavaHome 'bin\javac.exe'
$jarExe  = Join-Path $JavaHome 'bin\jar.exe'
$version = '1.1.0'

$classes = Join-Path $proj 'build\classes'
$outDir  = Join-Path $proj 'build\libs'
$apiDir  = Join-Path $proj 'libs\api'
New-Item -ItemType Directory -Force -Path $classes, $outDir, $apiDir | Out-Null

Add-Type -AssemblyName System.IO.Compression.FileSystem

# 1) unpack the fabric-api bundle (compile-time classpath only)
$bundle = "$Server\mods\fabric-api-0.168.0+26.3.jar"
if (-not (Test-Path -LiteralPath $bundle)) { throw "fabric-api bundle missing: $bundle" }
$zip = [System.IO.Compression.ZipFile]::OpenRead($bundle)
try {
    foreach ($entry in $zip.Entries) {
        if ($entry.FullName -like 'META-INF/jars/*.jar') {
            $target = Join-Path $apiDir (Split-Path $entry.FullName -Leaf)
            [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $true)
        }
    }
} finally { $zip.Dispose() }

# 2) classpath: MC jar + server libraries + fabric-api modules
$cpParts = @("$Server\versions\26.3\server-26.3.jar")
$cpParts += (Get-ChildItem "$Server\libraries" -Recurse -Filter *.jar | ForEach-Object { $_.FullName })
$cpParts += (Get-ChildItem $apiDir -Filter *.jar | ForEach-Object { $_.FullName })
$cp = $cpParts -join ';'

# 3) compile through an argfile (long classpath, forward slashes so javac does not
#    treat backslashes as escapes)
$utf8 = New-Object System.Text.UTF8Encoding($false)
$slash = { param($p) $p -replace '\\','/' }
$cpParts = $cpParts | ForEach-Object { & $slash $_ }
$cp = $cpParts -join ';'
$mainSources = Get-ChildItem (Join-Path $proj 'src\main\java') -Recurse -Filter *.java | ForEach-Object { & $slash $_.FullName }
$args1 = @('--release','25','-encoding','UTF-8','-nowarn','-d', (& $slash $classes), '-cp', ('"' + $cp + '"'))
$args1 += $mainSources
[System.IO.File]::WriteAllLines("$proj\build\javac-main.args", $args1, $utf8)

Remove-Item (Join-Path $classes '*') -Recurse -Force -ErrorAction SilentlyContinue
& $javac "@$proj\build\javac-main.args"
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }

# 4) resources + packaging
Copy-Item (Join-Path $proj 'src\main\resources\fabric.mod.json') (Join-Path $classes 'fabric.mod.json') -Force
$modJson = (Get-Content (Join-Path $classes 'fabric.mod.json') -Raw).Replace('${version}', $version)
[System.IO.File]::WriteAllText((Join-Path $classes 'fabric.mod.json'), $modJson, $utf8)

$outJar = Join-Path $outDir "dango-party-server-$version.jar"
Remove-Item $outJar -Force -ErrorAction SilentlyContinue
& $jarExe '--create' '--file' $outJar '-C' $classes '.'
if ($LASTEXITCODE -ne 0) { throw "jar failed: $LASTEXITCODE" }
Write-Host ("built {0} ({1:N1} KB)" -f $outJar, ((Get-Item $outJar).Length / 1KB))

# 5) optional deploy
if ($Deploy) {
    $mods = Join-Path $Server 'mods'
    Copy-Item $outJar (Join-Path $mods "dango-party-server-$version.jar") -Force
    Write-Host "deployed to $mods"
}
