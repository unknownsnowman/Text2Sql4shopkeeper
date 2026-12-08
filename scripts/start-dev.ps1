[CmdletBinding()]
param(
    [switch]$Check,
    [ValidateRange(10, 900)]
    [int]$StartupTimeoutSeconds = 180
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$frontendRoot = Join-Path $projectRoot 'frontend'
$dotenv = Join-Path $projectRoot '.env'
$services = [ordered]@{}
$savedEnvironment = @{}
$processJob = $null

function Test-AgentSetting {
    param([string]$Name)
    $value = [Environment]::GetEnvironmentVariable($Name, 'Process')
    if (-not [string]::IsNullOrWhiteSpace($value)) {
        return $true
    }
    return (Test-Path -LiteralPath $dotenv) -and
        (Select-String -LiteralPath $dotenv -Pattern ('^\s*(?:export\s+)?' + $Name + '\s*=\s*[^#\s]') -Quiet)
}

function Set-LaunchEnvironment {
    param([string]$Name, [string]$Value)
    $savedEnvironment[$Name] = [Environment]::GetEnvironmentVariable($Name, 'Process')
    [Environment]::SetEnvironmentVariable($Name, $Value, 'Process')
}

function New-LocalToken {
    $bytes = New-Object byte[] 32
    $generator = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $generator.GetBytes($bytes)
        return [Convert]::ToBase64String($bytes)
    } finally {
        $generator.Dispose()
    }
}

function Test-LocalPort {
    param([int]$Port)
    $client = [Net.Sockets.TcpClient]::new()
    try {
        return $client.ConnectAsync('127.0.0.1', $Port).Wait(300) -and $client.Connected
    } catch [AggregateException] {
        return $false
    } finally {
        $client.Dispose()
    }
}

function Start-DevService {
    param([string]$Name, [string]$Command, [string]$Directory, [int]$Port)
    $output = Join-Path $logDirectory "$Name.out.log"
    $errors = Join-Path $logDirectory "$Name.err.log"
    $oldOutput = $env:SHOP_DEV_STDOUT
    $oldErrors = $env:SHOP_DEV_STDERR
    try {
        $env:SHOP_DEV_STDOUT = $output
        $env:SHOP_DEV_STDERR = $errors
        $arguments = '/d /s /c "(' + $Command + ') 1>"%SHOP_DEV_STDOUT%" 2>"%SHOP_DEV_STDERR%""'
        $process = $processJob.Start($env:ComSpec, $arguments, $Directory)
    } finally {
        [Environment]::SetEnvironmentVariable('SHOP_DEV_STDOUT', $oldOutput, 'Process')
        [Environment]::SetEnvironmentVariable('SHOP_DEV_STDERR', $oldErrors, 'Process')
    }
    $services[$Name] = @{ Process = $process; Port = $Port; Errors = $errors }
}

$required = @('uv.exe', 'java.exe', 'gradle.bat', 'pnpm.cmd', 'node.exe')
$missing = @($required | Where-Object { -not (Get-Command $_ -ErrorAction SilentlyContinue) })
if ($missing.Count) {
    throw "Missing commands on PATH: $($missing -join ', ')"
}

$agentSettings = @('LLM_MODEL', 'LLM_API_KEY')
$missingSettings = @($agentSettings | Where-Object { -not (Test-AgentSetting $_) })
if ($Check) {
    Write-Host 'Python, Java and frontend launch commands are available.'
    if ($missingSettings.Count) {
        Write-Host "Set in .env or the terminal: $($missingSettings -join ', ')"
    }
    if (-not $env:SHOP_DW_PASSWORD) {
        Write-Host 'The launcher will prompt for the warehouse password.'
    }
    return
}
if ($missingSettings.Count) {
    throw "Set $($missingSettings -join ', ') in $dotenv or the current terminal."
}

$javaPort = 8080
if ($env:SHOP_PORT) {
    $javaPort = [int]$env:SHOP_PORT
}
if ($javaPort -lt 1 -or $javaPort -gt 65535 -or $javaPort -in @(5173, 8000)) {
    throw "SHOP_PORT must be a valid port distinct from Python (8000) and Vite (5173)."
}
foreach ($port in @(8000, $javaPort, 5173)) {
    if (Test-LocalPort $port) {
        throw "Port $port is already in use. Stop the existing service before running this launcher."
    }
}

