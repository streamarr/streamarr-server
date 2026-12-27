package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Server-side lifecycle of one variant across job attempts. The session mutex protects its position
 * and recovery history. Each operation uses the registry's current session and handles.
 */
@Slf4j
@RequiredArgsConstructor
abstract sealed class VariantLifecycle permits CopyVariantLifecycle, EncodeVariantLifecycle {
  private final VariantDispatcher dispatch;
  private final Clock clock;
  private final WaitForRoom waitForRoom = new WaitForRoom();
  private SegmentRequest positionedBy;
  private VariantDeliveryState delivery;
  private UUID completedAttempt;

  abstract Duration startupAllowance(MediaSegmentTimeline timeline, int start);

  abstract Optional<ShortCopy> shortCopyAfter(VariantMedia media, CompletedJobAttempt completion);

  final Optional<ShortCopy> completed(VariantMedia media, CompletedJobAttempt completion) {
    media
        .current(completion.jobAttemptId())
        .ifPresent(handle -> completedAttempt = handle.attemptId());
    return shortCopyAfter(media, completion);
  }

  /**
   * Whether the variant's job attempt has stored its last segment. A variant that then failed, as
   * when no worker took a seek to before that job attempt, serves its player no longer.
   */
  final boolean hasCompleted(VariantMedia media) {
    return completedAttempt != null
        && media
            .current(completedAttempt)
            .filter(handle -> handle.status() != TranscodeStatus.FAILED)
            .isPresent();
  }

  final JobAttemptControl jobAttemptControl() {
    return dispatch.getJobAttemptControl();
  }

  final RuntimeStreamSessionRegistry registry() {
    return dispatch.getRegistry();
  }

  final void startFirst(VariantMedia media) {
    dispatch.start(media, media.session().getCurrentSegment());
    if (registry().find(media.registration()).isEmpty()) {
      throw new SessionNotFoundException(media.id());
    }
  }

  final boolean needsOnDemandStart(VariantMedia media, String name) {
    if (media.session().startsAtOrPastMediaEnd()
        || media.handle().isPresent()
        || media.unadvertised(name)
        || jobAttemptControl().hasHardwareEncoderFailed(media.registration(), media.label())) {
      return false;
    }

    return SegmentNames.indexOf(name).isEmpty() || !media.stored(name);
  }

  final Optional<String> startOnDemand(VariantMedia media, SegmentRequest request, int index) {
    var refusal = tryStart(media, index);
    if (refusal.isPresent()) {
      return refusal;
    }

    positionedBy = request;
    log.info(
        "Started variant {} of session {} on demand at segment {}",
        media.label(),
        media.id(),
        index);
    return Optional.empty();
  }

  // No request positions this start, so an earlier one no longer positions the variant.
  final Optional<String> startForPlaylist(VariantMedia media, int index) {
    var refusal = tryStart(media, index);
    if (refusal.isPresent()) {
      return refusal;
    }

    positionedBy = null;
    log.info(
        "Started variant {} of session {} for its playlist at segment {}",
        media.label(),
        media.id(),
        index);
    return Optional.empty();
  }

  private Optional<String> tryStart(VariantMedia media, int index) {
    waitForRoom.startOver();
    try {
      dispatch.start(media, index);
    } catch (TranscodeException refusal) {
      return Optional.of(refusal.getMessage());
    }

    return Optional.empty();
  }

  final boolean stop(VariantMedia media, UUID attemptId) {
    jobAttemptControl().stopVariant(media.registration(), media.label(), attemptId);
    return retire(media, attemptId);
  }

  private boolean retire(VariantMedia media, UUID attemptId) {
    // Only a recovery of this job attempt would read it.
    jobAttemptControl().takeStopToMakeRoom(media.registration(), attemptId);
    return media.runningJobAttempt().removeIfCurrent(attemptId);
  }

  // As after the server's stop of its own left variant, no request starts it again until the player
  // returns to it (ADR 0089).
  private Optional<Settled> retiredLeftVariantThatMadeRoom(
      VariantMedia media, RecoveryRequest request) {
    if (!request.asksForAnotherVariantThanTheLatest()) {
      return Optional.empty();
    }

    return media
        .handle()
        .map(TranscodeHandle::attemptId)
        .filter(attemptId ->
            jobAttemptControl().takeStopToMakeRoom(media.registration(), attemptId).isPresent())
        .map(attemptId -> {
          retire(media, attemptId);
          return new Finished(RecoveryResult.VARIANT_NOT_RUNNING);
        });
  }

