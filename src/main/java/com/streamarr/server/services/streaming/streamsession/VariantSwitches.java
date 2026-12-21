package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.services.streaming.SegmentRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Publishes immutable switch states for readers outside the session mutex. */
final class VariantSwitches {
  private final ConcurrentHashMap<UUID, VariantSwitchState> states = new ConcurrentHashMap<>();
  private final Set<UUID> keepingLeft = ConcurrentHashMap.newKeySet();

  Optional<VariantSwitchState> selection(UUID id) {
    return Optional.ofNullable(states.get(id));
  }

  boolean newest(SegmentRequest request) {
    return selection(request.sessionId())
        .filter(state -> state.latestRequest().arrival() == request.arrival())
        .isPresent();
  }

  boolean noSwitchPending(SegmentRequest delivered) {
    return selection(delivered.sessionId())
            .flatMap(VariantSwitchState::playingLabel)
            .filter(delivered.variantLabel()::equals)
            .isPresent()
        && !keepingLeft.contains(delivered.sessionId());
  }

  List<UUID> candidates() {
    return List.copyOf(keepingLeft);
  }

  void dropCandidate(UUID id) {
    keepingLeft.remove(id);
  }

  void forget(UUID id) {
    states.remove(id);
    dropCandidate(id);
  }

  boolean requested(SegmentRequest request) {
    var next =
        selection(request.sessionId())
            .map(state -> state.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    states.put(request.sessionId(), next);
    return next.startsSwitch();
  }

  Optional<SegmentRequest> latest(UUID id) {
    return selection(id).map(VariantSwitchState::latestRequest);
  }

  boolean delivered(SegmentRequest request) {
    var id = request.sessionId();
    var switched = selection(id).flatMap(state -> state.delivered(request));
    if (switched.isEmpty()) {
      return false;
    }

    states.put(id, switched.get());
    dropCandidate(id);
    return true;
  }

  void keepCandidate(UUID id) {
    keepingLeft.add(id);
  }
}
