[CmdletBinding()]
param([switch]$Fresh)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$windows = $env:OS -eq 'Windows_NT'
$wrapper = Join-Path $root $(if ($windows) { 'gradlew.bat' } else { 'gradlew' })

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
    & (Join-Path $PSScriptRoot 'verify-native.ps1')
    if (-not (Test-Path -LiteralPath $wrapper -PathType Leaf)) {
        throw 'Gradle Wrapper missing. Initialize app + cast-core in Step 07; verification has NOT passed.'
    }
    $tasks = @('assembleDebug', 'testDebugUnitTest', 'lintDebug', ':cast-core:test', '--console=plain')
    if ($env:CI -eq 'true') { $tasks += '--no-daemon' }
    if ($Fresh) { $tasks += @('--rerun-tasks', '--no-build-cache') }
    if ($windows) { & $wrapper @tasks } else { & bash $wrapper @tasks }
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed (exit $LASTEXITCODE)" }
    Assert-ExecutedTests 'app/build/test-results/testDebugUnitTest'
    Assert-ExecutedTests 'cast-core/build/test-results/test'
    Assert-ExecutedTests 'cast-media/build/test-results/testDebugUnitTest'
    $python = (Get-Command python3, python -ErrorAction SilentlyContinue | Where-Object Source | Select-Object -First 1).Source
    if ($windows) { $python = (Get-Command python -ErrorAction Stop).Source }
    & $python (Join-Path $PSScriptRoot 'check-native-apk.py') (Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk')
    if ($LASTEXITCODE) { throw 'Native ABI or 16 KB alignment check failed' }
    Write-Host 'PASS: debug assembly, local unit tests and Android Lint. Device, protocol and release validation are separate.'
} finally {
    Pop-Location
}
