# Build a test-only instrumentation APK with the isolated app's debug key.
param([Parameter(Mandatory)][string]$DebugStore, [Parameter(Mandatory)][string]$OutputDir)
$ErrorActionPreference = 'Stop'
$android = Join-Path $env:ANDROID_HOME 'platforms/android-35/android.jar'
$env:PATH = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\build-tools\35.0.0;$env:PATH"
New-Item -ItemType Directory -Force "$OutputDir/classes" | Out-Null
Push-Location $OutputDir
try {
    javac -encoding UTF-8 -source 8 -target 8 -cp $android -d classes "$PSScriptRoot/M0.java" "$PSScriptRoot/Relay.java"
    if ($LASTEXITCODE) {throw 'javac failed'}
    $classes = (Get-ChildItem -Recurse classes -Filter '*.class').FullName
    d8.bat --min-api 26 --lib $android --output . $classes
    if ($LASTEXITCODE) {throw 'D8 failed'}
    aapt package -f -M "$PSScriptRoot/AndroidManifest.xml" -I $android -F probe-raw.apk
    if ($LASTEXITCODE) {throw 'aapt failed'}
    aapt add probe-raw.apk classes.dex
    if ($LASTEXITCODE) {throw 'adding DEX failed'}
    zipalign -f 4 probe-raw.apk aligned.apk
    if ($LASTEXITCODE) {throw 'zipalign failed'}
    apksigner.bat sign --ks $DebugStore --ks-pass pass:android --ks-key-alias androiddebugkey --out probe.apk aligned.apk
    if ($LASTEXITCODE) {throw 'debug signing failed'}
} finally { Pop-Location }
