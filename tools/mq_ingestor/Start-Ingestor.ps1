param([string]$Python = '', [switch]$Demo, [switch]$Generic)
$ErrorActionPreference = 'Stop'
if (-not $Python) {
    $localPython = Join-Path $PSScriptRoot '.venv/Scripts/python.exe'
    $Python = if (Test-Path -LiteralPath $localPython) { $localPython } else { 'python' }
}
$entry = Join-Path $PSScriptRoot 'main.py'
$arguments = @($entry)
if ($Demo) { $arguments += '--demo' }
if ($Generic) { $arguments += '--generic' }
& $Python @arguments
