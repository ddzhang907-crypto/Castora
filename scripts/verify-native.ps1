[CmdletBinding()]
param([ValidateSet('all','dlna','airplay')][string]$Protocol = 'all')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$cmake = (Get-Command cmake -ErrorAction SilentlyContinue | Select-Object -First 1).Source
if (!$cmake -and $env:ANDROID_HOME) {
    $candidate = Join-Path $env:ANDROID_HOME 'cmake/3.22.1/bin/cmake.exe'
    if (Test-Path -LiteralPath $candidate) { $cmake = $candidate }
}
if (!$cmake) { throw 'Install CMake 3.22+ and a host C++17 compiler.' }
$bin = Split-Path -Parent $cmake
$ctest = Join-Path $bin $(if ($env:OS -eq 'Windows_NT') { 'ctest.exe' } else { 'ctest' })
$build = Join-Path $root 'build/harness/native-host'
$options = @('-S', (Join-Path $root 'native'), '-B', $build)
if ($env:OS -eq 'Windows_NT') { $options += @('-G','Visual Studio 17 2022','-A','x64') }
else { $options += @('-DCMAKE_BUILD_TYPE=Debug','-DCMAKE_CXX_FLAGS=-fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer','-DCMAKE_C_FLAGS=-fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer') }
& $cmake @options
if ($LASTEXITCODE) { throw 'Native Host configuration failed' }
$targets = @()
$filter = @()
if ($Protocol -ne 'all') {
    $Protocol = $Protocol.ToLowerInvariant()
    $targets = @('--target', "${Protocol}_test", "${Protocol}_host")
    $filter = @('-R', "^${Protocol}_")
}
Write-Host "Native Host: $Protocol"
& $cmake --build $build --config Debug --parallel @targets
if ($LASTEXITCODE) { throw 'Native Host compilation failed' }
& $ctest --test-dir $build -C Debug --output-on-failure --no-tests=error @filter
if ($LASTEXITCODE) { throw 'Native Host tests failed' }
