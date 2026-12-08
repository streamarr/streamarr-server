#!/usr/bin/env bash
# Records the fMP4 that WorkerContainerFixture's scripted FFmpeg writes in place of an encode, with
# the pinned worker image and the command the worker builds for a libx264 encode of the committed
# clip (ADR 0037). Only -v error and -to 8 are the recording's; RecordedStream describes each file.
set -euo pipefail

cd "$(dirname "$0")"
source_clip="../BigBuckBunny_320x180_10s.mp4"
image=$(sed -n 's/^STREAMARR_WORKER_IMAGE=//p' ../../../../worker-image.env)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$source_clip" "$work/source.mp4"

# record OUTPUT FORCED_KEYFRAME_TIMES [ENCODER_ARGUMENT...]
record() {
  local output=$1 forced_keyframe_times=$2
  shift 2

  # The invoking user owns the private work directory; the image's own user (1002:1001) would not.
  docker run --rm --user "$(id -u):$(id -g)" --entrypoint /cnb/lifecycle/launcher \
    -v "$work:/work" "$image" bash -c "
    ffmpeg -v error -y -i /work/source.mp4 \
      -map 0:v:0 -map 0:a:0 -map -0:s -map_metadata -1 -map_chapters -1 \
      -copyts -avoid_negative_ts disabled -start_at_zero -max_muxing_queue_size 128 \
      -c:v libx264 $* -vf scale=-2:36 -b:v 12000 -maxrate 12000 -bufsize 24000 \
      -c:a aac -ac 1 -b:a 8k \
      -r:v:0 24.0 -forced-idr 1 -force_key_frames:0 $forced_keyframe_times -sc_threshold:v:0 0 \
      -g:v:0 145 \
      -f mp4 -movflags cmaf+delay_moov+skip_trailer+frag_keyframe+frag_discont \
      -frag_duration 1000000 -to 8 pipe:1 > /work/$output"
}

record start-0s.fmp4 0,6
# A replacement attempt for media segment 1 starts at 0 s and forces a keyframe at 6 s only. With
# -refs 2 its initialization segment differs but keeps the profile and level, so it passes codec
# validation and reaches the server's initialization-segment identity check.
record replacement.fmp4 6
record replacement-differing-initialization.fmp4 6 -refs 2

if ! cmp "$work/start-0s.fmp4" "$work/replacement.fmp4"; then
  echo "The replacement attempt's output differs from start-0s.fmp4, which the tests replay for it." >&2
  exit 1
fi

cp "$work/start-0s.fmp4" "$work/replacement-differing-initialization.fmp4" .
