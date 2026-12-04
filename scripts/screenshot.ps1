[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9][A-Za-z0-9_-]{0,79}$')]
    [string]$Name,
    [string]$Serial
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$command = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
$adb = if ($command) { $command.Source } else { $null }
if (-not $adb) {
    $exe = if ($env:OS -eq 'Windows_NT') { 'adb.exe' } else { 'adb' }
    $sdkPaths = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)
    if ($env:LOCALAPPDATA) { $sdkPaths += (Join-Path $env:LOCALAPPDATA 'Android/Sdk') }
    foreach ($sdk in $sdkPaths) {
        if (-not $sdk) { continue }
        $candidate = Join-Path $sdk "platform-tools/$exe"
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { $adb = $candidate; break }
    }
}
if (-not $adb) { throw 'ADB not found. Install Android SDK Platform-Tools and configure PATH or ANDROID_HOME.' }
$deviceArgs = @()
if ($Serial) { $deviceArgs = @('-s', $Serial) }
$device = & $adb @deviceArgs get-state
if ($LASTEXITCODE -ne 0 -or "$device".Trim() -ne 'device') {
    throw 'No uniquely selected authorized device. Run adb devices -l and provide -Serial if necessary.'
}
$folder = Join-Path $root 'build/harness/screenshots'
New-Item -ItemType Directory -Path $folder -Force | Out-Null
$id = [Guid]::NewGuid().ToString('N')
$timestamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
$remote = "/data/local/tmp/castora-$id.png"
$local = Join-Path $folder "$timestamp-$Name-$($id.Substring(0,8)).png"
$success = $false
try {
    & $adb @deviceArgs shell screencap -p $remote
    if ($LASTEXITCODE -ne 0) { throw 'Device screencap failed.' }
    & $adb @deviceArgs pull $remote $local
    if ($LASTEXITCODE -ne 0) { throw 'ADB pull failed.' }
    $bytes = [System.IO.File]::ReadAllBytes($local)
    if ($bytes.Length -lt 24 -or [BitConverter]::ToString($bytes, 0, 8) -ne '89-50-4E-47-0D-0A-1A-0A') {
        throw 'Screenshot is not a valid PNG header.'
    }
    $success = $true
    Write-Host "Screenshot saved: $local"
    Write-Output $local
} finally {
    try {
        & $adb @deviceArgs shell rm -f $remote | Out-Null
        if ($LASTEXITCODE -ne 0) { Write-Warning "Could not remove device temporary screenshot: $remote" }
    } catch { Write-Warning "Could not remove device temporary screenshot: $remote" }
    if (-not $success -and (Test-Path -LiteralPath $local -PathType Leaf)) { Remove-Item -LiteralPath $local -Force }
}
