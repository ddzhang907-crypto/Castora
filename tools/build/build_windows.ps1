param([ValidateSet('Debug','Release')][string]$Configuration = 'Debug', [switch]$Test, [switch]$Package, [switch]$Clean)
$ErrorActionPreference = 'Stop'
$env:VSLANG = '1033'
$repo = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (!(Test-Path $vswhere)) { throw 'Run tools/build/setup_windows_dev.ps1 first.' }
$vs = & $vswhere -latest -version '[17.14,18.0)' -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$vs) { throw 'C++ desktop tools are missing.' }
$devShell = Join-Path $vs 'Common7\Tools\Microsoft.VisualStudio.DevShell.dll'
Import-Module $devShell
Enter-VsDevShell -VsInstallPath $vs -SkipAutomaticLocation -DevCmdArguments '-arch=x64 -host_arch=x64 -vcvars_ver=14.44'
$env:VSLANG = '1033'
$cmake = Join-Path $vs 'Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe'
$ctest = Join-Path (Split-Path $cmake) 'ctest.exe'
$cpack = Join-Path (Split-Path $cmake) 'cpack.exe'
$env:PATH = (Join-Path $vs 'Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja') + ';' + $env:PATH
Push-Location (Join-Path $repo 'apps/sender-windows')
try {
    $configureLog = Join-Path $repo 'build\windows-configure.log'
    New-Item -ItemType Directory -Force -Path (Join-Path $repo 'build') | Out-Null
    & $cmake --preset windows-x64 *> $configureLog
    Get-Content -LiteralPath $configureLog | Select-Object -Last 3
    if ($LASTEXITCODE) { throw 'CMake configure failed.' }
    $buildLog = Join-Path $repo ('build\windows-build-' + $Configuration + '.log')
    $buildArguments = @('--build', '--preset', $Configuration.ToLowerInvariant(), '--parallel', '4')
    if ($Clean) { $buildArguments += '--clean-first' }
    & $cmake @buildArguments *> $buildLog
    $buildResult = $LASTEXITCODE
    Get-Content -LiteralPath $buildLog | Select-String -Pattern 'error |warning |FAILED:|ninja:|^\[\d+/\d+\]' | Select-Object -Last 80 | ForEach-Object { $_.Line }
    if ($buildResult) { throw "Native build failed. Full log: $buildLog" }
    if ($Test) {
        & $ctest --test-dir (Join-Path $repo 'build\sender-windows') -C $Configuration --output-on-failure
        if ($LASTEXITCODE) { throw 'Native tests failed.' }
    }
    if ($Package) {
        & $cpack --config (Join-Path $repo 'build\sender-windows\CPackConfig.cmake') -C $Configuration -B (Join-Path $repo 'build\windows-release')
        if ($LASTEXITCODE) { throw 'Packaging failed.' }
    }
} finally { Pop-Location }
