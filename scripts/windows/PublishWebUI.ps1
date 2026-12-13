# Run after a successful WebUI build to publish into the BetterSuwayomi Desktop profile.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$ui = (Resolve-Path "$PSScriptRoot/../../../webui").Path
$target = Join-Path $env:LOCALAPPDATA 'BetterSuwayomi/Desktop/webUI'
$build = "$ui/build"
if (!(Test-Path "$build/index.html") -or !(Test-Path "$build/sw.js")) {
    throw 'Missing production WebUI build.'
}
$enCatalog = "$ui/src/i18n/locales/en.po"
if (!(Test-Path $enCatalog) -or (Get-Item $enCatalog).Length -eq 0) {
    throw 'Missing en.po catalog; run Lingui extract before building.'
}
$revision = git -C $ui rev-list HEAD --count
if ($revision -notmatch '^\d+$') { throw 'Missing WebUI revision.' }
"r$revision" | Set-Content "$build/revision" -Encoding ascii
New-Item -ItemType Directory -Path $target -Force | Out-Null
# Retain old hashed assets for open tabs. Switch the entry point last.
Get-ChildItem $build -Exclude 'index.html','sw.js' | ForEach-Object {
    Copy-Item -LiteralPath $_.FullName -Destination $target -Recurse -Force
}
Copy-Item "$build/index.html" "$target/index.next" -Force
if (Test-Path "$target/index.html") {
    [IO.File]::Replace("$target/index.next", "$target/index.html", "$target/index.previous.html")
} else {
    Move-Item -LiteralPath "$target/index.next" -Destination "$target/index.html" -Force
}
Copy-Item "$build/sw.js" "$target/sw.js" -Force
Write-Output "Published WebUI r$revision to $target. Restart BetterSuwayomi if running so webUI-serve reloads."
