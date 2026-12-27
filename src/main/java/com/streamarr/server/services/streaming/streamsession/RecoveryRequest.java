package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.util.Optional;
import lombok.NonNull;

record RecoveryRequest(
    @NonNull SegmentRequest segment, @NonNull VariantSwitches switches, @NonNull OwnRoom ownRoom) {
  RecoveryRequest havingLookedForRoom(boolean madeRoom) {
    return new RecoveryRequest(segment, switches, madeRoom ? OwnRoom.MADE : OwnRoom.NONE);
  }

  // Discovery can publish another switch before this request decides whether to make room.
  Optional<SegmentRequest> latest() {
    return switches.latest();
  }

  boolean asksForAnotherVariantThanTheLatest() {
    return latest().filter(last -> !last.variantLabel().equals(segment.variantLabel())).isPresent();
  }

  // Any held media request for the requested variant may recover it. An audio rendition
  // uses that variant's output without taking a slot from another stream (ADR 0043).
  boolean makesRoomForReplacementAttempt() {
    return !segment.isAudioRendition()
        && SegmentNames.indexOf(segment.segmentName()).isPresent()
        && latest().filter(last -> last.variantLabel().equals(segment.variantLabel())).isPresent();
  }

  // The variant that the stream session started for its player can need room even before the player
  // requests its first media segment, once a worker refused it.
  boolean makesRoomOnceRefused(StreamSession session) {
    if (latest().isPresent()) {
      return makesRoomForReplacementAttempt();
    }

    var started =
        switches
            .startedBeforeTheFirstMediaRequest()
            .orElseGet(() -> VariantMedia.firstListed(session));
    return !segment.isAudioRendition()
        && !switches.comesTooEarlyToAskForRoom(segment)
        && segment.variantLabel().equals(started);
  }
}
