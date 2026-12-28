param(
    [switch] $DeviceTests,
    [switch] $Offline
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$local = Join-Path $root '.toolchain\env.ps1'
if (Test-Path $local) { . $local }
Push-Location $root
try {
    $tasks = @('testDebugUnitTest','lintDebug','assembleDebug')
    if ($DeviceTests) { $tasks += 'connectedDebugAndroidTest' }
    if (Test-Path 'signing.properties') { $tasks += @('lintRelease','assembleRelease') }
    if ($Offline) { $tasks += '--offline' }
    & .\gradlew.bat @tasks --console=plain
    if ($LASTEXITCODE) { throw 'Gradle build or test failure' }
} finally {
    Pop-Location
}
