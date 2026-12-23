package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Publishes immutable switch states for readers outside the session mutex. */
final class VariantSwitches {
  private final ConcurrentHashMap<StreamSessionRegistration, VariantSwitchState> states =
      new ConcurrentHashMap<>();
  private final Set<StreamSessionRegistration> keepingLeft = ConcurrentHashMap.newKeySet();

  Optional<VariantSwitchState> selection(StreamSessionRegistration registration) {
    return Optional.ofNullable(states.get(registration));
  }

  boolean newest(SegmentRequest request) {
    return selection(request.registration())
        .filter(state -> state.latestRequest().arrival() == request.arrival())
        .isPresent();
  }

  boolean noSwitchPending(SegmentRequest delivered) {
    return selection(delivered.registration())
            .flatMap(VariantSwitchState::playingLabel)
            .filter(delivered.variantLabel()::equals)
            .isPresent()
        && !keepingLeft.contains(delivered.registration());
  }

  List<StreamSessionRegistration> candidates() {
    return List.copyOf(keepingLeft);
  }

  void dropCandidate(StreamSessionRegistration registration) {
    keepingLeft.remove(registration);
  }

  void forget(StreamSessionRegistration registration) {
    states.remove(registration);
    dropCandidate(registration);
  }

  boolean requested(SegmentRequest request) {
    var next =
        selection(request.registration())
            .map(state -> state.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    states.put(request.registration(), next);
    return next.startsSwitch();
  }

  Optional<SegmentRequest> latest(StreamSessionRegistration registration) {
    return selection(registration).map(VariantSwitchState::latestRequest);
  }

  boolean delivered(SegmentRequest request) {
    var registration = request.registration();
    var switched = selection(registration).flatMap(state -> state.delivered(request));
    if (switched.isEmpty()) {
      return false;
    }

    states.put(registration, switched.get());
    dropCandidate(registration);
    return true;
  }

  void keepCandidate(StreamSessionRegistration registration) {
    keepingLeft.add(registration);
  }
}
