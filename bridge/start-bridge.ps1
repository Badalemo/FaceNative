# Starts the FaceNative bridge on 127.0.0.1 only. It is not public until the Funnel is on.
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$run = Join-Path $root 'run'
$exe = Join-Path $root 'bin\registration_relay.exe'
$secretFile = Join-Path $run 'secret.dpapi'
New-Item -ItemType Directory -Force $run | Out-Null

$running = Get-Process registration_relay -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe }
if ($running) { Write-Output "Already running (PID $($running.Id))"; exit 0 }
if (Get-NetTCPConnection -State Listen -LocalPort 8000, 5000 -ErrorAction SilentlyContinue) {
    throw 'Port 8000 or 5000 is in use by another program.'
}

Add-Type -AssemblyName System.Security
$scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
if (Test-Path $secretFile) {
    $bytes = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($secretFile), $null, $scope)
} else {
    # Keep this file. A new secret makes the iPhone's saved code invalid.
    $bytes = New-Object byte[] 32
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes); $rng.Dispose()
    [IO.File]::WriteAllBytes($secretFile, [Security.Cryptography.ProtectedData]::Protect($bytes, $null, $scope))
}

try {
    $env:REGISTRATION_RELAY_SECRET = [Convert]::ToBase64String($bytes)
    $env:REGISTRATION_RELAY_LISTEN = '127.0.0.1:8000'
    $env:REGISTRATION_RELAY_METRICS_LISTEN = '127.0.0.1:5000'
    $p = Start-Process $exe -WindowStyle Hidden -PassThru `
        -RedirectStandardError (Join-Path $run 'bridge.log') -RedirectStandardOutput (Join-Path $run 'bridge.out.log')
} finally {
    Remove-Item Env:REGISTRATION_RELAY_SECRET -ErrorAction SilentlyContinue
}

for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Milliseconds 250
    if ($p.HasExited) { throw 'The bridge stopped. See run\bridge.log.' }
    try {
        if ((Invoke-WebRequest http://127.0.0.1:8000/health -UseBasicParsing -TimeoutSec 2).StatusCode -eq 204) {
            Write-Output "Bridge running (PID $($p.Id)) on 127.0.0.1:8000"; exit 0
        }
    } catch { }
}
throw 'The bridge did not answer its health check.'
