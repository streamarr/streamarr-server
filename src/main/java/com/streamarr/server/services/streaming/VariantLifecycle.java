package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.exceptions.TranscodeLimitReachedException;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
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

  abstract Duration startupAllowance(MediaSegmentTimeline timeline, int start);

  abstract SlotShortage.WorkerSlot workerSlot();

  abstract Optional<ShortCopy> completed(VariantMedia media, CompletedJobAttempt completion);

  abstract Optional<Settled> waitForCopyPlace(
      UUID attempt, RecoveryRequest request, StreamSession session);

  final TranscodeExecutor executor() {
    return dispatch.getExecutor();
  }

  final RuntimeStreamSessionRegistry registry() {
    return dispatch.getRegistry();
  }

  final void startFirst(VariantMedia media) {
    var session = media.session();
    try (var _ =
        dispatch
            .reserve(session)
            .orElseThrow(() -> new TranscodeLimitReachedException(media.id()))) {
      dispatch.start(media, session.getCurrentSegment());
      if (registry().findById(media.id()).isEmpty()) {
        throw new SessionNotFoundException(media.id());
      }

      registry().save(session);
    }
  }

  final boolean needsOnDemandStart(VariantMedia media, String name) {
    if (media.session().isFinishedResume()
        || media.handle().isPresent()
        || media.unadvertised(name)
        || executor().hasHardwareEncoderFailed(media.id(), media.label())) {
      return false;
    }

    return SegmentNames.indexOf(name).isEmpty() || !media.stored(name);
  }

  final Optional<String> startOnDemand(VariantMedia media, SegmentRequest request, int index) {
    var place = dispatch.reserve(media.session());
    if (place.isEmpty()) {
      return Optional.of("the transcode limit is reached");
    }

    try (var _ = place.get()) {
      dispatch.start(media, index);
      registry().save(media.session());
    } catch (TranscodeException refusal) {
      return Optional.of(refusal.getMessage());
    }

    positionedBy = request;
    log.info(
        "Started variant {} of session {} on demand at segment {}",
        media.label(),
        media.id(),
        index);
    return Optional.empty();
  }

  private void saveChange(VariantMedia media) {
    registry().save(media.session());
    media.changed();
  }

  final boolean stop(VariantMedia media, UUID attemptId) {
    if (!stopAndCheckCurrentAttempt(media, attemptId)) {
      return false;
    }

    media.session().removeVariantHandle(media.label());
    media.changed();
    return true;
  }

  // A producer can already have ended. Only its own handle may be retired or replaced.
  private boolean stopAndCheckCurrentAttempt(VariantMedia media, UUID expected) {
    executor().stopVariant(media.id(), media.label(), expected);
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
        && executor().isRunning(media.id(), media.label())
        && media.attemptToRelocate(SegmentNames.mediaSegmentName(index)).isEmpty();
  }

  final boolean position(VariantMedia media, VariantMedia.Position position) {
    return switch (position.move()) {
      case NONE -> false;
      case RESUME -> resume(media, media.requestedIndex(position.name(), position.latest()));
      case RELOCATE -> relocate(media, position.name());
    };
  }

  private boolean resume(VariantMedia media, int index) {
    if (!media.session().isSuspended()) {
      return false;
    }

    dispatch.start(media, index);
    media.session().setLastAccessedAt(Instant.now());
    registry().save(media.session());
    log.info(
        "Resumed variant {} of suspended session {} at segment {}",
        media.label(),
        media.id(),
        index);
    return true;
  }

  private boolean relocate(VariantMedia media, String name) {
    var observed = media.attemptToRelocate(name);
    if (observed.isEmpty() || media.stored(name)) {
      return false;
    }

    var index = SegmentNames.indexOf(name).orElseThrow();
    // A failed dispatch still leaves the seek for recovery to finish.
    media.seekStarted(index);
    if (!stopAndCheckCurrentAttempt(media, observed.get().attemptId())) {
      return false;
    }

    dispatch.start(media, index);
    media.session().setLastAccessedAt(Instant.now());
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
      if (current != null
          && position(current, new VariantMedia.Position(name, move, request.latest()))) {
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

  sealed interface Step permits Settled, Refused {}

  // A step that ends one recovery pass.
  sealed interface Settled extends Step permits Finished, NeedsRoom {}

  record Finished(@NonNull RecoveryResult result) implements Settled {}

  record Refused(
      @NonNull ReplacementAttempt attempt,
      @NonNull StartRefusal reason,
      @NonNull Optional<SlotShortage> shortage)
      implements Step {}

  // The request waits while its caller stops another stream session's left variant outside the
  // session mutex, then recovers once more.
  record NeedsRoom(@NonNull SlotShortage shortage, @NonNull Optional<CopyClaim> copyClaim)
      implements Settled {}

  // A refused copy's job attempt, which other requests wait on until its reclaim ends.
  record CopyClaim(@NonNull UUID attempt, @NonNull Set<UUID> outstanding) {

    // Outside the mutex, even after teardown. Release only the original job attempt's claim.
    void release() {
      outstanding.remove(attempt);
    }
  }

  // A worker found full is skipped for the rest of this pass only: it keeps its try (ADR 0019).
  private record Pending(
      @NonNull RecoveryRequest request,
      int index,
      @NonNull Positioning positioning,
      @NonNull Set<ExecutionTargetId> fullTargets) {

    private Pending withFullTarget(ExecutionTargetId target) {
      var full = new HashSet<>(fullTargets);
      full.add(target);
      return new Pending(request, index, positioning, Set.copyOf(full));
    }

    private Set<ExecutionTargetId> withoutFullTargets(Set<ExecutionTargetId> eligible) {
      return eligible.stream()
          .filter(target -> !fullTargets.contains(target))
          .collect(Collectors.toCollection(LinkedHashSet::new));
    }
  }

  @Builder
  record ReplacementAttempt(
      @NonNull VariantMedia media,
      @NonNull Pending pending,
      @NonNull ExecutionTargetId target,
      int start,
      int firstUnstored) {}

  final Step recover(VariantMedia media, RecoveryRequest request) {
    var name = request.segment().segmentName();
    var end = RecoveryResult.answerPastTheEnd(media.session(), name);
    if (end.isPresent()) {
      return new Finished(end.get());
    }

    if (executor().terminalFailure(media.id()).isPresent()) {
      media.handle().ifPresent(handle -> exhaust(media, handle.attemptId()));
      return new Finished(RecoveryResult.EXHAUSTED);
    }

    if (executor().hasHardwareEncoderFailed(media.id(), media.label())) {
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
        && (media.session().isSuspended() || media.attemptToRelocate(name).isPresent())) {
      log.info(
          "Ended the request for {} of session {}: a newer request positioned variant {}",
          name,
          media.id(),
          media.label());
      return new Finished(RecoveryResult.SUPERSEDED);
    }

    return recoverPositioned(media, request);
  }

  private Step recoverPositioned(VariantMedia media, RecoveryRequest request) {
    var positioning = tryPosition(media, request);
    var handle = media.handle().orElseThrow();
    var state = tracking();
    var pending =
        new Pending(
            request,
            media.requestedIndex(request.segment().segmentName(), request.latest()),
            positioning,
            Set.of());
    if (handle.status() == TranscodeStatus.FAILED
        && !state.reopenForUntriedTarget(dispatch.targets(media), handle, clock.instant())) {
      return new Finished(RecoveryResult.EXHAUSTED);
    }

    return observe(media, pending, request.reclaim().retryTarget());
  }

  // Only the first observation of a pass may retry the worker where a left copy stopped: every
  // later one follows a refused replacement attempt.
  private Step observe(
      VariantMedia observed, Pending pending, Optional<ExecutionTargetId> retryTarget) {
    var media = observed.refresh(registry()).orElse(null);
    if (media == null) {
      return new Finished(RecoveryResult.SESSION_GONE);
    }

    var handle = media.handle().orElseThrow();
    delivery.syncProgress(handle, media::stored, clock.instant());
    var running = executor().isRunning(media.id(), media.label());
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

    var target =
        retryTarget
            .filter(eligible::contains)
            .or(() -> delivery.nextTarget(pending.withoutFullTargets(eligible)));
    if (target.isEmpty() && !pending.fullTargets().isEmpty()) {
      return waitForJobSlot(media, handle.attemptId(), pending.fullTargets());
    }

    if (target.isEmpty()) {
      return exhausted(
          media,
          handle.attemptId(),
          "every eligible execution target in " + delivery.attemptedTargets() + " was tried");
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

    return replace(
        ReplacementAttempt.builder()
            .media(current)
            .pending(pending)
            .target(target.get())
            .start(start)
            .firstUnstored(firstUnstored)
            .build());
  }

  // Every worker left is full. The request waits for a job slot until the stall deadline, then
  // ends as an exhausted recovery does.
  private Step waitForJobSlot(
      VariantMedia media, UUID attemptId, Set<ExecutionTargetId> fullTargets) {
    var now = clock.instant();
    if (!delivery.waitForJobSlot(media.stallThreshold(), startupThreshold(media), now)) {
      return exhausted(
          media, attemptId, "no job slot freed on " + fullTargets + " before the stall deadline");
    }

    log.info(
        "No job slot is free to replace the producer of session {} variant {}: waiting for one until {}",
        media.id(),
        media.label(),
        delivery.stallDeadline(media.stallThreshold(), startupThreshold(media)));
    return new Finished(RecoveryResult.WAITING);
  }

  private Step exhausted(VariantMedia media, UUID attemptId, String reason) {
    if (!exhaust(media, attemptId)) {
      return new Finished(RecoveryResult.WAITING);
    }

    log.warn("Recovery exhausted for session {} variant {}: {}", media.id(), media.label(), reason);
    return new Finished(RecoveryResult.EXHAUSTED);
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

  private Step replace(ReplacementAttempt attempt) {
    var refusal = dispatchReplacementAttempt(attempt).orElse(null);
    if (refusal == null) {
      return new Finished(RecoveryResult.WAITING);
    }

    // Only a slot freed on the worker that refused helps this attempt.
    var shortage =
        Optional.of(SlotShortage.forReplacementAttempt(Set.of(attempt.target())))
            .filter(_ -> refusal == StartRefusal.NO_FREE_JOB_SLOT)
            .filter(_ -> attempt.pending().request().makesRoomForReplacementAttempt());
    return new Refused(attempt, refusal, shortage);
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
        : !executor().isRunning(media.id(), media.label());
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

  final Step retry(Refused refused) {
    var attempt = refused.attempt();
    var retry = dispatchReplacementAttempt(attempt);
    if (retry.isEmpty()) {
      return new Finished(RecoveryResult.WAITING);
    }

    return afterRefusal(new Refused(attempt, retry.get(), refused.shortage()));
  }

  final Step afterRefusal(Refused refused) {
    var attempt = refused.attempt();
    var media = attempt.media();
    var pending = attempt.pending();
    var room = refused.shortage().filter(_ -> pending.request().reclaim().mayAskForRoom());
    if (room.isPresent()) {
      log.info(
          "No job slot is free to replace the producer of session {} variant {}: looking for another stream session's left variant to stop",
          media.id(),
          media.label());
      return new NeedsRoom(room.get(), Optional.empty());
    }

    log.warn(
        "Execution target {} refused replacement for session {} variant {}: {}",
        attempt.target().value(),
        media.id(),
        media.label(),
        refused.reason());
    if (refused.reason() == StartRefusal.NO_FREE_JOB_SLOT) {
      return observe(media, pending.withFullTarget(attempt.target()), Optional.empty());
    }

    delivery.markRefused(attempt.target());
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
