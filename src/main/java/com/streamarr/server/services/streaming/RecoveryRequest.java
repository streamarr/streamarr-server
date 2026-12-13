package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import java.util.Optional;

record RecoveryRequest(
    SegmentRequest segment, Optional<SegmentRequest> latest, LeftVariantReclaim reclaim) {
  // Any held media request for the requested variant may recover it. An audio rendition
  // uses that variant's output without taking a slot from another stream (ADR 0043).
  boolean makesRoomForReplacement() {
    return !segment.isAudioRendition()
        && SegmentNames.indexOf(segment.segmentName()).isPresent()
        && latest.filter(last -> last.variantLabel().equals(segment.variantLabel())).isPresent();
  }

  // The first-listed copy can need room even before the player requests its first media segment.
  boolean makesRoomForCopy(StreamSession session) {
    if (latest.isPresent()) {
      return makesRoomForReplacement();
    }

    return !segment.isAudioRendition()
        && segment.variantLabel().equals(VariantMedia.firstListed(session));
  }
}
