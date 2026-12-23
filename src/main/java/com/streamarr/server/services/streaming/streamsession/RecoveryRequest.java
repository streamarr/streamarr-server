package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.util.Optional;
import lombok.NonNull;

record RecoveryRequest(
    @NonNull SegmentRequest segment,
    @NonNull VariantSwitches switches,
    @NonNull LeftVariantReclaim reclaim) {
  // Discovery can publish another switch before this request decides whether to reclaim.
  Optional<SegmentRequest> latest() {
    return switches.latest(segment.registration());
  }

  // Any held media request for the requested variant may recover it. An audio rendition
  // uses that variant's output without taking a slot from another stream (ADR 0043).
  boolean makesRoomForReplacementAttempt() {
    return !segment.isAudioRendition()
        && SegmentNames.indexOf(segment.segmentName()).isPresent()
        && latest().filter(last -> last.variantLabel().equals(segment.variantLabel())).isPresent();
  }

  // The first-listed copy, or an encode that a worker refused as full, can need room even before
  // the player requests its first media segment.
  boolean makesRoomForCopy(StreamSession session) {
    if (latest().isPresent()) {
      return makesRoomForReplacementAttempt();
    }

    return !segment.isAudioRendition()
        && segment.variantLabel().equals(VariantMedia.firstListed(session));
  }
}
