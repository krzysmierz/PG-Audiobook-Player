#!/bin/sh
# Generates one five-file book per folder in samples/ (ignored by Git). Needs ffmpeg with libmp3lame.
# pomiar: noise whose content identifies the time, for measurements only. Loud, do not play it.
# cisza: the same formats without sound, for playback on devices.
set -eu
cd "$(dirname "$0")/.."
seconds=300

encode() {
  source=$1
  dir=$2
  mkdir -p "$dir"
  chapters="$dir/chapters.txt"
  cat > "$chapters" <<META
;FFMETADATA1
[CHAPTER]
TIMEBASE=1/1000
START=0
END=100000
title=Rozdział 1
[CHAPTER]
TIMEBASE=1/1000
START=100000
END=200000
title=Rozdział 2
[CHAPTER]
TIMEBASE=1/1000
START=200000
END=300000
title=Rozdział 3
META
  run() { ffmpeg -hide_banner -loglevel error -y "$@"; }
  run -i "$source" -i "$chapters" -map 0:a -map_chapters 1 -c:a aac -b:a 64k -f ipod "$dir/1 rozdziały.m4b"
  run -i "$source" -c:a libmp3lame -q:a 5 "$dir/2 vbr z Xing.mp3"
  run -i "$source" -c:a libmp3lame -q:a 5 -write_xing 0 -id3v2_version 0 "$dir/3 vbr bez Xing.mp3"
  run -i "$source" -c:a aac -b:a 64k "$dir/4 aac.m4a"
  cp "$source" "$dir/5 pcm.wav"
  rm "$chapters"
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# Quiet low noise alternates with loud full-band noise every 20 s, so a VBR encoder has to change the bitrate.
ffmpeg -hide_banner -loglevel error -f lavfi -i "anoisesrc=seed=7:a=0.3:r=44100:d=$seconds" -filter_complex \
  "[0]asplit[a][b];[a]lowpass=f=800,volume=0.2,volume=0:enable='gte(mod(t,40),20)'[l];[b]volume=0:enable='lt(mod(t,40),20)'[h];[l][h]amix=normalize=0" \
  -ac 1 -c:a pcm_s16le -bitexact "$work/noise.wav"
ffmpeg -hide_banner -loglevel error -f lavfi -i "anullsrc=r=44100:cl=mono:d=$seconds" -c:a pcm_s16le -bitexact "$work/silence.wav"
encode "$work/noise.wav" samples/pomiar
encode "$work/silence.wav" samples/cisza
# Silence alone encodes at a constant bitrate, so join two bitrates. Remuxing the result adds a Xing header.
for part in 64k:100 128k:200; do
  ffmpeg -hide_banner -loglevel error -t "${part#*:}" -i "$work/silence.wav" -c:a libmp3lame -b:a "${part%:*}" \
    -write_xing 0 -id3v2_version 0 -f mp3 -
done > "samples/cisza/3 vbr bez Xing.mp3"
ffmpeg -hide_banner -loglevel error -y -i "samples/cisza/3 vbr bez Xing.mp3" -c copy "samples/cisza/2 vbr z Xing.mp3"
ls -l samples/pomiar samples/cisza
