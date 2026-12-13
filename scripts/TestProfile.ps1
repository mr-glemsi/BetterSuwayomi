# Run with PowerShell 7 from the BetterSuwayomi checkout. Both original profiles stay untouched.
[CmdletBinding()]
param(
    [ValidateSet('Start','Backup','Restore','Stop')] [string]$Action = 'Start',
    [ValidateSet('Project','Desktop')] [string]$Seed = 'Desktop',
    [ValidatePattern('^[a-zA-Z0-9_-]+$')] [string]$Profile,
    [ValidatePattern('^[a-zA-Z0-9_-]+$')] [string]$Snapshot
)
$ErrorActionPreference = 'Stop'
$root = Split-Path (Split-Path $PSScriptRoot)
if (!$Profile) { $Profile = $Seed }
$data = Join-Path $root ".test-profiles/$Profile"
$archive = Join-Path $root '.test-backups'
$stop = Join-Path $data 'stop.request'
$lockPath = Join-Path $data 'running.lock'

if ($Action -eq 'Stop') {
    if (!(Test-Path -LiteralPath $lockPath)) {
        Write-Output "Profile '$Profile' is not running."
        return
    }
    $isLocked = $false
    try {
        $probe = [IO.File]::Open($lockPath, 'Open', 'ReadWrite', 'None')
        $probe.Dispose()
    } catch [IO.IOException] {
        $isLocked = $true
    }
    if ($isLocked) {
        Set-Content -LiteralPath $stop -Value 'stop'
        Write-Output "Stop requested for '$Profile'."
    } else {
        Remove-Item -LiteralPath $lockPath -Force -ErrorAction SilentlyContinue
        Write-Output "Profile '$Profile' was not running (removed stale lock)."
    }
    return
}

function Upsert-ConfKey([string]$Content, [string]$Key, [string]$Value) {
    $pattern = "(?m)^[ \t]*server\.$([regex]::Escape($Key))[ \t]*=[ \t]*[^#\r\n]*"
    if ([regex]::IsMatch($Content, $pattern)) {
        return [regex]::Replace($Content, $pattern, "server.$Key = $Value")
    }
    $nl = if ($Content.Contains("`r`n")) { "`r`n" } else { "`n" }
    if ($Content.Length -gt 0 -and !$Content.EndsWith("`n") -and !$Content.EndsWith("`r")) {
        $Content += $nl
    }
    return $Content + "server.$Key = $Value$nl"
}

function Copy-OfflineProfile([string]$Source, [string]$Destination) {
    if (Test-Path -LiteralPath $Destination) { throw "Destination exists. Choose a new name: $Destination" }
    $config = Get-Content -Raw -LiteralPath "$Source/server.conf"
    if ($config -notmatch '(?m)^server\.databaseType\s*=\s*"?H2\b') { throw 'Only local H2 databases are supported.' }
    $db = [IO.File]::Open("$Source/database.mv.db", 'Open', 'Read', 'None')
    $tmp = "$Destination.partial-$([guid]::NewGuid())"
    try {
        New-Item -ItemType Directory -Path $tmp | Out-Null
        $out = [IO.File]::Create("$tmp/database.mv.db")
        try { $db.CopyTo($out) } finally { $out.Dispose() }
        foreach ($folder in 'extensions', 'local', 'settings', 'android-compat') {
            if (Test-Path "$Source/$folder") {
                Copy-Item -LiteralPath "$Source/$folder" -Destination $tmp -Recurse
            }
        }
        $options = @{
            ip = '"127.0.0.1"'
            port = '14567'
            initialOpenInBrowserEnabled = 'false'
            systemTrayEnabled = 'false'
            webUIEnabled = 'false'
            kcefEnabled = 'false'
            globalUpdateInterval = '0.0'
            webUIUpdateCheckInterval = '0.0'
            downloadsPath = '""'
            backupPath = '""'
            localSourcePath = '""'
            syncYomiEnabled = 'false'
        }
        foreach ($key in $options.Keys) {
            $config = Upsert-ConfKey $config $key $options[$key]
        }
        Set-Content -LiteralPath "$tmp/server.conf" -Value $config -Encoding utf8
        [IO.Directory]::Move($tmp, $Destination)
        Write-Output "Created $Destination"
    } catch {
        if (Test-Path -LiteralPath $tmp) {
            Remove-Item -LiteralPath $tmp -Recurse -Force -ErrorAction SilentlyContinue
        }
        throw
    } finally {
        $db.Dispose()
    }
}

