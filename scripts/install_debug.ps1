# Run from install-and-log.bat. -ShowTarget reads metadata only: no build, device or ADB.
[CmdletBinding()]
param([switch]$ShowTarget)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $ShowTarget) {
    Push-Location -LiteralPath $root
    try {
        & (Join-Path $root 'gradlew.bat') ':androidApp:assembleDebug'
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally { Pop-Location }
}
$dir = Join-Path $root 'androidApp/build/outputs/apk/debug'
$meta = Get-Content -Raw -LiteralPath (Join-Path $dir 'output-metadata.json') | ConvertFrom-Json
$package = $meta.applicationId
$outputs = @($meta.elements | Where-Object { $_.type -eq 'UNIVERSAL' -and @($_.filters).Length -eq 0 })
if ($meta.variantName -cne 'debug' -or $package -cne 'com.leejlredstar.redefinencm.kmp.debug' -or $outputs.Count -ne 1) {
    throw 'Expected one universal APK for the separate debug application; no device was changed.'
}
$name = [string]$outputs[0].outputFile
if ($name -notmatch '^[\w.-]+\.apk$') { throw 'Invalid APK name in debug build metadata.' }
$apk = (Get-Item -LiteralPath (Join-Path $dir $name)).FullName
# MainActivity belongs to the namespace, not to the debug-suffixed applicationId.
$component = "$package/com.leejlredstar.redefinencm.kmp.MainActivity"
if ($ShowTarget) { Write-Output "$package`n$component`n$apk"; exit 0 }

$adb = $null
foreach ($sdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android/Sdk'))) {
    if ($sdk) {
        $candidate = Join-Path $sdk 'platform-tools/adb.exe'
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { $adb = $candidate; break }
    }
}
if (-not $adb) { $adb = (Get-Command adb.exe -CommandType Application -ErrorAction Stop).Source }
# get-state fails cleanly with no device, or multiple devices and no ANDROID_SERIAL.
& $adb get-state
if ($LASTEXITCODE -ne 0) { throw 'Connect an authorized device, or select it with ANDROID_SERIAL.' }
& $adb install -r $apk
if ($LASTEXITCODE -ne 0) { throw 'Install failed. Keep existing app data; check the device, free space and debug signing key.' }
& $adb shell am start -W -n $component
if ($LASTEXITCODE -ne 0) { throw 'Could not start the debug activity.' }
for ($i = 0; $i -lt 20; $i++) {
    $appProcess = (& $adb shell pidof -s $package | Select-Object -First 1)
    if ($appProcess -match '^\d+$') { break }
    Start-Sleep -Milliseconds 250
}
if ($appProcess -notmatch '^\d+$') { throw 'Debug app did not remain running; inspect Android Studio Logcat for the crash.' }
& $adb logcat -v color "--pid=$appProcess"
exit $LASTEXITCODE
