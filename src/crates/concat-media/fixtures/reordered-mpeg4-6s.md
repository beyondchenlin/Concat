# Synthetic presentation-order regression fixture

Generated from a black colour source using the verified local FFmpeg distribution, no third-party footage.
Command arguments: -hide_banner -nostdin -v error -f lavfi -i color=c=black:s=64x64:r=24 -frames:v 144 -an -c:v mpeg4 -bf 2 -g 12 -q:v 3 -pix_fmt yuv420p reordered-mpeg4-6s.mp4.
144 video packets, 24 fps, 6 s maximum presentation end, final decode-order packet end 143/24 s.
The actual packet order is independently verified and all pictures decode.
SHA256: 5969fe440542bbdf7cbd1c5fddae8b0d95fb10d83d613d43aee85bd8e4ea97b2.