$logDirectory = Join-Path $projectRoot ("data/local-dev-logs/{0}-{1}" -f (Get-Date -Format 'yyyyMMdd-HHmmss'), $PID)
New-Item -ItemType Directory -Path $logDirectory -Force | Out-Null

try {
    if (-not ('DevProcessJob' -as [type])) {
        Add-Type -Path (Join-Path $PSScriptRoot 'DevProcessJob.cs')
    }
    $processJob = [DevProcessJob]::new()
    if (-not $env:SHOP_AGENT_TOKEN) {
        Set-LaunchEnvironment 'SHOP_AGENT_TOKEN' (New-LocalToken)
    }
    if (-not $env:SHOP_API_TOKEN -and -not $env:SHOP_OIDC_ISSUER) {
        Set-LaunchEnvironment 'SHOP_API_TOKEN' (New-LocalToken)
    }
    if ([string]::IsNullOrWhiteSpace($env:SHOP_DW_USERNAME)) {
        Set-LaunchEnvironment 'SHOP_DW_USERNAME' 'shop_readonly'
    }
    $warehouseUser = $env:SHOP_DW_USERNAME
    Write-Host "Read-only MySQL user: $warehouseUser"
    if (-not $env:SHOP_DW_PASSWORD) {
        $password = Read-Host "MySQL password for $warehouseUser" -AsSecureString
        if ($password.Length -eq 0) {
            throw 'Set SHOP_DW_PASSWORD or enter the read-only MySQL password.'
        }
        Set-LaunchEnvironment 'SHOP_DW_PASSWORD' ([Net.NetworkCredential]::new('', $password).Password)
    }
    if (-not $env:VITE_DEV_PROXY_TARGET) {
        Set-LaunchEnvironment 'VITE_DEV_PROXY_TARGET' "http://127.0.0.1:$javaPort"
    }
    if ($javaPort -ne 8080 -and -not (Test-AgentSetting 'SHOP_USAGE_URL')) {
        Set-LaunchEnvironment 'SHOP_USAGE_URL' "http://127.0.0.1:$javaPort/internal/v1/usage"
    }

    $frontendCommand = 'pnpm.cmd run dev --strictPort'
    if (-not (Test-Path -LiteralPath (Join-Path $frontendRoot 'node_modules/.bin/vite.cmd'))) {
        $frontendCommand = "pnpm.cmd install --frozen-lockfile && $frontendCommand"
    }
    Write-Host "Logs: $logDirectory"
    Start-DevService 'python' 'uv.exe run --locked python -m uvicorn main:app --host 127.0.0.1 --port 8000' $projectRoot 8000
    Start-DevService 'java' 'gradle.bat --no-daemon -p platform bootRun' $projectRoot $javaPort
    Start-DevService 'frontend' $frontendCommand $frontendRoot 5173

    $timer = [Diagnostics.Stopwatch]::StartNew()
    $announced = $false
    $lastPending = ''
    $lastProgressAt = -15
    while ($true) {
        $pending = @()
        foreach ($name in $services.Keys) {
            $service = $services[$name]
            if ($service.Process.HasExited) {
                throw "$name exited with code $($service.Process.ExitCode). See $($service.Errors)."
            }
            if (-not $announced -and -not (Test-LocalPort $service.Port)) {
                $pending += $name
            }
        }
        if (-not $announced) {
            if ($pending.Count -eq 0) {
                Write-Host "Frontend http://127.0.0.1:5173"
                Write-Host "Java http://127.0.0.1:$javaPort  |  Python http://127.0.0.1:8000"
                Write-Host 'Press Ctrl+C to stop all three services.'
                $announced = $true
            } elseif ($timer.Elapsed.TotalSeconds -ge $StartupTimeoutSeconds) {
                throw "Startup timed out while waiting for $($pending -join ', '). See $logDirectory."
            } else {
                $elapsed = [int]$timer.Elapsed.TotalSeconds
                $waiting = $pending -join ', '
                if ($waiting -ne $lastPending -or ($elapsed - $lastProgressAt) -ge 15) {
                    Write-Host "Waiting for $waiting ($elapsed s elapsed)."
                    $lastPending = $waiting
                    $lastProgressAt = $elapsed
                }
            }
        }
        Start-Sleep -Seconds 1
    }
} finally {
    if ($null -ne $processJob) {
        $processJob.Dispose()
    }
    foreach ($service in $services.Values) {
        $service.Process.Dispose()
    }
    foreach ($name in $savedEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process')
    }
}
