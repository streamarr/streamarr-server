package com.streamarr.server.services.streaming.streamsession;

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

/** Sibling coordination under one stream mutex. Only the published selection is read without it. */
@RequiredArgsConstructor
@Slf4j
final class SessionVariants {
  private final Map<String, VariantLifecycle> variants = new HashMap<>();
  private final VariantDispatcher dispatch;
  private final Clock clock;
  private final VariantSwitches switches;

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
        .selection(session.getSessionId())
        .flatMap(
            state -> state.playingLabel().filter(label -> !label.equals(state.requestedLabel())))
        .filter(label -> session.getVariantHandle(label).isPresent());
  }

  void keepForSwitchBack(VariantMedia requested, int index) {
    var kept = new HashSet<String>();
    kept.add(requested.label());
    var playing = playingInsteadOf(requested);
    playing
        .filter(sibling -> lifecycle(sibling).canProduceWithoutRelocation(sibling, index))
        .ifPresent(sibling -> kept.add(sibling.label()));
    if (kept.size() > 1) {
      switches.keepCandidate(requested.id());
    } else {
      switches.dropCandidate(requested.id());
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

  private Optional<VariantMedia> playingInsteadOf(VariantMedia requested) {
    return switches
        .selection(requested.id())
        .flatMap(VariantSwitchState::playingLabel)
        .filter(label -> !label.equals(requested.label()))
        .map(requested::sibling);
  }

  // The look for a free job slot and the start can wait for other stream sessions, and the variant
  // kept for a switch back can end meanwhile. With its handle gone, a switch back starts it again.
  private void dropEndedSwitchBack(VariantMedia requested) {
    var ended =
        playingInsteadOf(requested)
            .filter(sibling -> sibling.handle().isPresent() && !isSuspended(sibling))
            .filter(sibling ->
                !dispatch.getExecutor().isRunning(sibling.registration(), sibling.label()))
            .map(VariantMedia::label);
    if (ended.isEmpty()) {
      return;
    }

    var kept = new HashSet<>(requested.session().getVariantHandles().keySet());
    kept.remove(ended.get());
    stopExcept(requested, kept);
    switches.dropCandidate(requested.id());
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
    if (!freesTakenSlots(media, shortage)) {
      return false;
    }

    try {
      if (!lifecycle(media).stopLeft(media, attempt.attemptId(), requested.label())) {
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

  // Only a running attempt on a usable worker can release a job slot or copy place.
  private boolean freesTakenSlots(VariantMedia media, SlotShortage shortage) {
    return lifecycle(media).workerSlot() == shortage.workerSlot()
        && dispatch
            .getExecutor()
            .runningExecutionTarget(media.registration(), media.label())
            .filter(shortage.usableTargets()::contains)
            .isPresent();
  }

  private boolean makeRoom(VariantMedia requested, SlotShortage shortage) {
    var kept =
        requested.session().getVariantHandles().keySet().stream()
            .filter(label ->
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

  // Present when the start was refused, with the shortage seen before it. Another stream session
  // can take the last place after that look, so a refused start may show no shortage.
  Optional<SlotShortage> startOnDemand(VariantMedia media, SegmentRequest request) {
    var variant = lifecycle(media);
    if (!variant.needsOnDemandStart(media, request.segmentName())) {
      return Optional.empty();
    }

    var index = media.requestedIndex(request.segmentName(), switches.latest(media.id()));
    var shortage =
        dispatch.shortage(VariantDispatcher.requirements(media.session(), media.label()));
    var refusal = variant.startOnDemand(media, request, index);
    if (refusal.isPresent()
        && shortage.any()
        && switches.newest(request)
        && makeRoom(media, shortage)) {
      refusal = variant.startOnDemand(media, request, index);
    }

    dropEndedSwitchBack(media);
    if (refusal.isEmpty()) {
      return Optional.empty();
    }

    log.warn(
        "Variant {} of session {} did not start on demand at segment {}: {}",
        media.label(),
        media.id(),
        index,
        refusal.get());
    return Optional.of(shortage);
  }

  // Makes room at most once per pass. This stream session's own variants on a full worker stop
  // first (ADR 0089). Only when none of them can stop does the caller stop another stream
  // session's left variant.
  VariantLifecycle.Settled recover(
      VariantMedia media, SegmentRequest request, LeftVariantReclaim reclaim) {
    var variant = lifecycle(media);
    var settled = variant.recover(media, new RecoveryRequest(request, switches, reclaim));
    if (!(settled instanceof VariantLifecycle.NeedsRoom(var shortage, var copyClaim))
        || copyClaim.isPresent()
        || !makeRoom(media, shortage)) {
      return settled;
    }

    var freed = new LeftVariantReclaim.FreedRoomForAnEncode();
    return variant.recover(media, new RecoveryRequest(request, switches, freed));
  }
}
