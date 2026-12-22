$exe = Join-Path $PSScriptRoot 'bin\registration_relay.exe'
$p = Get-Process registration_relay -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe }
if ($p) { $p | Stop-Process; Write-Output 'Bridge stopped' } else { Write-Output 'Bridge was not running' }
