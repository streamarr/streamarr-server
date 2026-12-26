package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.SegmentRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * What the session mutex guards for one start of a stream session: its variants and its variant
 * switches. Only the variant switches are read without the session mutex.
 */
@RequiredArgsConstructor
@Slf4j
final class SessionVariants {
  private final Map<String, VariantLifecycle> variants = new HashMap<>();
  private final VariantDispatcher dispatch;
  private final Clock clock;
  private final VariantSwitches switches = new VariantSwitches();

  VariantSwitches switches() {
    return switches;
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

  private Optional<String> leftVariant(StreamSession session) {
    return switches
        .selection()
        .flatMap(
            state -> state.playingLabel().filter(label -> !label.equals(state.requestedLabel())))
        .filter(label -> session.getVariantHandle(label).isPresent());
  }

  void keepForSwitchBack(VariantMedia requested, int index) {
    var kept = new HashSet<String>();
    kept.add(requested.label());
    var playing =
        switches
            .selection()
            .flatMap(VariantSwitchState::playingLabel)
            .filter(label -> !label.equals(requested.label()))
            .map(requested::sibling);
    playing
        .filter(sibling -> lifecycle(sibling).canProduceWithoutRelocation(sibling, index))
        .ifPresent(sibling -> kept.add(sibling.label()));
    if (kept.size() > 1) {
      switches.startKeepingLeftVariant();
    } else {
      switches.stopKeepingLeftVariant();
    }

    // A suspended variant holds no job slot. Until the requested variant has a job attempt, whose
    // start a worker can refuse, keep it so the player can resume it.
    playing
        .filter(SessionVariants::isSuspended)
        .filter(_ -> requested.handle().isEmpty())
        .ifPresent(sibling -> kept.add(sibling.label()));
    var stopped = stopExcept(requested, kept);
    if (!stopped.isEmpty()) {
      log.info(
          "Stopped variants {} of session {} for a request of variant {}",
          stopped,
          requested.id(),
          requested.label());
    }
  }

  private static boolean isSuspended(VariantMedia media) {
    return media
        .handle()
        .filter(handle -> handle.status() == TranscodeStatus.SUSPENDED)
        .isPresent();
  }

  void completeSwitch(VariantMedia media, SegmentRequest delivered) {
    if (!switches.delivered(delivered)) {
      return;
    }

    List<String> stopped;
    try {
      stopped = stopExcept(media, Set.of(delivered.variantLabel()));
    } catch (IllegalStateException | TranscodeException e) {
      // The player already has its segment, so a stop that fails, as one during shutdown does,
      // must not fail the delivery.
      log.warn(
          "Could not stop the variants that session {} left once variant {} delivered {}: {}",
          delivered.registration().streamSessionId(),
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
        delivered.registration().streamSessionId(),
        delivered.variantLabel(),
        delivered.segmentName());
  }

  // Stops this stream session's other variants on these full workers (ADR 0089).
  private boolean makeRoomOn(Set<ExecutionTargetId> fullWorkers, VariantMedia requested) {
    var kept =
        requested.session().getVariantHandles().keySet().stream()
            .filter(label ->
                label.equals(requested.label())
                    || !runsOnOneOf(fullWorkers, requested.sibling(label)))
            .collect(Collectors.toSet());
    var stopped = stopExcept(requested, kept);
    if (leftVariant(requested.session()).isEmpty()) {
      switches.stopKeepingLeftVariant();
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

  private boolean runsOnOneOf(Set<ExecutionTargetId> workers, VariantMedia media) {
    return dispatch
        .getJobAttemptControl()
        .runningExecutionTarget(media.registration(), media.label())
        .filter(workers::contains)
        .isPresent();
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

    return stopped;
  }

  // Answers why the variant could not start, or nothing when it started or needed no start.
  Optional<String> startOnDemand(VariantMedia media, SegmentRequest request) {
    var variant = lifecycle(media);
    if (!variant.needsOnDemandStart(media, request.segmentName())) {
      return Optional.empty();
    }

    var index = media.requestedIndex(request.segmentName(), switches.latest());
    var fullWorkers = dispatch.fullWorkers(media);
    var refusal = variant.startOnDemand(media, request, index);
    if (refusal.isPresent() && switches.newest(request) && makeRoomOn(fullWorkers, media)) {
      refusal = variant.startOnDemand(media, request, index);
    }

    refusal.ifPresent(reason ->
        log.warn(
            "Variant {} of session {} did not start on demand at segment {}: {}",
            media.label(),
            media.id(),
            index,
            reason));
    return refusal;
  }

  RecoveryResult recover(VariantMedia media, SegmentRequest request) {
    return recover(media, new RecoveryRequest(request, switches, OwnRoom.NOT_LOOKED_FOR));
  }

  // Looks for room at most once. The stop can wait for another stream session's dispatch, so the
  // variant is looked at again from the start.
  private RecoveryResult recover(VariantMedia media, RecoveryRequest request) {
    return switch (lifecycle(media).recover(media, request)) {
      case VariantLifecycle.Finished(var result) -> result;
      case VariantLifecycle.NeedsRoom(var fullWorkers) ->
          recover(media, request.havingLookedForRoom(makeRoomOn(fullWorkers, media)));
    };
  }
}
