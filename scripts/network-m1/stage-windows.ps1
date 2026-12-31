# SPDX-License-Identifier: AGPL-3.0-or-later
# Run after staging the Windows GUI and before packing the application.
param(
    [Parameter(Mandatory)][string]$Program,
    [string]$AudioCpp,
    [switch]$FrameworkDependent
)
$ErrorActionPreference='Stop'
$programPath=(Resolve-Path -LiteralPath $Program).Path
if (!(Test-Path -LiteralPath "$programPath\concat.exe" -PathType Leaf)) { throw 'Stage concat.exe first' }
$project=Join-Path $PSScriptRoot '..\..\src\phone\BKCut.Phone.csproj'
$output=Join-Path $programPath 'phone'
$mode=if($FrameworkDependent){'false'}else{'true'}
dotnet publish $project -c Release --self-contained $mode -r win-x64 -o $output
if ($LASTEXITCODE) { throw 'Phone service build failed' }
$required=@('BKCut.Phone.exe','BKCut.Phone.dll','BKCut.Phone.runtimeconfig.json','tts-models.json')
if (!$FrameworkDependent) {
    $required+=@('coreclr.dll','hostfxr.dll','System.Windows.Forms.dll','Microsoft.AspNetCore.Server.Kestrel.Core.dll')
}
foreach($name in $required) {
    if(!(Test-Path -LiteralPath (Join-Path $output $name) -PathType Leaf)) { throw "Missing phone component $name" }
}
$runtime = Get-Content -LiteralPath "$output\BKCut.Phone.runtimeconfig.json" -Raw | ConvertFrom-Json
if ($runtime.runtimeOptions.configProperties.'System.GC.Server' -ne $false) {
    throw 'Phone service must use workstation GC'
}
if($AudioCpp) {
    $hash=(Get-FileHash -LiteralPath $AudioCpp -Algorithm SHA256).Hash
    if($hash -ne 'A65BEE954E48CD861E9152A45E6CB2C0F39BDFB2A95EABEFB0DD39390D79CCA1') {
        throw 'Revalidate this AudioCpp worker before staging'
    }
    Copy-Item -LiteralPath $AudioCpp -Destination "$output\audiocpp_cli.exe"
}
Get-FileHash -LiteralPath "$output\BKCut.Phone.exe","$output\BKCut.Phone.dll"
