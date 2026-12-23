package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The variant switches of one start of a stream session. They change under the stream session's
 * lock, and a reader without the lock gets the last change.
 */
final class VariantSwitches {
  private final AtomicReference<VariantSwitchState> state = new AtomicReference<>();
  private volatile boolean keepingLeft;

  Optional<VariantSwitchState> selection() {
    return Optional.ofNullable(state.get());
  }

  boolean newest(SegmentRequest request) {
    return selection()
        .filter(current -> current.latestRequest().arrival() == request.arrival())
        .isPresent();
  }

  boolean noSwitchPending(SegmentRequest delivered) {
    return selection()
            .flatMap(VariantSwitchState::playingLabel)
            .filter(delivered.variantLabel()::equals)
            .isPresent()
        && !keepingLeft;
  }

  /** Whether the start is a candidate for giving up its left variant to another stream session. */
  boolean candidate() {
    return keepingLeft;
  }

  void keepCandidate() {
    keepingLeft = true;
  }

  void dropCandidate() {
    keepingLeft = false;
  }

  boolean requested(SegmentRequest request) {
    var next =
        selection()
            .map(current -> current.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    state.set(next);
    return next.startsSwitch();
  }

  Optional<SegmentRequest> latest() {
    return selection().map(VariantSwitchState::latestRequest);
  }

  boolean delivered(SegmentRequest request) {
    var switched = selection().flatMap(current -> current.delivered(request));
    if (switched.isEmpty()) {
      return false;
    }

    state.set(switched.get());
    dropCandidate();
    return true;
  }
}
