param(
    [string]$ProductVersion = "1.0.0.0",
    [string]$WebUiBuildDir = "",
    [string]$ServerJarPath = "",
    [string]$LauncherJarPath = "",
    [string]$ElectronDir = "",
    [string]$ElectronVersion = "37.2.5",
    [string]$WorkDir = "",
    [string]$OutMsi = "",
    [string]$WixExe = "wix",
    [string]$JdkHome = "C:\Program Files\Zulu\zulu-25"
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$serverRoot = (Resolve-Path (Join-Path $scriptDir "..\..")).Path

if ([string]::IsNullOrWhiteSpace($WebUiBuildDir)) {
    $WebUiBuildDir = (Resolve-Path (Join-Path $serverRoot "..\webui\build")).Path
}
if ([string]::IsNullOrWhiteSpace($LauncherJarPath)) {
    $LauncherJarPath = Join-Path $serverRoot "launcher\build\BetterSuwayomi-Launcher.jar"
}
if ([string]::IsNullOrWhiteSpace($ServerJarPath)) {
    $candidateJar = Get-ChildItem (Join-Path $serverRoot "server\build") -File -Filter "Suwayomi-Server-*.jar" |
        Where-Object { $_.Name -notmatch '-(plain|sources|javadoc)\.jar$' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($null -eq $candidateJar) {
        throw "No server shadowJar found under $serverRoot\server\build"
    }
    $ServerJarPath = $candidateJar.FullName
}
if ([string]::IsNullOrWhiteSpace($WorkDir)) {
    $WorkDir = Join-Path $env:TEMP "BetterSuwayomi-msi-work"
}
if ([string]::IsNullOrWhiteSpace($OutMsi)) {
    $OutMsi = Join-Path $WorkDir "BetterSuwayomi-v$ProductVersion-win-x64.msi"
}

$cscExe = "C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
$jlinkExe = Join-Path $JdkHome "bin\jlink.exe"
$iconPath = Join-Path $scriptDir "BetterOrange.ico"
$shimCs = Join-Path $scriptDir "LauncherShim.cs"
$wxsPath = Join-Path $scriptDir "BetterSuwayomi-x64.wxs"

foreach ($required in @($cscExe, $jlinkExe, $iconPath, $shimCs, $wxsPath, $LauncherJarPath, $ServerJarPath)) {
    if (-not (Test-Path $required)) {
        throw "Required build input missing: $required"
    }
}
if (-not (Test-Path (Join-Path $WebUiBuildDir "index.html"))) {
    throw "Clean WebUI build missing index.html at: $WebUiBuildDir"
}

$stageDir = Join-Path $WorkDir "stage"
if (Test-Path $stageDir) {
    Remove-Item $stageDir -Recurse -Force
}
New-Item -ItemType Directory -Path (Join-Path $stageDir "bin"), (Join-Path $stageDir "electron"), (Join-Path $stageDir "webUI") -Force | Out-Null

# 0. Resolve Electron runtime (explicit path or cached official v$ElectronVersion)
if ([string]::IsNullOrWhiteSpace($ElectronDir) -or -not (Test-Path (Join-Path $ElectronDir "electron.exe"))) {
    $cacheDir = Join-Path $env:LOCALAPPDATA "BetterSuwayomi-build-cache\electron-v$ElectronVersion-win32-x64"
    if (-not (Test-Path (Join-Path $cacheDir "electron.exe"))) {
        $zipPath = Join-Path $WorkDir "electron-v$ElectronVersion-win32-x64.zip"
        New-Item -ItemType Directory -Path $WorkDir -Force | Out-Null
        $url = "https://github.com/electron/electron/releases/download/v$ElectronVersion/electron-v$ElectronVersion-win32-x64.zip"
        Write-Host "Downloading Electron v$ElectronVersion from $url ..."
        Invoke-WebRequest -Uri $url -OutFile $zipPath -UseBasicParsing
        if (Test-Path $cacheDir) { Remove-Item $cacheDir -Recurse -Force }
        New-Item -ItemType Directory -Path $cacheDir -Force | Out-Null
        Expand-Archive -Path $zipPath -DestinationPath $cacheDir -Force
    }
    $ElectronDir = $cacheDir
}
if (-not (Test-Path (Join-Path $ElectronDir "electron.exe"))) {
    throw "Electron runtime missing electron.exe at: $ElectronDir"
}

# 1. Compile minimal silent native EXE shim directly into clean staging
$exeOut = Join-Path $stageDir "BetterSuwayomi.exe"
& $cscExe /nologo /target:winexe /platform:x64 /optimize+ "/win32icon:$iconPath" "/out:$exeOut" $shimCs
if ($LASTEXITCODE -ne 0) { throw "LauncherShim.cs compilation failed ($LASTEXITCODE)" }
Copy-Item $iconPath -Destination (Join-Path $stageDir "BetterOrange.ico") -Force

# 2. Copy clean BetterSuwayomi-Launcher.jar and BetterSuwayomi-Server.jar
Copy-Item $LauncherJarPath -Destination (Join-Path $stageDir "BetterSuwayomi-Launcher.jar") -Force
Copy-Item $ServerJarPath -Destination (Join-Path $stageDir "bin\BetterSuwayomi-Server.jar") -Force

# 3. Copy clean WebUI build
Copy-Item (Join-Path $WebUiBuildDir "*") -Destination (Join-Path $stageDir "webUI") -Recurse -Force

# 3.5 Copy Electron runtime
Copy-Item (Join-Path $ElectronDir "*") -Destination (Join-Path $stageDir "electron") -Recurse -Force
if (-not (Test-Path (Join-Path $stageDir "electron\electron.exe"))) {
    throw "Stage electron missing electron.exe"
}

# 4. Build stripped Zulu JRE runtime via jlink
$jreOut = Join-Path $stageDir "jre"
$modules = "java.base,java.compiler,java.datatransfer,java.xml,java.prefs,java.desktop,java.instrument,java.logging,java.management,java.security.sasl,java.naming,java.rmi,java.management.rmi,java.net.http,java.scripting,java.security.jgss,java.transaction.xa,java.sql,java.sql.rowset,java.xml.crypto,java.se,jdk.accessibility,jdk.internal.jvmstat,jdk.attach,jdk.charsets,jdk.crypto.ec,jdk.crypto.mscapi,jdk.jdwp.agent,jdk.jdi,jdk.localedata,jdk.management,jdk.net,jdk.unsupported,jdk.unsupported.desktop,jdk.zipfs"
& $jlinkExe --add-modules $modules --strip-debug --no-header-files --no-man-pages --output $jreOut
if ($LASTEXITCODE -ne 0) { throw "jlink failed ($LASTEXITCODE)" }
if (-not (Test-Path (Join-Path $jreOut "bin\javaw.exe"))) {
    throw "jlink output missing bin\javaw.exe"
}

# 5. Mandatory privacy & cleanliness audit before MSI packaging
$topDirs = (Get-ChildItem $stageDir -Directory | Select-Object -ExpandProperty Name | Sort-Object) -join ","
if ($topDirs -ne "bin,electron,jre,webUI") { throw "Unexpected stage top dirs: $topDirs" }
$topFiles = Get-ChildItem $stageDir -File | Select-Object -ExpandProperty Name
$expectedTop = @("BetterOrange.ico", "BetterSuwayomi-Launcher.jar", "BetterSuwayomi.exe")
if ($topFiles.Count -ne $expectedTop.Count -or ($topFiles | Where-Object { $_ -notin $expectedTop })) {
    throw "Unexpected stage top files: $($topFiles -join ',')"
}
$desktopItems = Get-ChildItem $stageDir -Recurse -Directory | Where-Object { $_.Name -eq "Desktop" }
if ($desktopItems) { throw "Desktop folder must not exist in MSI stage" }
$forbidden = Get-ChildItem $stageDir -Recurse -Force | Where-Object {
    $_.Name -match '\.(db|conf|bak|apk|dex)$|rollback|cookie'
}
if ($forbidden) { throw "Forbidden files found in MSI stage: $($forbidden.FullName -join '; ')" }

# 6. Build x64 MSI package via WiX
$outParent = Split-Path -Parent $OutMsi
if (-not [string]::IsNullOrWhiteSpace($outParent)) {
    New-Item -ItemType Directory -Path $outParent -Force | Out-Null
}
if (Test-Path $OutMsi) { Remove-Item $OutMsi -Force }

& $WixExe build -arch x64 -d "ProductVersion=$ProductVersion" -d "SourceDir=$stageDir" -d "Icon=$iconPath" $wxsPath -o $OutMsi
if ($LASTEXITCODE -ne 0) { throw "WiX MSI build failed ($LASTEXITCODE)" }

$msiItem = Get-Item $OutMsi
Write-Host "MSI built successfully: $($msiItem.FullName) ($($msiItem.Length) bytes)"