  // A producer can already have ended. Only its own handle may be retired or replaced.
  private boolean stopAndCheckCurrentAttempt(VariantMedia media, UUID expected) {
    jobAttemptControl().stopVariant(media.registration(), media.label(), expected);
    return media.current(expected).isPresent();
  }

  private boolean exhaust(VariantMedia observed, UUID attemptId) {
    var media = observed.refresh(registry()).orElse(null);
    if (media == null || media.current(attemptId).isEmpty()) {
      return false;
    }

    jobAttemptControl().stopVariant(media.registration(), media.label(), attemptId);
    return media.runningJobAttempt().markFailed(attemptId);
  }

  private VariantDeliveryState tracking() {
    if (delivery == null) {
      delivery = new VariantDeliveryState();
    }

    return delivery;
  }

  /** The worker started the current job attempt, which has found room even if it ends at once. */
  final void startConfirmed() {
    waitForRoom.startOver();
  }

  final void progress(TranscodeHandle current) {
    tracking().restartStallClock(current, clock.instant());
    waitForRoom.startOver();
  }

  // A stored segment does not end the wait for room: the late upload of an earlier job attempt can
  // have stored it. The job attempt's own upload has reported its progress before.
  private void syncProgress(VariantMedia media, TranscodeHandle handle) {
    tracking().syncProgress(handle, media::stored, clock.instant());
  }

  // A new request never joins a wait that has ended, and one that moves the variant begins another
  // start.
  private void joinWaitForRoom(VariantMedia media, SegmentRequest request) {
    var waitedTooLong = hasWaitedTooLongForRoom(media);
    if (waitForRoom.isFirstLookOf(request)
        && (waitedTooLong
            || waitForRoom.isExhausted()
            || movesVariant(media, request.segmentName()))) {
      waitForRoom.startOver();
    }

    waitForRoom.looked(request);
  }

  private static boolean movesVariant(VariantMedia media, String name) {
    return !media.unadvertised(name) && media.moveFor(name) != VariantMedia.Move.NONE;
  }

  private boolean hasWaitedTooLongForRoom(VariantMedia media) {
    return roomDeadline(media).filter(deadline -> !clock.instant().isBefore(deadline)).isPresent();
  }

  private Optional<Instant> roomDeadline(VariantMedia media) {
    return hasStarted(media)
        ? Optional.empty()
        : waitForRoom.deadline(media.source().untrackedTimeout());
  }

  // A worker's report ends the wait for room under the session mutex, which can come later than the
  // deadline. The job attempt itself knows at once that it has started.
  private boolean hasStarted(VariantMedia media) {
    return media
        .handle()
        .filter(handle -> jobAttemptControl().hasStarted(handle.attemptId()))
        .isPresent();
  }

