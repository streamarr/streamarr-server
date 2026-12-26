package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.util.Optional;

public enum RecoveryResult {
  WAITING,
  // Every connected worker that can run the variant failed it (ADR 0019).
  EXHAUSTED,
  // Every job attempt would repeat the variant's failure. The worker's own report tells the
  // playback session, and it names more than the request knows, such as a copied stream (ADR 0094).
  FAILED_TERMINALLY,
  // No connected worker can take the variant now: each one that did not fail it is full or refused
  // the start, or none is connected. A later request tries again (ADR 0019, ADR 0089).
  NO_WORKER_AVAILABLE,
  SESSION_GONE,
  SEGMENT_NOT_ADVERTISED,
  // A request for another video variant stopped the variant, or its on-demand start failed.
  // Only a new request for the variant starts it again (ADR 0019).
  VARIANT_NOT_RUNNING,
  // A newer request positioned the variant, and the request's segment needs the variant
  // relocated or resumed. Only a request at least as new may relocate or resume it (ADR 0019).
  SUPERSEDED,
  // The segment lies past the normal end of the stream session's short copy, which no job attempt
  // can produce (ADR 0052).
  PAST_THE_NORMAL_END,
  // The segment lies past a short copy that a source stream outlasts, which no job attempt of the
  // copy can produce; the playback session falls back to an encode (ADR 0052).
  PAST_A_FAILED_COPY,
  // The variant's hardware encoder failed, and no job attempt of this stream session replaces it.
  // The playback session continues an encode in software in a new format attempt (ADR 0044), and
  // after a lower variant's failure it plays the copy alone (ADR 0086).
  HARDWARE_ENCODER_FAILED;

  // How recovery answers a segment that no job attempt of the stream session can produce: every
  // segment when it starts at or past its media end, and a segment past a short copy; empty for
  // every other segment.
  static Optional<RecoveryResult> answerPastTheEnd(StreamSession session, String segmentName) {
    if (session.startsAtOrPastMediaEnd()) {
      return Optional.of(RecoveryResult.PAST_THE_NORMAL_END);
    }

    return session
        .getShortCopy()
        .filter(shortCopy ->
            SegmentNames.indexOf(segmentName).stream()
                .anyMatch(index -> index > shortCopy.lastMediaSegmentIndex()))
        .map(RecoveryResult::answerPast);
  }

  private static RecoveryResult answerPast(ShortCopy shortCopy) {
    if (shortCopy.everySourceStreamEnded()) {
      return RecoveryResult.PAST_THE_NORMAL_END;
    }

    return RecoveryResult.PAST_A_FAILED_COPY;
  }
}
