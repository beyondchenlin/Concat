#Requires -Version 7
# SPDX-License-Identifier: AGPL-3.0-or-later
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Apk,
    [Parameter(Mandatory)][string]$Sha256,
    [Parameter(Mandatory)][string]$Commit,
    [Parameter(Mandatory)][string]$BuildTools,
    [switch]$Enroll,
    [switch]$PublicBeta
)
$ErrorActionPreference = 'Stop'
$inputFile = (Resolve-Path -LiteralPath $Apk).Path
$tools = (Resolve-Path -LiteralPath $BuildTools).Path
$gate = Join-Path $PSScriptRoot 'bkcut-release-block.py'
$common = @('--build-tools', $tools, '--commit', $Commit)
if ($PublicBeta) { $common += '--public-beta' }
$root = Join-Path $env:LOCALAPPDATA 'BK CUT Signing'
$key = Join-Path $root 'bkcut-beta.p12'
$pin = Join-Path $root 'beta-certificate.sha256'
$outputFile = Join-Path (Split-Path -Parent $inputFile) 'BK-CUT-Beta-arm64.apk'
if (Test-Path -LiteralPath $outputFile) { throw 'Signed output already exists' }
if ($Enroll) {
    if ((Test-Path -LiteralPath $key) -or (Test-Path -LiteralPath $pin)) { throw 'Existing identity, refusing enrollment' }
    if (!(Test-Path -LiteralPath $root)) {
        New-Item -ItemType Directory -Path $root | Out-Null
        $sid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        & icacls.exe $root /inheritance:r /grant:r ("*" + $sid + ":(OI)(CI)F") '*S-1-5-18:(OI)(CI)F' | Out-Null
        if ($LASTEXITCODE) { throw 'Private directory access control failed' }
    }
    $expected = 'enroll'
} else {
    $expected = (Get-Content -Raw -LiteralPath $pin).Trim()
    if ($expected -cnotmatch '^[0-9a-f]{64}$') { throw 'Invalid certificate pin' }
}
$env:PATH = "$env:JAVA_HOME/bin;$env:PATH"
python $gate @common --android-beta $inputFile --sha256 $Sha256 --stage sign
if ($LASTEXITCODE) { throw 'Candidate check failed' }
$classes = Join-Path ([IO.Path]::GetTempPath()) ("bkcut-sign-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $classes | Out-Null
$jar = Join-Path $tools 'lib/apksigner.jar'
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -cp $jar -d $classes "$PSScriptRoot/BkCutBetaSigner.java"
if ($LASTEXITCODE) { throw 'Cannot prepare signer' }
$lines = & "$env:JAVA_HOME/bin/java.exe" -cp "$classes;$jar" BkCutBetaSigner $inputFile $outputFile $key $Sha256 $expected
$code = $LASTEXITCODE
$cert = ($lines | Where-Object { $_ -cmatch '^certificate-sha256=[0-9a-f]{64}$' }) -replace '^certificate-sha256=',''
if ($Enroll -and $cert) { $cert | Out-File -LiteralPath $pin -Encoding ascii -NoClobber }
if ($code -or !$cert) { throw 'Signing cancelled or failed' }
$hash = (Get-FileHash -LiteralPath $outputFile).Hash.ToLowerInvariant()
python $gate @common --android-beta $outputFile --sha256 $hash --stage publish --certificate $cert
if ($LASTEXITCODE) { throw 'Signature review failed' }
$lines
