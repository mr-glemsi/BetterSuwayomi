param(
    [string]$ProductVersion = "1.0.0.0",
    [string]$WebUiBuildDir = "",
    [string]$LibDir = "",
    [string]$WorkDir = "",
    [string]$OutMsi = "",
    [string]$WixExe = "wix",
    [string]$JdkHome = "C:\Program Files\Zulu\zulu-25"
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$serverRoot = Resolve-Path (Join-Path $scriptDir "..\..")

if ([string]::IsNullOrWhiteSpace($WebUiBuildDir)) {
    $WebUiBuildDir = Resolve-Path (Join-Path $serverRoot "..\webui\build")
}
if ([string]::IsNullOrWhiteSpace($LibDir)) {
    $LibDir = Join-Path $env:LOCALAPPDATA "BetterSuwayomi\bin\lib"
}
if ([string]::IsNullOrWhiteSpace($WorkDir)) {
    $WorkDir = Join-Path $env:TEMP "BetterSuwayomi-msi-work"
}
if ([string]::IsNullOrWhiteSpace($OutMsi)) {
    $OutMsi = Join-Path $WorkDir "BetterSuwayomi-v$ProductVersion-win-x64.msi"
}

$cscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
$javacExe = Join-Path $JdkHome "bin\javac.exe"
$jlinkExe = Join-Path $JdkHome "bin\jlink.exe"
$iconPath = Join-Path $scriptDir "BetterOrange.ico"
$launcherCs = Join-Path $scriptDir "Launcher.cs"
$desktopServerJava = Join-Path $scriptDir "DesktopServer.java"
$wxsPath = Join-Path $scriptDir "BetterSuwayomi-x64.wxs"

foreach ($required in @($cscExe, $javacExe, $jlinkExe, $iconPath, $launcherCs, $desktopServerJava, $wxsPath)) {
    if (-not (Test-Path $required)) {
        throw "Required build input missing: $required"
    }
}
if (-not (Test-Path (Join-Path $WebUiBuildDir "index.html"))) {
    throw "Clean WebUI build missing index.html at: $WebUiBuildDir"
}
if (-not (Test-Path (Join-Path $LibDir "server-1.0.jar"))) {
    throw "server-1.0.jar missing at: $LibDir"
}

$stageDir = Join-Path $WorkDir "stage"
if (Test-Path $stageDir) {
    Remove-Item $stageDir -Recurse -Force
}
New-Item -ItemType Directory -Path (Join-Path $stageDir "bin\lib"), (Join-Path $stageDir "webUI") -Force | Out-Null

# 1. Compile native Windows launcher directly into clean staging
$exeOut = Join-Path $stageDir "BetterSuwayomi.exe"
& $cscExe /nologo /target:winexe /platform:x64 /optimize+ "/win32icon:$iconPath" "/out:$exeOut" $launcherCs
if ($LASTEXITCODE -ne 0) { throw "Launcher.cs compilation failed ($LASTEXITCODE)" }
Copy-Item $iconPath -Destination (Join-Path $stageDir "BetterOrange.ico") -Force

# 2. Copy clean JAR payload (never .bak or rollback*)
$jars = Get-ChildItem $LibDir -File -Filter "*.jar" | Where-Object { $_.Name -notmatch 'rollback|\.bak' }
foreach ($jar in $jars) {
    Copy-Item $jar.FullName -Destination (Join-Path $stageDir "bin\lib\$($jar.Name)") -Force
}

# 3. Compile DesktopServer.java cleanly into staged bin\
$serverJar = Join-Path $stageDir "bin\lib\server-1.0.jar"
& $javacExe -d (Join-Path $stageDir "bin") -cp $serverJar $desktopServerJava
if ($LASTEXITCODE -ne 0) { throw "DesktopServer.java compilation failed ($LASTEXITCODE)" }

# 4. Copy clean WebUI build
Copy-Item (Join-Path $WebUiBuildDir "*") -Destination (Join-Path $stageDir "webUI") -Recurse -Force

# 5. Build stripped Zulu JRE runtime via jlink
$jreOut = Join-Path $stageDir "jre"
$modules = "java.base,java.compiler,java.datatransfer,java.xml,java.prefs,java.desktop,java.instrument,java.logging,java.management,java.security.sasl,java.naming,java.rmi,java.management.rmi,java.net.http,java.scripting,java.security.jgss,java.transaction.xa,java.sql,java.sql.rowset,java.xml.crypto,java.se,jdk.accessibility,jdk.internal.jvmstat,jdk.attach,jdk.charsets,jdk.crypto.ec,jdk.crypto.mscapi,jdk.jdwp.agent,jdk.jdi,jdk.localedata,jdk.management,jdk.net,jdk.unsupported,jdk.unsupported.desktop,jdk.zipfs"
& $jlinkExe --add-modules $modules --strip-debug --no-header-files --no-man-pages --output $jreOut
if ($LASTEXITCODE -ne 0) { throw "jlink failed ($LASTEXITCODE)" }
if (-not (Test-Path (Join-Path $jreOut "bin\javaw.exe"))) {
    throw "jlink output missing bin\javaw.exe"
}

# 6. Mandatory privacy & cleanliness audit before MSI packaging
$topDirs = (Get-ChildItem $stageDir -Directory | Select-Object -ExpandProperty Name | Sort-Object) -join ","
if ($topDirs -ne "bin,jre,webUI") { throw "Unexpected stage top dirs: $topDirs" }
$topFiles = (Get-ChildItem $stageDir -File | Select-Object -ExpandProperty Name | Sort-Object) -join ","
if ($topFiles -ne "BetterOrange.ico,BetterSuwayomi.exe") { throw "Unexpected stage top files: $topFiles" }
$desktopItems = Get-ChildItem $stageDir -Recurse -Directory | Where-Object { $_.Name -eq "Desktop" }
if ($desktopItems) { throw "Desktop folder must not exist in MSI stage" }
$forbidden = Get-ChildItem $stageDir -Recurse -Force | Where-Object {
    $_.Name -match '\.(db|conf|bak|apk|dex)$|rollback|cookie'
}
if ($forbidden) { throw "Forbidden files found in MSI stage: $($forbidden.FullName -join '; ')" }

# 7. Build x64 MSI package via WiX
$outParent = Split-Path -Parent $OutMsi
if (-not [string]::IsNullOrWhiteSpace($outParent)) {
    New-Item -ItemType Directory -Path $outParent -Force | Out-Null
}
if (Test-Path $OutMsi) { Remove-Item $OutMsi -Force }

& $WixExe build -arch x64 -d "ProductVersion=$ProductVersion" -d "SourceDir=$stageDir" -d "Icon=$iconPath" $wxsPath -o $OutMsi
if ($LASTEXITCODE -ne 0) { throw "WiX MSI build failed ($LASTEXITCODE)" }

$msiItem = Get-Item $OutMsi
Write-Host "MSI built successfully: $($msiItem.FullName) ($($msiItem.Length) bytes)"