if ($Action -eq 'Restore') {
    if (!$Snapshot) { throw 'Specify -Snapshot and a new -Profile.' }
    Copy-OfflineProfile "$archive/$Snapshot" $data
    return
}
if (!(Test-Path $data)) {
    if ($Action -ne 'Start') { throw 'Profile does not exist.' }
    $origin = if ($Seed -eq 'Project') { "$root/.dev-data" } else { "$archive/desktop-127" }
    Copy-OfflineProfile $origin $data
}

$java = $null
$vite = $null
$lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None')
try {
    if ($Action -eq 'Backup') {
        if (!$Snapshot) { $Snapshot = "$Profile-$(Get-Date -Format yyyyMMdd-HHmmss)" }
        Copy-OfflineProfile $data "$archive/$Snapshot"
        return
    }
    if (!(Test-Path "$data/database.mv.db")) { throw 'Missing database. Restore a snapshot into a new profile.' }
    if (Test-Path $stop) { Clear-Content -LiteralPath $stop }
    $server = Join-Path $root 'server/server/build'
    $ui = Join-Path $root 'webui'
    $jar = "$server/libs/server-1.0.jar"
    if (!(Test-Path $jar) -or !(Test-Path "$server/install/server/lib") -or !(Test-Path "$ui/node_modules/vite/bin/vite.js")) {
        throw 'Build the server distribution and install WebUI dependencies first.'
    }
    if ([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners().Where({ $_.Port -in 14567, 13000 })) {
        throw 'Port 14567 or 13000 is already in use.'
    }
    $config = Get-Content -Raw "$data/server.conf"
    $config = Upsert-ConfKey $config 'port' '14567'
    Set-Content "$data/server.conf" -Value $config.TrimEnd() -Encoding utf8
    $env:VITE_SERVER_URL_DEFAULT = 'http://127.0.0.1:14567'
    $env:PORT = '13000'
    $env:RAYON_NUM_THREADS = '1'
    $env:GOMAXPROCS = '1'
    $env:UV_THREADPOOL_SIZE = '1'
    $javaArgs = @('-Xms64m', '-Xmx4G', '-XX:ActiveProcessorCount=2', '-XX:+UseSerialGC',
        ('"-Dsuwayomi.tachidesk.config.server.rootDir={0}"' -f $data), '-cp', ('"{0};{1}/install/server/lib/*"' -f $jar, $server),
        ('"{0}/ProfileServer.java"' -f $PSScriptRoot), ('"{0}/.test-profiles"' -f $root))
    $java = Start-Process java -ArgumentList $javaArgs -WindowStyle Hidden -PassThru -RedirectStandardOutput "$data/server.log" -RedirectStandardError "$data/server.err"
    try { if (!$java.HasExited) { $java.PriorityClass = 'BelowNormal' } } catch {}
    Start-Sleep -Seconds 3
    if ($java.HasExited) { throw "Check $data/server.log" }
    $nodeArgs = '--max-old-space-size=640 --v8-pool-size=1 node_modules/vite/bin/vite.js --host localhost --port 13000 --strictPort'
    $vite = Start-Process node -WorkingDirectory $ui -ArgumentList $nodeArgs -WindowStyle Hidden -PassThru -RedirectStandardOutput "$data/vite.log" -RedirectStandardError "$data/vite.err"
    try { if (!$vite.HasExited) { $vite.PriorityClass = 'BelowNormal' } } catch {}
    Write-Output "http://localhost:13000/library - $data"
    $busy = 0
    while (!$java.HasExited -and !$vite.HasExited) {
        if ((Test-Path $stop) -and (Get-Item $stop).Length) { break }
        $memory = Get-CimInstance Win32_OperatingSystem
        $cpu = (Get-CimInstance Win32_PerfFormattedData_PerfOS_Processor -Filter "Name='_Total'").PercentProcessorTime
        $busy = if ($cpu -gt 82) { $busy + 1 } else { 0 }
        if ($memory.FreePhysicalMemory -lt 2621440 -or $busy -ge 3) { Write-Warning 'Stopping due to system load.'; break }
        Start-Sleep -Seconds 1
    }
} finally {
    if ($vite -and !$vite.HasExited) {
        try {
            $vite.Kill($true)
        } catch {
            try { taskkill /PID $vite.Id /T /F | Out-Null } catch {}
        }
        try { $vite.WaitForExit(3000) | Out-Null } catch {}
    }
    if ($java -and !$java.HasExited) {
        Set-Content -LiteralPath $stop -Value 'stop'
        if (!$java.WaitForExit(12000)) {
            Write-Warning 'Server did not exit cleanly within 12s; forcing termination.'
            try { $java.Kill() } catch {}
            try { $java.WaitForExit(3000) | Out-Null } catch {}
        }
    }
    $lock.Dispose()
    Remove-Item -LiteralPath $lockPath -Force -ErrorAction SilentlyContinue
}
