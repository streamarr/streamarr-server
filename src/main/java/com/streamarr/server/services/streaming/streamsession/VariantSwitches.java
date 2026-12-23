package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The variant switches of one start of a stream session. They change under the session mutex, and a
 * reader without it gets the last change.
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

  /** Whether the start keeps a left variant, which it can give up to another stream session. */
  boolean isKeepingLeftVariant() {
    return keepingLeft;
  }

  void startKeepingLeftVariant() {
    keepingLeft = true;
  }

  void stopKeepingLeftVariant() {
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
    stopKeepingLeftVariant();
    return true;
  }
}
