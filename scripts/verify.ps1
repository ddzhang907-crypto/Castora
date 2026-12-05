[CmdletBinding()]
param(
    [ValidateSet('L1','L2','L3','L4')][string]$Level,
    [ValidateSet('app','cast-core','cast-media','protocol-dlna','protocol-airplay')][string[]]$Module,
    [ValidateNotNullOrEmpty()][string]$Tests,
    [switch]$Fresh
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$windows = $env:OS -eq 'Windows_NT'
$wrapper = Join-Path $root $(if ($windows) { 'gradlew.bat' } else { 'gradlew' })

if (!$Level) {
    $Level = if ($Fresh -or $env:CI -eq 'true') { 'L4' } else { 'L1' }
}
if ($Level -eq 'L4' -and ($Module -or $Tests)) { throw 'L4 always runs the complete gate. Omit -Module and -Tests.' }
if (!$Module) { $Module = @('app') }
$Module = @($Module | ForEach-Object { $_.ToLowerInvariant() } | Select-Object -Unique)
$unitTasks = @{ app = 'testDebugUnitTest'; 'cast-core' = 'test'; 'cast-media' = 'testDebugUnitTest' }
if ($Tests -and ($Level -ne 'L2' -or $Module.Count -ne 1 -or !$unitTasks.ContainsKey($Module[0]))) {
    throw '-Tests selects a Gradle test class or method in one L2 module with JVM tests (app, cast-core, cast-media).'
}

function Assert-ExecutedTests([string]$RelativePath) {
    $dir = Join-Path $root $RelativePath
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        throw "Missing test report directory: $RelativePath"
    }
    $reports = @(Get-ChildItem -LiteralPath $dir -Filter 'TEST-*.xml' -File)
    $executed = 0
    foreach ($report in $reports) {
        [xml]$xml = Get-Content -LiteralPath $report.FullName -Raw
        $suite = $xml.testsuite
        if ($null -eq $suite) { throw "Invalid JUnit report: $($report.FullName)" }
        if ([int]$suite.failures -gt 0 -or [int]$suite.errors -gt 0) {
            throw "Failing tests in report: $($report.FullName)"
        }
        $executed += [int]$suite.tests - [int]$suite.skipped
    }
    if ($executed -lt 1) { throw "No non-skipped tests reported: $RelativePath" }
    Write-Host "TEST REPORT OK: $RelativePath ($executed non-skipped tests, including valid cached results)"
}

Push-Location -LiteralPath $root
try {
    if (-not (Test-Path -LiteralPath $wrapper -PathType Leaf)) {
        throw "Gradle Wrapper missing: $wrapper"
    }
    $native = Join-Path $PSScriptRoot 'verify-native.ps1'
    $reports = @()
    $tasks = @()
    $checkApk = $false
    if ($Level -eq 'L4') {
        & $native
        $tasks = @('assembleDebug', 'testDebugUnitTest', 'lintDebug', ':cast-core:test')
        $reports = @($unitTasks.Keys)
        $checkApk = $true
    } else {
        $protocols = @()
        foreach ($name in $Module) {
            $assemble = if ($name -eq 'cast-core') { 'assemble' } else { 'assembleDebug' }
            if ($Level -eq 'L1') {
                $tasks += ":${name}:$assemble"
                continue
            }
            if ($unitTasks.ContainsKey($name)) {
                $tasks += ":${name}:$($unitTasks[$name])"
                $reports += $name
            } else {
                $protocols += $name.Substring('protocol-'.Length)
                $tasks += ":${name}:$assemble"
            }
            if ($Level -eq 'L3' -and $name -ne 'cast-core') { $tasks += ":${name}:lintDebug" }
        }
        if ($protocols.Count -eq 1) { & $native -Protocol $protocols[0] }
        elseif ($protocols.Count -gt 1) { & $native }
        if ($Tests) { $tasks += @('--tests', $Tests) }
        if ($Level -eq 'L3') {
            $tasks += ':app:assembleDebug'
            $checkApk = $protocols.Count -gt 0
        }
    }
    Write-Host "[$Level] Gradle: $($tasks -join ' ')"
    $tasks += '--console=plain'
    if ($env:CI -eq 'true') { $tasks += '--no-daemon' }
    if ($Fresh) { $tasks += @('--rerun-tasks', '--no-build-cache') }
    if ($windows) { & $wrapper @tasks } else { & bash $wrapper @tasks }
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed (exit $LASTEXITCODE)" }
    foreach ($name in $reports) { Assert-ExecutedTests "$name/build/test-results/$($unitTasks[$name])" }
    if ($checkApk) {
        $python = if ($windows) { 'python' } else { 'python3' }
        & $python (Join-Path $PSScriptRoot 'check-native-apk.py') (Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk')
        if ($LASTEXITCODE) { throw 'Native ABI or 16 KB alignment check failed' }
    }
    Write-Host "PASS [$Level]: requested build checks completed. Device and release acceptance are separate."
} finally {
    Pop-Location
}
