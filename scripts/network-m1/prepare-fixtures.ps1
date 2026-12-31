# SPDX-License-Identifier: AGPL-3.0-or-later
# Requires a Mandarin test.wav, Windows Zira voice, ffmpeg and adb.
param([Parameter(Mandatory)][string]$Workspace, [string]$Serial='emulator-5588')
$ErrorActionPreference='Stop'
$pkg='com.beyondchenlin.bkcut.synctest'
if ($Serial -notmatch '^emulator-\d+$' -or
    (& adb -s $Serial shell getprop ro.hardware).Trim() -notmatch '^ranchu' -or
    (& adb -s $Serial emu avd name)[0].Trim() -ne 'BKCutM0') { throw 'Use only the isolated BKCutM0 emulator' }
$dir=Join-Path (Resolve-Path -LiteralPath $Workspace).Path 'qa'
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$voice=New-Object -ComObject SAPI.SpVoice
$voice.Voice=$voice.GetVoices('Name=Microsoft Zira Desktop').Item(0)
$audio=New-Object -ComObject SAPI.SpFileStream
$audio.Open("$dir\en.wav",3,$false)
try {
    $voice.AudioOutputStream=$audio
    $voice.Speak('The morning train leaves at six. This is the second audio track.',0) | Out-Null
} finally { $audio.Close() }
# Whole 100 ms packets avoid timestamp quantization in Matroska's 1 ms clock.
ffmpeg -v error -y -i "$Workspace/test.wav" -i "$dir/en.wav" -filter_complex '[0:a]aresample=16000,apad,atrim=0:6,asetnsamples=n=1600[a];[1:a]aresample=16000,apad,atrim=0:6,asetnsamples=n=1600[b]' -map '[a]' -map '[b]' -metadata:s:a:0 language=zho -metadata:s:a:1 language=eng -c:a pcm_s16le "$dir/dual.mka"
if ($LASTEXITCODE) { throw 'Dual-track fixture failed' }
ffmpeg -v error -y -i "$dir/dual.mka" -map 0:a:1 -ss 0.5 -t 5.5 -f s16le "$dir/window.raw"
if ($LASTEXITCODE) { throw 'Second track reference failed' }
ffmpeg -v error -y -i "$dir/dual.mka" -map 0:a:0 -f s16le "$dir/first.raw"
if ($LASTEXITCODE) { throw 'First track reference failed' }
ffmpeg -v error -y -i "$Workspace/test.wav" -af 'aresample=16000,apad,atrim=0:6,aloop=loop=9:size=96000' -t 60 -c:a pcm_s16le "$dir/minute.wav"
if ($LASTEXITCODE) { throw 'Minute fixture failed' }
ffmpeg -v error -y -f lavfi -i 'anullsrc=r=8000:cl=mono' -t 1001 -c:a pcm_u8 "$dir/over.wav"
if ($LASTEXITCODE) { throw 'Oversize fixture failed' }
foreach ($name in @('dual.mka','window.raw','first.raw','minute.wav','over.wav')) {
    adb -s $Serial push "$dir/$name" "/data/local/tmp/bkcut-$name"
    if ($LASTEXITCODE) { throw 'Fixture push failed' }
    adb -s $Serial shell "run-as $pkg cp /data/local/tmp/bkcut-$name files/$name"
    if ($LASTEXITCODE) { throw 'Fixture staging failed' }
}
