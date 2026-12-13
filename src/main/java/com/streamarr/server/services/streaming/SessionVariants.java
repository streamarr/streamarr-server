package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.TranscodeException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** Sibling coordination under one stream mutex. Only the published selection is read without it. */
@RequiredArgsConstructor
@Slf4j
final class SessionVariants {
  private final Map<String, VariantLifecycle> variants = new HashMap<>();
  private final VariantDispatcher dispatch;
  private final Clock clock;
  private final Switches switches;

  static final class Switches {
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
  }

  VariantLifecycle lifecycle(VariantMedia media) {
    return variants.computeIfAbsent(
        media.label(),
        _ ->
            media.session().getTranscodeDecision().transcodeMode().copiesVideo()
                ? new CopyVariantLifecycle(dispatch, clock)
                : new EncodeVariantLifecycle(dispatch, clock));
  }

  Duration timeUntilStall(VariantMedia media) {
    var existing = variants.get(media.label());
    return existing == null ? media.source().untrackedTimeout() : existing.timeUntilStall(media);
  }

  boolean requested(SegmentRequest request) {
    var next =
        switches
            .selection(request.sessionId())
            .map(state -> state.requested(request))
            .orElseGet(() -> VariantSwitchState.firstRequest(request));
    switches.states.put(request.sessionId(), next);
    return next.startsVisit();
  }

  private Optional<SegmentRequest> latest(UUID id) {
    return switches.selection(id).map(VariantSwitchState::latestRequest);
  }

  private Optional<String> leftVariant(StreamSession session) {
    return switches
        .selection(session.getSessionId())
        .flatMap(
            state -> state.playingLabel().filter(label -> !label.equals(state.requestedLabel())))
        .filter(label -> session.getVariantHandle(label).isPresent());
  }

  void keepForSwitchBack(VariantMedia requested, int index) {
    var kept = new HashSet<String>();
    kept.add(requested.label());
    switches
        .selection(requested.id())
        .flatMap(VariantSwitchState::playingLabel)
        .filter(label -> !label.equals(requested.label()))
        .map(requested::sibling)
        .filter(playing -> lifecycle(playing).canProduceWithoutRelocation(playing, index))
        .ifPresent(playing -> kept.add(playing.label()));
    if (kept.size() > 1) {
      switches.keepingLeft.add(requested.id());
    } else {
      switches.dropCandidate(requested.id());
    }

    var stopped = stopExcept(requested, kept);
    if (!stopped.isEmpty()) {
      log.info(
          "Stopped variants {} of session {} for a request of variant {}",
          stopped,
          requested.id(),
          requested.label());
    }
  }

  void completeSwitch(VariantMedia media, SegmentRequest delivered) {
    var switched = switches.selection(media.id()).flatMap(state -> state.delivered(delivered));
    if (switched.isEmpty()) {
      return;
    }

    switches.states.put(media.id(), switched.get());
    switches.dropCandidate(media.id());
    List<String> stopped;
    try {
      stopped = stopExcept(media, Set.of(delivered.variantLabel()));
    } catch (IllegalStateException | TranscodeException e) {
      // The player already has its segment, so a stop that fails, as one during shutdown does,
      // must not fail the delivery.
      log.warn(
          "Could not stop the variants that session {} left once variant {} delivered {}: {}",
          delivered.sessionId(),
          delivered.variantLabel(),
          delivered.segmentName(),
          e.getMessage());
      return;
    }

    if (stopped.isEmpty()) {
      return;
    }

    log.info(
        "Stopped variants {} of session {} once variant {} delivered {}",
        stopped,
        delivered.sessionId(),
        delivered.variantLabel(),
        delivered.segmentName());
  }

  boolean stopLeft(VariantMedia requested, SlotShortage shortage) {
    var left = leftVariant(requested.session());
    if (left.isEmpty()) {
      switches.dropCandidate(requested.id());
      return false;
    }

    var media = requested.sibling(left.get());
    var attempt = media.handle().orElseThrow();
    if (!dispatch.getExecutor().isRunning(requested.id(), requested.label())
        || dispatch.getExecutor().runningExecutionTarget(media.id(), media.label()).isEmpty()
        || !freesTakenSlots(media, shortage)) {
      return false;
    }

    try {
      if (!lifecycle(media).stop(media, attempt.attemptId())) {
        return false;
      }
    } catch (IllegalStateException | TranscodeException e) {
      log.warn(
          "Could not stop left variant {} of session {} to free a slot for another stream session: {}",
          media.label(),
          media.id(),
          e.getMessage());
      return false;
    }

    switches.dropCandidate(media.id());
    dispatch.getRegistry().save(media.session());
    log.info(
        "Stopped left variant {} of session {} to free a slot for another stream session",
        media.label(),
        media.id());
    return true;
  }

