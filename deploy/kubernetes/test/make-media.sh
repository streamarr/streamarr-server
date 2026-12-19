#!/usr/bin/env bash
# Writes the nightly suite's library: a ten-minute film with two audio tracks and a subtitle track,
# and three versions of a short film that the file-change check writes one after another.
set -euo pipefail

staging=/media/staging
film="/media/movies/Nightly Film (2024)"
mkdir -p "$staging" "$film" "/media/movies/Changing Film (2024)"

printf '1\n00:00:01,000 --> 00:09:59,000\nNightly subtitles\n' > "$staging/subtitles.srt"
# HEVC, so a client that declares only H.264 gets an encode. A keyframe every 2 s.
ffmpeg -nostdin -v error -f lavfi -i testsrc2=size=640x360:rate=24 \
  -f lavfi -i sine=frequency=440:sample_rate=48000 -f lavfi -i sine=frequency=660:sample_rate=48000 \
  -i "$staging/subtitles.srt" -t 600 -map 0:v -map 1:a -map 2:a -map 3:s \
  -c:v libx265 -preset ultrafast -x265-params keyint=48:min-keyint=48:log-level=error \
  -c:a aac -ac 2 -c:s srt -metadata:s:a:0 language=eng -metadata:s:a:1 language=fra \
  -metadata:s:s:0 language=eng "$staging/film.mkv"
mv "$staging/film.mkv" "$film/Nightly Film (2024).mkv"

for version in 1 2 3; do
  printf ';FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1\nSTART=0\nEND=5\ntitle=Version %s\n' "$version" \
    > "$staging/chapters-$version.txt"
  ffmpeg -nostdin -v error -f lavfi -i testsrc2=size=320x180:rate=24 \
    -f lavfi -i sine=sample_rate=48000 -i "$staging/chapters-$version.txt" -t $((5 + version)) \
    -map 0:v -map 1:a -map_chapters 2 -c:v libx264 -preset ultrafast -c:a aac -ac 2 \
    "$staging/changing-$version.mkv"
done
