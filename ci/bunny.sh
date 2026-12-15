#!/usr/bin/env bash
set -euo pipefail
# Big Buck Bunny (c) 2008 Blender Foundation, CC BY 3.0.
# Only short transcoded test fixtures enter the instrumentation APK.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
dir=app/src/androidTest/assets/bunny
mkdir -p "$dir"
for url in \
  https://raw.githubusercontent.com/mediaelement/mediaelement-files/4d21a042353022326071acb0251ab75cd6bae114/big_buck_bunny.mp4 \
  https://download.blender.org/peach/bigbuckbunny_movies/big_buck_bunny_720p_h264.mov \
  https://media.w3.org/2010/05/bunny/movie.mp4; do
    if curl --fail --location --max-time 90 --silent --show-error "$url" -o "$tmp/source.mp4" &&
       ffprobe -v error "$tmp/source.mp4"; then
        echo "Bunny source $url"
        break
    fi
done
duration=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$tmp/source.mp4")
start=3
if (( ${duration%.*} > 25 )); then start=18; fi
if (( ${duration%.*} > 70 )); then start=64; fi
ffmpeg -loglevel error -ss "$start" -i "$tmp/source.mp4" -f lavfi -i sine=frequency=440 \
    -t 2 -map 0:v:0 -map 1:a -vf 'scale=640:360,fps=24' -pix_fmt yuv420p -c:v ffv1 -c:a pcm_s16le "$tmp/reference.mkv"
ffmpeg -loglevel error -i "$tmp/reference.mkv" -vf scale=96:54 -pix_fmt rgb24 -f rawvideo "$dir/reference.rgb"
make_clip() {
    local name=$1 codec=$2 audio=$3
    shift 3
    ffmpeg -loglevel error -i "$tmp/reference.mkv" -c:v "$codec" -c:a "$audio" "$@" "$dir/$name"
    ffprobe -v error -show_entries stream=codec_name,pix_fmt -of csv=p=0 "$dir/$name"
}
make_clip avc.mp4 libx264 aac -preset ultrafast
make_clip hevc.mp4 libx265 aac -preset ultrafast -tag:v hvc1 -x265-params log-level=error
make_clip tenbit.mov libx265 aac -preset ultrafast -pix_fmt yuv420p10le -tag:v hvc1 -x265-params log-level=error
make_clip av1.mp4 libaom-av1 aac -cpu-used 8 -crf 32 -row-mt 1
make_clip vp9.webm libvpx-vp9 libopus -deadline realtime -cpu-used 6 -b:v 1M
make_clip vp8.webm libvpx libvorbis -deadline realtime -b:v 1M
make_clip avc.mkv libx264 libopus -preset ultrafast
make_clip legacy.avi mpeg4 libmp3lame -q:v 4
make_clip prores.mov prores_ks pcm_s16le -profile:v 0 -pix_fmt yuv422p10le
make_clip broadcast.ts mpeg2video mp2 -q:v 3
