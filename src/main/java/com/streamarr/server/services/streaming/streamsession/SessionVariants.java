package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.LeftVariantStop;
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
            media.session().decisionOf(media.label()).transcodeMode().copiesVideo()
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
    var playing =
        switches
            .selection()
            .flatMap(VariantSwitchState::playingLabel)
            .filter(label -> !label.equals(requested.label()))
            .map(requested::sibling);
    var left =
        playing.filter(sibling -> lifecycle(sibling).canProduceWithoutRelocation(sibling, index));
    if (left.isPresent()) {
      switches.startKeepingLeftVariant();
    } else {
      switches.stopKeepingLeftVariant();
    }

    var kept = withPlaylistPlaceHolder(requested.label());
    left.ifPresent(sibling -> kept.add(sibling.label()));

    // A suspended variant holds no job slot. Until the requested variant has a job attempt, whose
    // start a worker can refuse, keep it so the player can resume it.
    playing
        .filter(VariantMedia::isSuspended)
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

  // The variant and the one that holds the playlist's place, which a switch keeps (ADR 0104).
  private Set<String> withPlaylistPlaceHolder(String label) {
    var kept = new HashSet<String>();
    kept.add(label);
    switches.playlistPlaceHolder().ifPresent(kept::add);
    return kept;
  }

  void completeSwitch(VariantMedia media, SegmentRequest delivered) {
    if (!switches.delivered(delivered)) {
      return;
    }

    List<String> stopped;
    try {
      stopped = stopExcept(media, withPlaylistPlaceHolder(delivered.variantLabel()));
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

  boolean stopLeft(VariantMedia requested, RoomSearch search) {
    var left = leftVariant(requested.session());
    if (left.isEmpty()) {
      switches.stopKeepingLeftVariant();
      return false;
    }

    var media = requested.sibling(left.get());
    if (!runs(requested)
        || dispatch
            .getJobAttemptControl()
            .runningExecutionTarget(media.registration(), media.label())
            .isEmpty()
        || !freesTakenSlots(media, search.shortage())) {
      return false;
    }

    var stop =
        LeftVariantStop.builder()
            .registration(media.registration())
            .leftLabel(media.label())
            .attemptId(media.handle().orElseThrow().attemptId())
            .roomStillNeeded(search.stillNeeded())
            .build();
    try {
      if (!lifecycle(media).stopLeft(media, stop)) {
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

    switches.stopKeepingLeftVariant();
    dispatch.getRegistry().save(media.session());
    log.info(
        "Stopped left variant {} of session {} to free a slot for another stream session",
        media.label(),
        media.id());
    return true;
  }

  /**
   * Whether {@link #stopLeft} may free a job slot on one of the workers. It reads without the
   * session mutex, so a left variant that stops at this moment counts too.
   */
  boolean mayFreeAJobSlotOnOneOf(Set<ExecutionTargetId> workers, VariantMedia requested) {
    var session = requested.session();
    return runs(requested)
        && leftVariant(session)
            .filter(label -> !session.decisionOf(label).transcodeMode().copiesVideo())
            .filter(label ->
                dispatch
                    .getJobAttemptControl()
                    .runningExecutionTarget(requested.registration(), label)
                    .map(workers::contains)
                    .orElse(true))
            .isPresent();
  }

  // Only a running attempt on a usable worker can release a job slot or copy place.
  private boolean freesTakenSlots(VariantMedia media, SlotShortage shortage) {
    return lifecycle(media).workerSlot() == shortage.workerSlot()
        && dispatch
            .getJobAttemptControl()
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

  // Only the upload budget starts a new stream session at a variant other than the first-listed
  // one. That variant holds the playlist's place, so a request of another variant can take it.
  void startFirst(VariantMedia media) {
    lifecycle(media).startFirst(media);
    if (!media.label().equals(VariantMedia.firstListed(media.session()))) {
      switches.holdPlaylistPlace(media.label());
    }
  }

  /**
   * Starts the first of the variants that a served playlist lists whose hardware encoder has not
   * failed, unless a listed one runs, and answers whether one runs afterward. Starts none while the
   * stream session waits for its player, or when that first variant waits for recovery (ADR 0104).
   */
  boolean startTopListedUnlessOneRuns(StreamSession session, List<VariantMedia> listed) {
    var running = listed.stream().filter(this::runsOrHasCompleted).findFirst();
    if (running.isPresent()) {
      keepForPlaylist(running.get(), listed);
      return true;
    }

    var top = listed.stream().filter(media -> !hasHardwareEncoderFailed(media)).findFirst();
    if (session.startsAtOrPastMediaEnd()
        || session.waitsForItsPlayer()
        || top.isEmpty()
        || waitsForRecovery(top.get())) {
      return false;
    }

    return startForPlaylist(top.get());
  }

  private boolean startForPlaylist(VariantMedia top) {
    var index = top.currentSegment(switches.latest());
    var refusal = lifecycle(top).startForPlaylist(top, index);
    if (refusal.isPresent()) {
      log.warn(
          "Variant {} of session {} did not start for its playlist at segment {}: {}",
          top.label(),
          top.id(),
          index,
          refusal.get());
      return false;
    }

    switches.holdPlaylistPlace(top.label());
    return true;
  }

  void endPlaylistPlaceWithTheNextMediaRequest() {
    switches.endPlaylistPlaceWithTheNextMediaRequest();
  }

  // Recovery replaces a job attempt for a request of its variant. A variant that stays suspended
  // after the player resumed another one may never get a request, so it does not wait.
  private static boolean waitsForRecovery(VariantMedia media) {
    return media.handle().isPresent() && !media.isSuspended();
  }

  boolean runsOrHasCompleted(VariantMedia media) {
    return runs(media) || lifecycle(media).hasCompleted(media);
  }

  private boolean hasHardwareEncoderFailed(VariantMedia media) {
    return dispatch
        .getJobAttemptControl()
        .hasHardwareEncoderFailed(media.registration(), media.label());
  }

  private boolean runs(VariantMedia media) {
    return dispatch.getJobAttemptControl().isRunning(media.registration(), media.label());
  }

  // A listed variant that runs, as after an initialization request, counts as started for the
  // playlist unless the player plays a listed variant (ADR 0104).
  private void keepForPlaylist(VariantMedia running, List<VariantMedia> listed) {
    if (listed.stream().map(VariantMedia::label).noneMatch(switches::plays)) {
      switches.holdPlaylistPlace(running.label());
    }
  }

  // Present when the start was refused, with the shortage seen before it. Another stream session
  // can take the last place after that look, so a refused start may show no shortage.
  Optional<SlotShortage> startOnDemand(VariantMedia media, SegmentRequest request) {
    var variant = lifecycle(media);
    if (!variant.needsOnDemandStart(media, request.segmentName())) {
      return Optional.empty();
    }

    var index = media.requestedIndex(request.segmentName(), switches.latest());
    var shortage =
        dispatch.shortage(VariantDispatcher.requirements(media.session(), media.label()));
    var refusal = variant.startOnDemand(media, request, index);
    if (refusal.isPresent() && shortage.any() && makeRoomFor(request, media, shortage)) {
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
    return Optional.of(shortage);
  }

  // The newest media-segment request stops this start's other variants. An initialization request
  // stops only the variant that holds the playlist's place (ADR 0089).
  private boolean makeRoomFor(SegmentRequest request, VariantMedia media, SlotShortage shortage) {
    return switches.newest(request)
        ? makeRoom(media, shortage)
        : switches.mayTakePlaylistPlace(request) && takePlaylistPlace(media, shortage);
  }

  // The variant that takes the place holds it for the playlist in turn.
  private boolean takePlaylistPlace(VariantMedia requested, SlotShortage shortage) {
    var holder =
        switches
            .playlistPlaceHolder()
            .map(requested::sibling)
            .filter(media -> freesTakenSlots(media, shortage));
    if (holder.isEmpty()) {
      return false;
    }

    var media = holder.get();
    lifecycle(media).stop(media, media.handle().orElseThrow().attemptId());
    switches.holdPlaylistPlace(requested.label());
    dispatch.getRegistry().save(requested.session());
    log.info(
        "Stopped variant {} that session {} started for its playlist to make room for variant {}",
        media.label(),
        requested.id(),
        requested.label());
    return true;
  }

  // Makes room at most once per pass. This stream session's own variants on a full worker stop
  // first (ADR 0089). Only when none of them can stop does the caller stop another stream
  // session's left variant.
  VariantLifecycle.Settled recover(
      VariantMedia media, SegmentRequest request, LeftVariantReclaim reclaim) {
    var variant = lifecycle(media);
    var settled = variant.recover(media, new RecoveryRequest(request, switches, reclaim));
    if (settled instanceof VariantLifecycle.NeedsPlaylistPlace(var shortage)) {
      LeftVariantReclaim reclaimed =
          takePlaylistPlace(media, shortage)
              ? new LeftVariantReclaim.FreedRoomForAnEncode()
              : new LeftVariantReclaim.NothingStopped();
      return variant.recover(media, new RecoveryRequest(request, switches, reclaimed));
    }

    if (!(settled instanceof VariantLifecycle.NeedsRoom(var shortage, var copyClaim))
        || copyClaim.isPresent()
        || !makeRoom(media, shortage)) {
      return settled;
    }

    var freed = new LeftVariantReclaim.FreedRoomForAnEncode();
    return variant.recover(media, new RecoveryRequest(request, switches, freed));
  }
}
