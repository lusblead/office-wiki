$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$base = Join-Path $here 'backend'
$libs = Join-Path $here 'app\lib'
$temp = Join-Path $base ('target\office-' + [guid]::NewGuid().ToString('N').Substring(0,8))
$classes = Join-Path $temp 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$jars = @(Get-ChildItem -LiteralPath $libs -Filter '*.jar' -File | Sort-Object Name)
if (!$jars.Count) {throw 'Missing app/lib'}
$modules = 'wiki-core','wiki-windows-runtime','wiki-storage-sqlite','wiki-http','wiki-service'
$src = foreach ($module in $modules) {
    $dir = Join-Path $base "$module\src\main"
    if (Test-Path "$dir\resources") {Copy-Item "$dir\resources\*" $classes -Recurse}
    Get-ChildItem "$dir\java" -Filter '*.java' -File -Recurse | ForEach-Object { '"' + $_.FullName.Substring($here.Length + 1).Replace('\','/') + '"' }
}
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllLines("$temp\sources.txt", [string[]]$src, $utf8)
# Keep non-ASCII checkout paths out of javac's platform-encoded argument file.
Push-Location -LiteralPath $here
try {
    & javac -encoding UTF-8 -parameters --release 17 -cp "$libs\*" -d $classes "@$temp\sources.txt"
    if ($LASTEXITCODE) {throw 'Compilation failed'}
} finally {
    Pop-Location
}
New-Item -ItemType Directory "$classes\static" | Out-Null
Copy-Item -LiteralPath "$here\web\dist" -Destination "$classes\static\ui" -Recurse
Copy-Item -LiteralPath "$base\wiki-contract" -Destination "$classes\wiki-contract" -Recurse
# JAR manifests limit the length of physical lines. Continuations begin with a space.
$cp = 'Class-Path: ' + (($jars | ForEach-Object { 'lib/' + $_.Name }) -join ' ')
$manifest = "Manifest-Version: 1.0`r`nMain-Class: wiki.service.OfficeWiki`r`n"
while($cp.Length -gt 66) { $manifest += $cp.Substring(0,66) + "`r`n "; $cp = $cp.Substring(66) }
[IO.File]::WriteAllText("$temp\MANIFEST.MF", $manifest + $cp + "`r`n`r`n", $utf8)
& jar --create --file "$temp\office.jar" --manifest "$temp\MANIFEST.MF" -C $classes .
if ($LASTEXITCODE) {throw 'JAR failed'}
Copy-Item -LiteralPath "$temp\office.jar" -Destination "$here\app\office.jar" -Force
