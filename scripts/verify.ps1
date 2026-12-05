[CmdletBinding()]
param(
    [ValidateSet('L1','L2','L3','L4')][string]$Level,
    [ValidateSet('app','cast-core','cast-media','protocol-dlna','protocol-airplay','protocol-xcast','protocol-webcast','playback-realtime','playback-webrtc','sender-android','xcast-wire','webcast-api','sender-domain','protocol-miracast','playback-miracast','miracast-sink','miracast-wire','media-ts','miracast-hdcp-api','miracast-hdcp-software')][string[]]$Module,
    [ValidateNotNullOrEmpty()][string]$Tests,
    [ValidateSet('Standard','System')][string]$Variant = 'Standard',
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
$unitTasks = @{ app = "test${Variant}DebugUnitTest"; 'cast-core' = 'test'; 'cast-media' = 'testDebugUnitTest' }
$modulePaths = @{}
foreach ($moduleScript in (Get-Item "$root/modules/*/*/build.gradle.kts","$root/modules/protocols/*/*/build.gradle.kts")) {
    $name = $moduleScript.Directory.Name
    if ((Test-Path (Join-Path $moduleScript.Directory.FullName 'src/test/java')) -or
        (Test-Path (Join-Path $moduleScript.Directory.FullName 'src/test/kotlin'))) {
        $unitTasks[$name] = if ((Get-Content -Raw -LiteralPath $moduleScript.FullName) -match 'libs\.plugins\.kotlin\.jvm') { 'test' } else { 'testDebugUnitTest' }
        $modulePaths[$name] = $moduleScript.Directory.FullName
    }
}
$unitTasks['sender-android'] = 'testDebugUnitTest'
$modulePaths['sender-android'] = Join-Path $root 'apps/sender-android'
if ($Tests -and ($Level -ne 'L2' -or $Module.Count -ne 1 -or !$unitTasks.ContainsKey($Module[0]))) {
    throw '-Tests selects a Gradle test class or method in one L2 module with JVM tests.'
}

function Assert-ExecutedTests([string]$RelativePath) {
    $dir = if ([IO.Path]::IsPathRooted($RelativePath)) { $RelativePath } else { Join-Path $root $RelativePath }
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) {
        throw "Missing test report directory: $RelativePath"
    }
    $reports = @(Get-ChildItem -LiteralPath $dir -Filter 'TEST-*.xml' -File)
    $executed = 0
    foreach ($report in $reports) {
        [xml]$xml = Get-Content -LiteralPath $report.FullName -Encoding utf8 -Raw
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
        foreach ($flavor in 'Standard','System') {
            $tasks += @(":app:assemble${flavor}Debug", ":app:test${flavor}DebugUnitTest", ":app:lint${flavor}Debug")
        }
        $reports = @($unitTasks.Keys)
        $tasks += @($reports | Where-Object { $unitTasks[$_] -eq 'test' -and $_ -ne 'cast-core' } | ForEach-Object { ":${_}:test" })
        $checkApk = $true
    } else {
        $protocols = @()
        foreach ($name in $Module) {
            $assemble = if ($name -eq 'app') { "assemble${Variant}Debug" } elseif ($unitTasks[$name] -eq 'test') { 'assemble' } else { 'assembleDebug' }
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
            if ($Level -eq 'L3' -and $unitTasks[$name] -ne 'test') {
                $lint = if ($name -eq 'app') { "lint${Variant}Debug" } else { 'lintDebug' }
                $tasks += ":${name}:$lint"
            }
        }
        if ($protocols.Count -eq 1) { & $native -Protocol $protocols[0] }
        elseif ($protocols.Count -gt 1) { & $native }
        if ($Tests) { $tasks += @('--tests', $Tests) }
        if ($Level -eq 'L3') {
            $tasks += ":app:assemble${Variant}Debug"
            $checkApk = $protocols.Count -gt 0
        }
    }
    Write-Host "[$Level] Gradle: $($tasks -join ' ')"
    $tasks += '--console=plain'
    if ($env:CI -eq 'true') { $tasks += @('--no-daemon', '-PcastoraUnsignedSystemCheck=true') }
    if ($Fresh) { $tasks += @('--rerun-tasks', '--no-build-cache') }
    if ($windows) { & $wrapper @tasks } else { & bash $wrapper @tasks }
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed (exit $LASTEXITCODE)" }
    foreach ($name in $reports) {
        $directory = if ($modulePaths.ContainsKey($name)) { $modulePaths[$name] } else { $name }
        if ($name -eq 'app' -and $Level -eq 'L4') {
            foreach ($flavor in 'Standard','System') { Assert-ExecutedTests "$directory/build/test-results/test${flavor}DebugUnitTest" }
        } else { Assert-ExecutedTests "$directory/build/test-results/$($unitTasks[$name])" }
    }
    if ($checkApk) {
        $python = if ($windows) { 'python' } else { 'python3' }
        $variants = if ($Level -eq 'L4') { 'standard','system' } else { $Variant.ToLowerInvariant() }
        foreach ($flavor in $variants) {
            $out = Join-Path $root "app/build/outputs/apk/$flavor/debug"
            $metadata = Get-Content -Raw -LiteralPath (Join-Path $out 'output-metadata.json') | ConvertFrom-Json
            & $python (Join-Path $PSScriptRoot 'check-native-apk.py') (Join-Path $out $metadata.elements[0].outputFile) --variant $flavor
            if ($LASTEXITCODE) { throw "Native ABI or 16 KB alignment check failed for $flavor" }
        }
        if ($Level -eq 'L4') {
            & $python (Join-Path $PSScriptRoot 'check-native-apk.py') (Join-Path $root 'apps/sender-android/build/outputs/apk/debug/sender-android-debug.apk') --sender
            if ($LASTEXITCODE) { throw 'Sender ABI or 16 KB alignment check failed' }
        }
    }
    Write-Host "PASS [$Level]: requested build checks completed. Device and release acceptance are separate."
} finally {
    Pop-Location
}
