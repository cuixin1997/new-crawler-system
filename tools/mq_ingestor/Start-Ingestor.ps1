param([string]$Python = '', [switch]$Demo)
$ErrorActionPreference = 'Stop'
if (-not $Python) {
    $localPython = Join-Path $PSScriptRoot '.venv/Scripts/python.exe'
    $Python = if (Test-Path -LiteralPath $localPython) { $localPython } else { 'python' }
}
$entry = Join-Path $PSScriptRoot 'main.py'
$arguments = @($entry)
if ($Demo) { $arguments += '--demo' }
& $Python @arguments