  // A configured slot remains occupied until the handle goes. Only a running attempt on a
  // usable worker can release a job slot or copy place.
  private boolean freesTakenSlots(VariantMedia media, SlotShortage shortage) {
    if (shortage.configuredTranscodeSlot()
        && !TranscodeLimit.occupiesSlot(media.session(), media.label())) {
      return false;
    }

    if (shortage.workerSlot() == SlotShortage.WorkerSlot.NONE) {
      return true;
    }

    return lifecycle(media).workerSlot() == shortage.workerSlot()
        && dispatch
            .getExecutor()
            .runningExecutionTarget(media.id(), media.label())
            .filter(shortage.usableTargets()::contains)
            .isPresent();
  }

  private boolean makeRoom(VariantMedia requested, SlotShortage shortage) {
    var kept =
        requested.session().getVariantHandles().keySet().stream()
            .filter(
                label ->
                    label.equals(requested.label())
                        || !freesTakenSlots(requested.sibling(label), shortage))
            .collect(Collectors.toSet());
    var stopped = stopExcept(requested, kept);
    if (leftVariant(requested.session()).isEmpty()) {
      switches.dropCandidate(requested.id());
    }

    if (stopped.isEmpty()) {
      return false;
    }

    log.info(
        "Stopped variants {} of session {} to make room for variant {}",
        stopped,
        requested.id(),
        requested.label());
    return true;
  }

  private List<String> stopExcept(VariantMedia requested, Set<String> kept) {
    var attempts =
        requested.session().getVariantHandles().entrySet().stream()
            .filter(entry -> !kept.contains(entry.getKey()))
            .toList();
    var stopped = new ArrayList<String>();
    for (var attempt : attempts) {
      var media = requested.sibling(attempt.getKey());
      if (lifecycle(media).stop(media, attempt.getValue().attemptId())) {
        stopped.add(attempt.getKey());
      }
    }

    if (!stopped.isEmpty()) {
      dispatch.getRegistry().save(requested.session());
    }

    return stopped;
  }

  Optional<SlotShortage> startOnDemand(VariantMedia media, SegmentRequest request) {
    var variant = lifecycle(media);
    if (!variant.needsOnDemandStart(media, request.segmentName())) {
      return Optional.empty();
    }

    var index = media.requestedIndex(request.segmentName(), latest(media.id()));
    var shortage =
        dispatch.shortage(VariantDispatcher.requirements(media.session(), media.label()));
    var refusal = variant.startOnDemand(media, request, index);
    if (refusal.isPresent()
        && shortage.any()
        && switches.newest(request)
        && makeRoom(media, shortage)) {
      refusal = variant.startOnDemand(media, request, index);
    }

    if (refusal.isEmpty()) {
      return Optional.empty();
    }

    log.warn(
        "Variant {} of session {} did not start on demand at segment {}: {}",
        media.label(),
        media.id(),
        index,
        refusal.get());
    return Optional.of(shortage).filter(SlotShortage::any);
  }

  RecoveryResult recover(VariantMedia media, SegmentRequest request, LeftVariantReclaim reclaim) {
    var variant = lifecycle(media);
    var step = variant.recover(media, new RecoveryRequest(request, latest(media.id()), reclaim));
    do {
      step = settleRefusal(variant, step);
    } while (!(step instanceof VariantLifecycle.Finished(var result)));

    return result;
  }

  private VariantLifecycle.Step settleRefusal(
      VariantLifecycle variant, VariantLifecycle.Step step) {
    return switch (step) {
      case VariantLifecycle.Finished(_) -> step;
      case VariantLifecycle.Refused refused when makeRoom(refused) -> variant.retry(refused);
      case VariantLifecycle.Refused refused -> variant.afterRefusal(refused);
    };
  }

  private boolean makeRoom(VariantLifecycle.Refused refused) {
    return refused.shortage().isPresent()
        && makeRoom(refused.attempt().media(), refused.shortage().orElseThrow());
  }
}
