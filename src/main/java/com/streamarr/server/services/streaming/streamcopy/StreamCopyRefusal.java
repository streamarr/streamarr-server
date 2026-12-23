package com.streamarr.server.services.streaming.streamcopy;

import com.streamarr.server.domain.streaming.DecisionReason;

/**
 * A refusal that the stream copy refusal metric counts when a session's own decision makes it: the
 * client plays the video codec, but the source's keyframes open no segment list or a segment would
 * exceed the segment cap.
 */
public enum StreamCopyRefusal {
  KEYFRAMES_NOT_REPORTED(DecisionReason.KEYFRAMES_UNKNOWN),
  PACKET_SCAN_REQUIRED(DecisionReason.KEYFRAMES_UNKNOWN),
  KEYFRAMES_UNAVAILABLE(DecisionReason.KEYFRAMES_UNKNOWN),
  // No keyframe presents from zero up to the media end, so no segment opens.
  NO_OPENING_KEYFRAME(DecisionReason.KEYFRAMES_TOO_SPARSE),
  PRESENTATION_TIME_REGRESSED(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
  PRESENTATION_TIME_OUT_OF_RANGE(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
  DECODE_TIME_OUT_OF_RANGE(DecisionReason.KEYFRAME_TIMESTAMPS_INVALID),
  // FFmpeg corrects the source's start time, and the probe stored no correction to cancel it.
  NO_START_TIME_CORRECTION(DecisionReason.START_TIME_CORRECTION_UNKNOWN),
  // A measured segment of the copy, with its audio, would exceed the segment cap (ADR 0037).
  EXCEEDS_SEGMENT_CAP(DecisionReason.SEGMENT_EXCEEDS_CAP),
  // Without a measurement of the copied video, a segment's estimate would exceed the segment cap
  // (ADR 0037).
  ESTIMATE_EXCEEDS_SEGMENT_CAP(DecisionReason.SEGMENT_EXCEEDS_CAP);

  private final DecisionReason reason;

  StreamCopyRefusal(DecisionReason reason) {
    this.reason = reason;
  }

  DecisionReason reason() {
    return reason;
  }
}