  final Duration timeUntilStall(VariantMedia media) {
    if (delivery == null) {
      return media.source().untrackedTimeout();
    }

    var stall = delivery.stallDeadline(media.stallThreshold(), startupThreshold(media));
    var deadline = roomDeadline(media).filter(stall::isAfter).orElse(stall);
    var remaining = Duration.between(clock.instant(), deadline);
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  private Duration startupThreshold(VariantMedia media) {
    return media.stallThreshold().plus(startupAllowance(media.timeline(), delivery.runStart()));
  }

  private boolean runsWithoutStall(boolean running, VariantMedia media) {
    return running
        && !hasWaitedTooLongForRoom(media)
        && !delivery.hasStalled(media.stallThreshold(), startupThreshold(media), clock.instant());
  }

  final boolean canProduceWithoutRelocation(VariantMedia media, int index) {
    return media.handle().isPresent()
        && jobAttemptControl().isRunning(media.registration(), media.label())
        && media.attemptToRelocate(SegmentNames.mediaSegmentName(index)).isEmpty();
  }

  private boolean position(VariantMedia media, VariantMedia.Move move, RecoveryRequest request) {
    var segment = request.segment();
    return switch (move) {
      case NONE -> false;
      case RESUME -> resume(media, media.requestedIndex(segment.segmentName(), request.latest()));
      case RELOCATE -> relocate(media, segment);
    };
  }

  private boolean resume(VariantMedia media, int index) {
    if (!media.session().isSuspended()) {
      return false;
    }

    dispatch.start(media, index);
    registry().touch(media.registration(), Instant.now());
    log.info(
        "Resumed variant {} of suspended session {} at segment {}",
        media.label(),
        media.id(),
        index);
    return true;
  }

  private boolean relocate(VariantMedia media, SegmentRequest request) {
    var name = request.segmentName();
    var observed = media.attemptToRelocate(name);
    if (observed.isEmpty() || media.stored(name)) {
      return false;
    }

    var index = SegmentNames.indexOf(name).orElseThrow();
    // A failed dispatch still leaves the seek for recovery to finish.
    dispatch.seekStarted(media, request);
    if (!stopAndCheckCurrentAttempt(media, observed.get().attemptId())) {
      return false;
    }

    dispatch.start(media, index);
    registry().touch(media.registration(), Instant.now());
    log.info("Relocated variant {} of session {} to segment {}", media.label(), media.id(), index);
    return true;
  }

  private enum Positioning {
    UNCHANGED,
    MOVED,
    FAILED
  }

  private Positioning tryPosition(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    if (SegmentNames.indexOf(name).isEmpty() && !media.session().isSuspended()) {
      return Positioning.UNCHANGED;
    }

    try {
      var move = media.moveFor(name);
      if (move == VariantMedia.Move.NONE) {
        return Positioning.UNCHANGED;
      }

      var current = media.refresh(registry()).orElse(null);
      if (current != null && position(current, move, request)) {
        positionedBy = request.segment();
        return Positioning.MOVED;
      }

      return Positioning.UNCHANGED;
    } catch (TranscodeException e) {
      positionedBy = request.segment();
      log.warn(
          "Positioning failed for session {} segment {}: {}", media.id(), name, e.getMessage());
      return Positioning.FAILED;
    }
  }

  // Where one recovery pass ends.
  sealed interface Settled permits Finished, NeedsRoom, NeedsPlaylistPlace {}

  record Finished(@NonNull RecoveryResult result) implements Settled {}

  // Every worker that can run the variant is full, and one of the stream session's other variants
  // may make room there.
  record NeedsRoom(@NonNull Set<ExecutionTargetId> fullWorkers) implements Settled {}

  // The request may take the place of the variant that the server started for the playlist, and
  // recovers once more whether or not it does (ADR 0089).
  record NeedsPlaylistPlace(@NonNull Set<ExecutionTargetId> fullWorkers) implements Settled {}

  // The workers found full in this pass are skipped until it ends: each keeps its try (ADR 0019).
  private record Pending(
      @NonNull RecoveryRequest request,
      int index,
      @NonNull Positioning positioning,
      @NonNull Set<ExecutionTargetId> fullTargets) {}

  @Builder
  record ReplacementAttempt(
      @NonNull VariantMedia media,
      @NonNull Pending pending,
      @NonNull ExecutionTargetId target,
      @NonNull PreemptionPolicy preemptionPolicy,
      int start,
      int firstUnstored) {}

  final Settled recover(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    var end = RecoveryResult.answerPastTheEnd(media.session(), name);
    if (end.isPresent()) {
      return new Finished(end.get());
    }

    joinWaitForRoom(media, request.segment());
    var asksForNoChange = asksForNoChange(media, request);
    if (asksForNoChange) {
      syncProgress(media, media.handle().orElseThrow());
    }

    // Nothing starts or stops for such a request, so it does not wait for another stream session's
    // dispatch. A wake that the request took before this answer tells it when the job attempt ends.
    if (asksForNoChange
        && runsWithoutStall(
            jobAttemptControl().isRunningWithoutKnownFailure(media.registration(), media.label()),
            media)) {
      return new Finished(RecoveryResult.WAITING);
    }

    if (failedTerminally(media)) {
      media.handle().ifPresent(handle -> exhaust(media, handle.attemptId()));
      return new Finished(RecoveryResult.FAILED_TERMINALLY);
    }

    if (jobAttemptControl().hasHardwareEncoderFailed(media.registration(), media.label())) {
      return new Finished(RecoveryResult.HARDWARE_ENCODER_FAILED);
    }

    if (media.unadvertised(name)) {
      return new Finished(RecoveryResult.SEGMENT_NOT_ADVERTISED);
    }

    if (media.stored(name)) {
      return new Finished(RecoveryResult.WAITING);
    }

    var retired = retiredLeftVariantThatMadeRoom(media, request);
    if (retired.isPresent()) {
      return retired.get();
    }

    if (media.handle().isEmpty()) {
      return new Finished(
          startMakingRoom(media, request)
              ? RecoveryResult.WAITING
              : RecoveryResult.VARIANT_NOT_RUNNING);
    }

    if (positionedBy != null
        && positionedBy.arrival() > request.segment().arrival()
        && media.moveFor(name) != VariantMedia.Move.NONE) {
      log.info(
          "Ended the request for {} of session {}: a newer request positioned variant {}",
          name,
          media.id(),
          media.label());
      return new Finished(RecoveryResult.SUPERSEDED);
    }

    return recoverPositioned(media, request);
  }

  // An on-demand start found every worker full before the variant had a job attempt.
  private boolean startMakingRoom(VariantMedia media, RecoveryRequest request) {
    if (!request.makesRoomOnceRefused(media.session())) {
      return false;
    }

    var index = media.requestedIndex(request.segment().segmentName(), request.latest());
    var observed = dispatch.fullWorkers(media);
    // A job slot can have become free since the refusal.
    if (observed.isEmpty() && startOnDemand(media, request.segment(), index).isEmpty()) {
      return true;
    }

    // A slot that becomes free now changes nothing: its worker still takes the start.
    var fullWorkers = observed.isEmpty() ? dispatch.fullWorkers(media) : observed;
    for (var worker : dispatch.workersThatMakeRoom(fullWorkers)) {
      if (startMakingRoomOn(worker, media, index).isEmpty()) {
        waitForRoom.refused(clock.instant());
        positionedBy = request.segment();
        log.info(
            "Asked full worker {} to make room for session {} variant {} at segment {}",
            worker.value(),
            media.id(),
            media.label(),
            index);
        return true;
      }
    }

    return false;
  }

  private static boolean asksForNoChange(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    return media.handle().isPresent() && !media.unadvertised(name) && !movesVariant(media, name);
  }

  private Settled recoverPositioned(VariantMedia media, RecoveryRequest request) {
    var positioning = tryPosition(media, request);
    var handle = media.handle().orElseThrow();
    var state = tracking();
    var pending =
        new Pending(
            request,
            media.requestedIndex(request.segment().segmentName(), request.latest()),
            positioning,
            new HashSet<>());
    var ended = resultUnlessReopened(media, handle);
    if (ended.isPresent()) {
      return new Finished(ended.get());
    }

    if (request.ownRoom() == OwnRoom.MADE) {
      state.retryFullTargets();
    }

    return observe(media, pending);
  }

  private Settled observe(VariantMedia observed, Pending pending) {
    var media = observed.refresh(registry()).orElse(null);
    if (media == null) {
      return new Finished(RecoveryResult.SESSION_GONE);
    }

    var handle = media.handle().orElseThrow();
    syncProgress(media, handle);
    var running = jobAttemptControl().isRunning(media.registration(), media.label());
    var reason = replacementReason(running, pending.positioning(), media.session());
    if (runsWithoutStall(running, media) || !isReplaceableStatus(handle, media.session(), reason)) {
      return new Finished(RecoveryResult.WAITING);
    }

    var eligible = dispatch.targets(media);
    // Publication does not need the session mutex and may advance during discovery.
    syncProgress(media, handle);
    var request = pending.request();
    if (runsWithoutStall(running, media) || media.stored(request.segment().segmentName())) {
      return new Finished(RecoveryResult.WAITING);
    }

    if (hasWaitedTooLongForRoom(media)) {
      return endingTheWaitForRoom(media, handle.attemptId());
    }

    var settled = settledByStopToMakeRoom(media, pending);
    if (settled.isPresent()) {
      return settled.get();
    }

    // A worker that already runs its maximum refused the job attempt as full (ADR 0089).
    var refusingWorker =
        jobAttemptControl().takeStartRefusedAsFull(media.registration(), handle.attemptId());
    refusingWorker.ifPresent(_ -> waitForRoom.refused(clock.instant()));
    delivery.observeRefusal(handle.attemptId(), refusingWorker);
    delivery.fullTargets().stream().filter(eligible::contains).forEach(pending.fullTargets()::add);
    var untried = delivery.nextTarget(eligible, pending.fullTargets());
    var room = untried.isPresent() ? Optional.<Settled>empty() : roomToAskFor(media, pending);
    if (room.isPresent()) {
      return room.get();
    }

    var asked =
        untried.isPresent() ? Optional.<ExecutionTargetId>empty() : workerToAsk(media, pending);
    var target = untried.or(() -> asked);
    if (target.isEmpty()) {
      return settledByStopToMakeRoom(media, pending)
          .orElseGet(() -> exhaustedEveryWorker(media, handle.attemptId(), pending, eligible));
    }

    var start =
        media.includingMissingAudio(delivery.runStart(), positioningStart(media, pending.index()));
    // An immediate publication by this dispatch must count as new progress.
    var firstUnstored = media.firstUnstored(start);
    var current = media.refresh(registry()).orElse(null);
    if (current == null) {
      return new Finished(RecoveryResult.SESSION_GONE);
    }

    if (current.stored(request.segment().segmentName())
        || !stopForReplacement(current, handle.attemptId(), reason)) {
      return new Finished(RecoveryResult.WAITING);
    }

    // The job attempt has ended now, so no later report can say that it made room.
    var madeRoom = settledByStopToMakeRoom(current, pending);
    if (madeRoom.isPresent()) {
      return madeRoom.get();
    }

    delivery.knowTargets(eligible);
    return replace(
        ReplacementAttempt.builder()
            .media(current)
            .pending(pending)
            .target(target.get())
            .preemptionPolicy(
                asked.map(_ -> PreemptionPolicy.LEFT_VARIANT).orElse(PreemptionPolicy.NEVER))
            .start(start)
            .firstUnstored(firstUnstored)
            .build());
  }

  // The worker of a job attempt that never started keeps its try, whether it refused too late or
  // has not answered. Neither one failed the variant (ADR 0019, ADR 0089).
  private Settled endingTheWaitForRoom(VariantMedia media, UUID attemptId) {
    waitForRoom.exhausted(true);
    // A refusal can arrive between the two looks, and the worker then runs no job attempt anymore.
    var asked = jobAttemptControl().runningExecutionTarget(media.registration(), media.label());
    jobAttemptControl()
        .takeStartRefusedAsFull(media.registration(), attemptId)
        .or(() -> asked)
        .ifPresent(delivery::observeUnconfirmedStart);
    log.warn(
        "Recovery of session {} variant {} ended: no worker started a job attempt before the wait for room ended",
        media.id(),
        media.label());
    return endingWithoutAReplacement(media, attemptId, RecoveryResult.NO_WORKER_AVAILABLE);
  }

  // A left variant ends. Any other one keeps its worker's try and looks for a worker once more.
  private Optional<Settled> settledByStopToMakeRoom(VariantMedia media, Pending pending) {
    if (pending.request().asksForAnotherVariantThanTheLatest()) {
      return retiredLeftVariantThatMadeRoom(media, pending.request());
    }

    var stoppingWorker =
        media
            .handle()
            .flatMap(handle ->
                jobAttemptControl().takeStopToMakeRoom(media.registration(), handle.attemptId()));
    stoppingWorker.ifPresent(delivery::observeStopToMakeRoom);
    return stoppingWorker.map(_ -> observe(media, pending));
  }

  // Asks for room only once every remaining worker refused as full, and only on those workers, so
  // a free job slot elsewhere starts the attempt before any variant stops (ADR 0089).
  private Optional<Settled> roomToAskFor(VariantMedia media, Pending pending) {
    var request = pending.request();
    if (pending.fullTargets().isEmpty() || request.ownRoom() != OwnRoom.NOT_LOOKED_FOR) {
      return Optional.empty();
    }

    if (request.switches().mayTakePlaylistPlace(request.segment())) {
      return Optional.of(new NeedsPlaylistPlace(Set.copyOf(pending.fullTargets())));
    }

    // Only a worker's refusal at its maximum lets any other initialization request stop a producer.
    var refusedAtMaximum =
        pending.fullTargets().stream().anyMatch(delivery.fullTargets()::contains);
    var makesRoom =
        refusedAtMaximum
            ? request.makesRoomOnceRefused(media.session())
            : request.makesRoomForReplacementAttempt();
    return makesRoom ? Optional.of(needsRoom(media, pending)) : Optional.empty();
  }

  private static NeedsRoom needsRoom(VariantMedia media, Pending pending) {
    log.info(
        "No job slot is free on {} to replace the producer of session {} variant {}: looking for another variant of the session to stop there",
        pending.fullTargets(),
        media.id(),
        media.label());
    return new NeedsRoom(Set.copyOf(pending.fullTargets()));
  }

  // The server found nothing to stop, so each full worker that makes room is asked once.
  private Optional<ExecutionTargetId> workerToAsk(VariantMedia media, Pending pending) {
    if (!pending.request().makesRoomOnceRefused(media.session())) {
      return Optional.empty();
    }

    return waitForRoom.nextToAsk(dispatch.workersThatMakeRoom(pending.fullTargets()));
  }

  private Settled exhaustedEveryWorker(
      VariantMedia media, UUID attemptId, Pending pending, Set<ExecutionTargetId> eligible) {
    if (pending.fullTargets().isEmpty()) {
      waitForRoom.exhausted(true);
      log.warn(
          "Recovery of session {} variant {} has no untried execution target: tried {}, eligible {}",
          media.id(),
          media.label(),
          delivery.attemptedTargets(),
          eligible);
      return endingWithoutAReplacement(media, attemptId, resultWithoutAnUntriedTarget(eligible));
    }

    // Each full worker keeps its try, so the next request tries it again (ADR 0019).
    waitForRoom.exhausted(pending.request().makesRoomOnceRefused(media.session()));
    log.warn(
        "Recovery of session {} variant {} found no free job slot on {}",
        media.id(),
        media.label(),
        pending.fullTargets());
    return endingWithoutAReplacement(media, attemptId, RecoveryResult.NO_WORKER_AVAILABLE);
  }

  // A failed variant reopens only for a connected worker that has a try left. A wait that found no
  // room answers each request that joined it, so only a new one tries a full worker again.
  private Optional<RecoveryResult> resultUnlessReopened(
      VariantMedia media, TranscodeHandle handle) {
    if (handle.status() != TranscodeStatus.FAILED) {
      return Optional.empty();
    }

    var eligible = dispatch.targets(media);
    if (waitForRoom.foundNoRoom() && tracking().nextTarget(eligible, Set.of()).isPresent()) {
      return Optional.of(RecoveryResult.NO_WORKER_AVAILABLE);
    }

    if (tracking().reopenForUntriedTarget(eligible, handle, clock.instant())) {
      return Optional.empty();
    }

    return Optional.of(resultWithoutAnUntriedTarget(eligible));
  }

  private RecoveryResult resultWithoutAnUntriedTarget(Set<ExecutionTargetId> eligible) {
    return delivery.failedOnEvery(eligible)
        ? RecoveryResult.EXHAUSTED
        : RecoveryResult.NO_WORKER_AVAILABLE;
  }

  private Settled endingWithoutAReplacement(
      VariantMedia media, UUID attemptId, RecoveryResult result) {
    // A worker can report a final failure meanwhile, and every worker then refuses the variant.
    var answer = failedTerminally(media) ? RecoveryResult.FAILED_TERMINALLY : result;
    return new Finished(exhaust(media, attemptId) ? answer : RecoveryResult.WAITING);
  }

  private boolean failedTerminally(VariantMedia media) {
    return jobAttemptControl().terminalFailure(media.registration(), media.label()).isPresent();
  }

  // Until the newest positioning request is stored a replacement attempt must be able to serve
  // it. Once stored, follow the first gap in video output instead (ADR 0019).
  private int positioningStart(VariantMedia media, int requested) {
    if (positionedBy == null) {
      return requested;
    }

    var newest = SegmentNames.indexOf(positionedBy.segmentName());
    if (newest.isEmpty()) {
      return requested;
    }

    return media.stored(positionedBy.segmentName())
        ? delivery.frontier()
        : Math.min(requested, newest.getAsInt());
  }

  private Settled replace(ReplacementAttempt attempt) {
    var refusal = dispatchReplacementAttempt(attempt);
    if (refusal.isEmpty()) {
      return new Finished(RecoveryResult.WAITING);
    }

    return afterRefusal(attempt, refusal.get());
  }

  private boolean stopForReplacement(VariantMedia media, UUID observed, ReplacementReason reason) {
    if (media
        .current(observed)
        .filter(handle -> isReplaceableStatus(handle, media.session(), reason))
        .isEmpty()) {
      return false;
    }

    // Only an observed stall licenses stopping a live producer.
    return reason == ReplacementReason.STALLED
        ? stopAndCheckCurrentAttempt(media, observed)
        : !jobAttemptControl().isRunning(media.registration(), media.label());
  }

  private Optional<StartRefusal> dispatchReplacementAttempt(ReplacementAttempt attempt) {
    var media = attempt.media();
    var target = attempt.target();
    var refusal = dispatchTo(attempt);
    if (refusal.isPresent()) {
      return refusal;
    }

    var accepted = media.handle().orElseThrow();
    delivery.trackReplacement(target, accepted, attempt.firstUnstored(), clock.instant());
    log.info(
        "Replaced producer for session {} variant {} on target {} at segment {} (attempt {})",
        media.id(),
        media.label(),
        target.value(),
        attempt.start(),
        accepted.attemptId());
    return Optional.empty();
  }

  private Optional<StartRefusal> dispatchTo(ReplacementAttempt attempt) {
    return switch (attempt.preemptionPolicy()) {
      case NEVER -> dispatch.startOn(attempt.target(), attempt.media(), attempt.start());
      case LEFT_VARIANT -> startMakingRoomOn(attempt.target(), attempt.media(), attempt.start());
    };
  }

  private Optional<StartRefusal> startMakingRoomOn(
      ExecutionTargetId worker, VariantMedia media, int index) {
    waitForRoom.asked(worker);
    var refusal = dispatch.startMakingRoomOn(worker, media, index);
    if (refusal.isEmpty()) {
      waitForRoom.makesRoomFor(media.handle().orElseThrow().attemptId());
    }

    return refusal;
  }

  /** What the first start of a new stream session has come to, once a recovery pass looked. */
  final RoomForFirstStart roomForFirstStart(VariantMedia media, RecoveryResult looked) {
    return switch (looked) {
      case WAITING -> isMakingRoom(media) ? RoomForFirstStart.AWAITED : RoomForFirstStart.FOUND;
      case VARIANT_NOT_RUNNING -> RoomForFirstStart.NONE;
      case EXHAUSTED, NO_WORKER_AVAILABLE ->
          waitForRoom.foundNoRoom() ? RoomForFirstStart.NONE : RoomForFirstStart.FOUND;
      case FAILED_TERMINALLY,
          HARDWARE_ENCODER_FAILED,
          SUPERSEDED,
          SESSION_GONE,
          SEGMENT_NOT_ADVERTISED,
          PAST_THE_NORMAL_END,
          PAST_A_FAILED_COPY ->
          RoomForFirstStart.FOUND;
    };
  }

  /** Whether the variant has a job attempt that waits for no worker to make room. */
  final boolean hasFoundRoom(VariantMedia media) {
    return media.handle().isPresent() && !isMakingRoom(media);
  }

  private boolean isMakingRoom(VariantMedia media) {
    return media
        .handle()
        .map(TranscodeHandle::attemptId)
        .filter(waitForRoom::isMakingRoomFor)
        .filter(_ -> !hasStarted(media))
        .isPresent();
  }

  private Settled afterRefusal(ReplacementAttempt attempt, StartRefusal reason) {
    var media = attempt.media();
    var pending = attempt.pending();
    log.warn(
        "Execution target {} refused replacement for session {} variant {}: {}",
        attempt.target().value(),
        media.id(),
        media.label(),
        reason);
    if (reason == StartRefusal.NO_FREE_JOB_SLOT) {
      pending.fullTargets().add(attempt.target());
      waitForRoom.refused(clock.instant());
      return observe(media, pending);
    }

    // A worker that can no longer run the variant keeps its try until it can again.
    if (dispatch.targets(media).contains(attempt.target())) {
      delivery.markRefused(attempt.target());
    }

    return observe(media, pending);
  }

  private static ReplacementReason replacementReason(
      boolean running, Positioning positioning, StreamSession session) {
    if (running) {
      return ReplacementReason.STALLED;
    }

    if (positioning == Positioning.FAILED && session.isSuspended()) {
      return ReplacementReason.RESUME_FAILED;
    }

    return ReplacementReason.DEAD;
  }

  private enum ReplacementReason {
    DEAD,
    STALLED,
    RESUME_FAILED
  }

  /**
   * A suspended handle is the planned-suspension fence: replaceable only after the caller's resume
   * failed, or while the session is part-suspended. FAILED stays replaceable so the new-target
   * reset can revive the exhausted attempt.
   */
  private static boolean isReplaceableStatus(
      TranscodeHandle handle, StreamSession session, ReplacementReason reason) {
    return switch (handle.status()) {
      case ACTIVE, FAILED -> true;
      case SUSPENDED -> reason == ReplacementReason.RESUME_FAILED || !session.isSuspended();
      case STARTING, SEEKING, STOPPED -> false;
    };
  }
}
