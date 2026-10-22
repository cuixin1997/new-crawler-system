param(
    [ValidateRange(1, 65535)][int]$Port = 8080,
    [ValidateRange(1, 65535)][int]$WsPort = 8081
)

$ErrorActionPreference = 'Stop'
if ($Port -eq $WsPort) { throw 'HTTP and WebSocket ports must differ.' }
$backendRoot = $PSScriptRoot
$javaExe = (Get-Command java -ErrorAction Stop).Source
if (-not (Test-Path -LiteralPath (Join-Path $backendRoot 'out/App.class'))) {
    throw 'Compiled backend is missing. Compile with run.bat first.'
}

function Get-BackendProcess {
    $listeners = @(Get-NetTCPConnection -LocalPort $Port, $WsPort -State Listen -ErrorAction SilentlyContinue)
    if ($listeners.Count -eq 0) { return $null }
    $owners = @($listeners.OwningProcess | Sort-Object -Unique)
    $ports = @($listeners.LocalPort | Sort-Object -Unique)
    if ($owners.Count -ne 1 -or $ports.Count -ne 2) { throw 'Ports are already partially occupied.' }
    $process = Get-CimInstance Win32_Process -Filter ('ProcessId=' + $owners[0])
    if ($process.ExecutablePath -ne $javaExe -or $process.CommandLine.Trim() -notmatch ('\s-cp out App ' + $Port + ' ' + $WsPort + '$')) {
        throw 'Requested ports belong to another process; nothing was stopped.'
    }
    return $process.ProcessId
}

$existingProcess = Get-BackendProcess
$logDir = Join-Path $backendRoot 'out/background-service'
if ($null -eq $existingProcess) {
    New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    # Explorer brokers this hidden launch, outside the calling terminal's process lifetime.
    # Single-quoted PowerShell paths are escaped before UTF-16 encoding, with no shell interpolation.
    $escapePath = { param($value) "'" + $value.Replace("'", "''") + "'" }
    $launch = 'Start-Process -FilePath ' + (& $escapePath $javaExe) +
        ' -ArgumentList ' + "'-Dfile.encoding=UTF-8','-Dsun.stdout.encoding=UTF-8','-Dsun.stderr.encoding=UTF-8','-cp','out','App','$Port','$WsPort'" +
        ' -WorkingDirectory ' + (& $escapePath $backendRoot) + ' -WindowStyle Hidden' +
        ' -RedirectStandardOutput ' + (& $escapePath (Join-Path $logDir 'stdout.log')) +
        ' -RedirectStandardError ' + (& $escapePath (Join-Path $logDir 'stderr.log'))
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($launch))
    $powershellExe = Join-Path $env:WINDIR 'System32/WindowsPowerShell/v1.0/powershell.exe'
    $shellApp = New-Object -ComObject Shell.Application
    $shellApp.ShellExecute($powershellExe, ('-NoProfile -NonInteractive -EncodedCommand ' + $encoded), $backendRoot, 'open', 0)
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    do {
        Start-Sleep -Milliseconds 250
        # HTTP may bind before WS; partial readiness is allowed only while this launch is starting.
        $listeners = @(Get-NetTCPConnection -LocalPort $Port, $WsPort -State Listen -ErrorAction SilentlyContinue)
        if (@($listeners.LocalPort | Sort-Object -Unique).Count -eq 2) { break }
    } while ([DateTime]::UtcNow -lt $deadline)
    $processId = Get-BackendProcess
    if ($null -eq $processId) { throw ('Backend did not start. Inspect ' + $logDir) }
} else {
    $processId = $existingProcess
}

# Owning both ports precedes schema initialization; 503 is an intentional startup
# response, not a failed launch. Wait for application readiness independently.
$readyDeadline = [DateTime]::UtcNow.AddSeconds(30)
$httpReady = $false
do {
    $request = [Net.HttpWebRequest]::Create('http://127.0.0.1:' + $Port + '/docs')
    $request.Proxy = $null
    $request.Timeout = 2000
    try {
        $response = $request.GetResponse()
        try {
            $response.GetResponseStream().CopyTo([IO.Stream]::Null)
            $httpReady = ($response.StatusCode -eq [Net.HttpStatusCode]::OK)
        } finally { $response.Dispose() }
    } catch [Net.WebException] {
        if ($null -ne $_.Exception.Response) {
            $status = $_.Exception.Response.StatusCode
            $_.Exception.Response.Dispose()
            if ($status -ne [Net.HttpStatusCode]::ServiceUnavailable) { throw }
        }
    }
    if ($httpReady) { break }
    if ([DateTime]::UtcNow -ge $readyDeadline) { throw ('Backend did not become HTTP ready. Inspect ' + $logDir) }
    Start-Sleep -Milliseconds 250
} while (-not $httpReady)
@{ processId = $processId; httpPort = $Port; wsPort = $WsPort; alreadyRunning = ($null -ne $existingProcess); httpReady = $true } | ConvertTo-Json -Compress
