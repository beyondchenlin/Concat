# Synthetic small HEVC regression fixture

Generated from FFmpeg's testsrc2, no third-party footage. 160x90, 60 fps, 30 frames, 8-bit HEVC Main. Exact generating command: ffmpeg -f lavfi -i testsrc2=size=160x90:rate=60 -frames:v 30 -c:v hevc_nvenc -pix_fmt yuv420p hevc-small-160x90.mp4. SHA256: 6225693649abadd4fc836dc3724f549d25e85c76ca6d0d3e21e9305df19f8af1. Software decoder reads all 30 frames. The regression accepts a genuine hardware decoder where available, or a correct software fallback, without weakening the independent required-hardware 720p test.
