package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.StreamSession;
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
            copiesVideo(media)
                ? new CopyVariantLifecycle(dispatch, clock)
                : new EncodeVariantLifecycle(dispatch, clock));
  }

  Duration timeUntilStall(VariantMedia media) {
    var existing = variants.get(media.label());
    return existing == null ? media.source().untrackedTimeout() : existing.timeUntilStall(media);
  }

  void keepForSwitchBack(VariantMedia requested, int index) {
    var playing =
        switches
            .selection()
            .flatMap(VariantSwitchState::playingLabel)
            .filter(label -> !label.equals(requested.label()))
            .map(requested::sibling);
    var kept = withPlaylistPlaceHolder(requested.label());
    playing
        .filter(sibling -> lifecycle(sibling).canProduceWithoutRelocation(sibling, index))
        .ifPresent(sibling -> kept.add(sibling.label()));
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

  // Stops this stream session's other variants on these full workers (ADR 0089).
  private boolean makeRoomOn(Set<ExecutionTargetId> fullWorkers, VariantMedia requested) {
    if (fullWorkers.isEmpty()) {
      return false;
    }

    var kept =
        requested.session().getVariantHandles().keySet().stream()
            .filter(label ->
                label.equals(requested.label())
                    || !takesAPlaceFor(requested, fullWorkers, requested.sibling(label)))
            .collect(Collectors.toSet());
    var stopped = stopExcept(requested, kept);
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

  // A copy and an encode take different places on a worker, so neither makes room for the other.
  private boolean takesAPlaceFor(
      VariantMedia requested, Set<ExecutionTargetId> fullWorkers, VariantMedia running) {
    return copiesVideo(running) == copiesVideo(requested) && runsOnOneOf(fullWorkers, running);
  }

  private static boolean copiesVideo(VariantMedia media) {
    return media.session().decisionOf(media.label()).transcodeMode().copiesVideo();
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

  // Only the upload budget starts a new stream session at a variant other than the first-listed
  // one. That variant holds the playlist's place, so a request of another variant can take it, and
  // it holds it before its start, so that a refused start can ask full workers for room (ADR 0089).
  void startFirst(VariantMedia media) {
    if (media.label().equals(VariantMedia.firstListed(media.session()))) {
      switches.endPlaylistPlace();
    } else {
      switches.holdPlaylistPlace(media.label());
    }

    lifecycle(media).startFirst(media);
  }

  /**
   * As {@link #startFirst}, for an encode in a copy's place. Until its player requests a media
   * segment, the copy plays instead of a request that asks for room (ADR 0104).
   */
  void startFirstInPlaceOfACopy(VariantMedia encode) {
    startFirst(encode);
    switches.askForRoomOnlyForMedia();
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

  /**
   * A playlist that lists the first-listed variant needs no other one. A variant that runs for an
   * earlier playlist keeps its place until the next media-segment request (ADR 0089).
   */
  void endPlaylistPlaceOnceUnused(VariantMedia firstListed) {
    var started = switches.startedForThePlaylist().map(firstListed::sibling);
    if (started.filter(this::runs).isPresent()) {
      switches.endPlaylistPlaceWithTheNextMediaRequest();
    } else {
      switches.endPlaylistPlace();
    }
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

  // Answers why the variant could not start, or nothing when it started or needed no start.
  Optional<String> startOnDemand(VariantMedia media, SegmentRequest request) {
    var variant = lifecycle(media);
    if (!variant.needsOnDemandStart(media, request.segmentName())) {
      return Optional.empty();
    }

    var index = media.requestedIndex(request.segmentName(), switches.latest());
    var fullWorkers = dispatch.fullWorkers(media);
    var refusal = variant.startOnDemand(media, request, index);
    if (refusal.isPresent() && makeRoomFor(request, media, fullWorkers)) {
      refusal = startInFreedRoom(media, request, index);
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

  // A variant that takes the playlist's place holds it for the playlist in turn, once it starts.
  private Optional<String> startInFreedRoom(VariantMedia media, SegmentRequest request, int index) {
    var refusal = lifecycle(media).startOnDemand(media, request, index);
    if (refusal.isEmpty() && !switches.newest(request)) {
      switches.holdPlaylistPlace(media.label());
    }

    return refusal;
  }

  // The newest media-segment request stops this start's other variants. An initialization request
  // stops only the variant that holds the playlist's place (ADR 0089).
  private boolean makeRoomFor(
      SegmentRequest request, VariantMedia media, Set<ExecutionTargetId> fullWorkers) {
    return switches.newest(request)
        ? makeRoomOn(fullWorkers, media)
        : switches.mayTakePlaylistPlace(request) && vacatePlaylistPlace(fullWorkers, media);
  }

  private boolean vacatePlaylistPlace(Set<ExecutionTargetId> fullWorkers, VariantMedia requested) {
    var holder =
        switches
            .playlistPlaceHolder()
            .map(requested::sibling)
            .filter(media -> takesAPlaceFor(requested, fullWorkers, media));
    if (holder.isEmpty()) {
      return false;
    }

    var media = holder.get();
    lifecycle(media).stop(media, media.handle().orElseThrow().attemptId());
    switches.vacatePlaylistPlace();
    log.info(
        "Stopped variant {} that session {} started for its playlist to make room for variant {}",
        media.label(),
        requested.id(),
        requested.label());
    return true;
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
      case VariantLifecycle.NeedsPlaylistPlace(var fullWorkers) ->
          recoverInPlaylistPlace(media, request, fullWorkers);
    };
  }

  private RecoveryResult recoverInPlaylistPlace(
      VariantMedia media, RecoveryRequest request, Set<ExecutionTargetId> fullWorkers) {
    var vacated = vacatePlaylistPlace(fullWorkers, media);
    var result = recover(media, request.havingLookedForRoom(vacated));
    if (vacated && runs(media)) {
      switches.holdPlaylistPlace(media.label());
    }

    return result;
  }
}
