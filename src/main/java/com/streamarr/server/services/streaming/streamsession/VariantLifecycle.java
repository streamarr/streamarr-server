package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.LeftVariantStop;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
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
  private SegmentRequest positionedBy;
  private VariantDeliveryState delivery;
  private UUID completedAttempt;

  abstract Duration startupAllowance(MediaSegmentTimeline timeline, int start);

  abstract SlotShortage.WorkerSlot workerSlot();

  abstract Optional<ShortCopy> shortCopyAfter(VariantMedia media, CompletedJobAttempt completion);

  abstract Optional<Settled> waitForCopyPlace(
      UUID attempt, RecoveryRequest request, StreamSession session);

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
    var session = media.session();
    dispatch.start(media, session.getCurrentSegment());
    if (registry().find(media.registration()).isEmpty()) {
      throw new SessionNotFoundException(media.id());
    }

    registry().save(session);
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
    try {
      dispatch.start(media, index);
      registry().save(media.session());
    } catch (TranscodeException refusal) {
      return Optional.of(refusal.getMessage());
    }

    return Optional.empty();
  }

  private void saveChange(VariantMedia media) {
    registry().save(media.session());
    media.changed();
  }

  final boolean stop(VariantMedia media, UUID attemptId) {
    jobAttemptControl().stopVariant(media.registration(), media.label(), attemptId);
    return retire(media, attemptId);
  }

  /** As {@link #stop}, but only while the start that lacks room still needs it (ADR 0089). */
  final boolean stopLeft(VariantMedia media, LeftVariantStop stop) {
    return jobAttemptControl().stopLeftVariant(stop) && retire(media, stop.attemptId());
  }

  private static boolean retire(VariantMedia media, UUID attemptId) {
    if (media.current(attemptId).isEmpty()) {
      return false;
    }

    media.session().removeVariantHandle(media.label());
    media.changed();
    return true;
  }

  // A producer can already have ended. Only its own handle may be retired or replaced.
  private boolean stopAndCheckCurrentAttempt(VariantMedia media, UUID expected) {
    jobAttemptControl().stopVariant(media.registration(), media.label(), expected);
    return media.current(expected).isPresent();
  }

  private boolean exhaust(VariantMedia observed, UUID attemptId) {
    var media = observed.refresh(registry()).orElse(null);
    if (media == null) {
      return false;
    }

    var current = media.current(attemptId);
    if (current.isEmpty() || !stopAndCheckCurrentAttempt(media, attemptId)) {
      return false;
    }

    media
        .session()
        .setVariantHandle(media.label(), current.get().withStatus(TranscodeStatus.FAILED));
    saveChange(media);
    return true;
  }

  private VariantDeliveryState tracking() {
    if (delivery == null) {
      delivery = new VariantDeliveryState();
    }

    return delivery;
  }

  final void progress(TranscodeHandle current) {
    tracking().restartStallClock(current, clock.instant());
  }

  final Duration timeUntilStall(VariantMedia media) {
    if (delivery == null) {
      return media.source().untrackedTimeout();
    }

    var deadline = delivery.stallDeadline(media.stallThreshold(), startupThreshold(media));
    var remaining = Duration.between(clock.instant(), deadline);
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  private Duration startupThreshold(VariantMedia media) {
    return media.stallThreshold().plus(startupAllowance(media.timeline(), delivery.runStart()));
  }

  private boolean runsWithoutStall(boolean running, VariantMedia media) {
    return running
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
    registry().save(media.session());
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
    media.seekStarted(request);
    if (!stopAndCheckCurrentAttempt(media, observed.get().attemptId())) {
      return false;
    }

    dispatch.start(media, index);
    registry().touch(media.registration(), Instant.now());
    saveChange(media);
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

  // The request waits while a variant stops to make room, then recovers once more. Another stream
  // session's left variant stops outside the session mutex.
  record NeedsRoom(@NonNull SlotShortage shortage, @NonNull Optional<CopyClaim> copyClaim)
      implements Settled {}

  // The request may take the place of the variant that the server started for the playlist, and
  // recovers once more whether or not it does (ADR 0089).
  record NeedsPlaylistPlace(@NonNull SlotShortage shortage) implements Settled {}

  // A refused copy's job attempt, which other requests wait on until its reclaim ends.
  record CopyClaim(
      @NonNull UUID attempt, @NonNull UUID token, @NonNull Map<UUID, UUID> outstanding) {

    // Ends only this claim, so a late release never ends a newer claim of the same attempt.
    void release() {
      outstanding.remove(attempt, token);
    }
  }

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
      int start,
      int firstUnstored) {}

  final Settled recover(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    var end = RecoveryResult.answerPastTheEnd(media.session(), name);
    if (end.isPresent()) {
      return new Finished(end.get());
    }

    var asksForNoChange = asksForNoChange(media, request);
    if (asksForNoChange) {
      tracking().syncProgress(media.handle().orElseThrow(), media::stored, clock.instant());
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

    if (media.handle().isEmpty()) {
      return new Finished(RecoveryResult.VARIANT_NOT_RUNNING);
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

  private static boolean asksForNoChange(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    return media.handle().isPresent()
        && !request.reclaim().madeRoom()
        && !media.unadvertised(name)
        && media.moveFor(name) == VariantMedia.Move.NONE;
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

    if (request.reclaim().madeRoom()) {
      state.retryFullTargets();
    }

    return observe(media, pending, request.reclaim().retryTarget());
  }

  // Only the first observation of a pass may retry the worker where a left copy stopped: every
  // later one follows a refused replacement attempt.
  private Settled observe(
      VariantMedia observed, Pending pending, Optional<ExecutionTargetId> retryTarget) {
    var media = observed.refresh(registry()).orElse(null);
    if (media == null) {
      return new Finished(RecoveryResult.SESSION_GONE);
    }

    var handle = media.handle().orElseThrow();
    delivery.syncProgress(handle, media::stored, clock.instant());
    var running = jobAttemptControl().isRunning(media.registration(), media.label());
    var reason = replacementReason(running, pending.positioning(), media.session());
    if (runsWithoutStall(running, media) || !isReplaceableStatus(handle, media.session(), reason)) {
      return new Finished(RecoveryResult.WAITING);
    }

    var eligible = dispatch.targets(media);
    // Publication does not need the session mutex and may advance during discovery.
    delivery.syncProgress(handle, media::stored, clock.instant());
    var request = pending.request();
    if (runsWithoutStall(running, media) || media.stored(request.segment().segmentName())) {
      return new Finished(RecoveryResult.WAITING);
    }

    var copyPlace = waitForCopyPlace(handle.attemptId(), request, media.session());
    if (copyPlace.isPresent()) {
      return copyPlace.get();
    }

    // A worker that runs its maximum number of encodes refused the job attempt as full (ADR 0089).
    delivery.observeRefusal(
        handle.attemptId(),
        jobAttemptControl().takeRefusedEncodeStart(media.registration(), handle.attemptId()));
    delivery.fullTargets().stream().filter(eligible::contains).forEach(pending.fullTargets()::add);
    var target =
        retryTarget
            .filter(eligible::contains)
            .or(() -> delivery.nextTarget(eligible, pending.fullTargets()));
    if (target.isEmpty() && !pending.fullTargets().isEmpty()) {
      return afterEveryWorkerRefusedAsFull(media, handle.attemptId(), pending);
    }

    if (target.isEmpty()) {
      log.warn(
          "Recovery of session {} variant {} has no untried execution target: tried {}, eligible {}",
          media.id(),
          media.label(),
          delivery.attemptedTargets(),
          eligible);
      return endingWithoutAReplacement(
          media, handle.attemptId(), resultWithoutAnUntriedTarget(eligible));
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

    delivery.knowTargets(eligible);
    return replace(
        ReplacementAttempt.builder()
            .media(current)
            .pending(pending)
            .target(target.get())
            .start(start)
            .firstUnstored(firstUnstored)
            .build());
  }

  // Asks for room only once every remaining worker refused as full, and only on those workers, so
  // a free job slot elsewhere starts the attempt before any variant stops (ADR 0089).
  private Settled afterEveryWorkerRefusedAsFull(
      VariantMedia media, UUID attemptId, Pending pending) {
    var request = pending.request();
    if (request.reclaim().mayAskForRoom()
        && request.switches().mayTakePlaylistPlace(request.segment())) {
      return new NeedsPlaylistPlace(SlotShortage.workerJobSlots(Set.copyOf(pending.fullTargets())));
    }

    // Only a worker's refusal at its maximum lets any other initialization request stop a producer.
    var refusedAtMaximum =
        pending.fullTargets().stream().anyMatch(delivery.fullTargets()::contains);
    var makesRoom =
        refusedAtMaximum
            ? request.makesRoomForCopy(media.session())
            : request.makesRoomForReplacementAttempt();
    if (request.reclaim().mayAskForRoom() && makesRoom) {
      log.info(
          "No job slot is free on {} to replace the producer of session {} variant {}: looking for a variant to stop there",
          pending.fullTargets(),
          media.id(),
          media.label());
      return new NeedsRoom(
          SlotShortage.workerJobSlots(Set.copyOf(pending.fullTargets())), Optional.empty());
    }

    // Each full worker keeps its try, so the next request tries it again (ADR 0019).
    log.warn(
        "Recovery of session {} variant {} found no free job slot on {}",
        media.id(),
        media.label(),
        pending.fullTargets());
    return endingWithoutAReplacement(media, attemptId, RecoveryResult.NO_WORKER_AVAILABLE);
  }

  // A failed variant reopens only for a connected worker that has a try left.
  private Optional<RecoveryResult> resultUnlessReopened(
      VariantMedia media, TranscodeHandle handle) {
    if (handle.status() != TranscodeStatus.FAILED) {
      return Optional.empty();
    }

    var eligible = dispatch.targets(media);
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
    var refusal = dispatch.replace(media, attempt.start(), target);
    if (refusal.isPresent()) {
      return refusal;
    }

    saveChange(media);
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
      return observe(media, pending, Optional.empty());
    }

    // A worker that can no longer run the variant keeps its try until it can again.
    if (dispatch.targets(media).contains(attempt.target())) {
      delivery.markRefused(attempt.target());
    }

    return observe(media, pending, Optional.empty());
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
