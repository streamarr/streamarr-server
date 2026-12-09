package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.CompletedJobAttempt;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.MediaSegmentTimeline;
import com.streamarr.server.domain.streaming.MediaTimeRange;
import com.streamarr.server.domain.streaming.ShortCopy;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.exceptions.SessionNotFoundException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.exceptions.TranscodeLimitReachedException;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.events.library.UnmeasuredCopyStartedEvent;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;

/**
 * Owns every producer mutation of a stream session, serialized on this service's per-session mutex,
 * startup included, since the session is published before its producers start. A thread holds at
 * most one session's mutex: it releases its own before taking a free one to stop a left variant.
 */
@Slf4j
@Builder
public class ProducerLifecycleService {

  /** Beyond this lead, restarting the encoder beats waiting for it to catch up. */
  private static final Duration FORWARD_RELOCATION_GAP = Duration.ofSeconds(24);

  private static final int FIRST_SEGMENT_ONLY = 1;
  private static final int FIRST_SEGMENT_AND_PREROLL = 2;

  private final TranscodeExecutor transcodeExecutor;
  private final SegmentStore segmentStore;
  private final StreamingProperties properties;
  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final MutexFactory<UUID> sessionMutex;
  private final ServerSettingsService serverSettings;
  @NonNull private final ApplicationEventPublisher eventPublisher;
  @NonNull private final SeekPriority seekPriority;
  @Builder.Default private final Clock clock = Clock.systemUTC();
  private final ConcurrentHashMap<VariantKey, VariantDeliveryState> recoveryStates =
      new ConcurrentHashMap<>();
  private final AtomicLong requestArrivals = new AtomicLong();
  // The newest request that positioned each variant: started it on demand, relocated it or resumed
  // it (ADR 0019).
  private final ConcurrentHashMap<VariantKey, SegmentRequest> newestPositioningRequests =
      new ConcurrentHashMap<>();
  // The newest media-segment request of each stream session, for any variant: where the player is.
  private final ConcurrentHashMap<UUID, SegmentRequest> newestMediaSegmentRequests =
      new ConcurrentHashMap<>();
  // The arrival of the media-segment request that last changed the variant of each stream
  // session's newest media-segment request. An older request of that variant belongs to an earlier
  // switch, which a switch back has abandoned.
  private final ConcurrentHashMap<UUID, Long> newestVariantArrivals = new ConcurrentHashMap<>();
  // The variant that each stream session's player plays: the variant of the last media segment
  // delivered while that variant was the variant of the newest media-segment request (ADR 0019).
  private final ConcurrentHashMap<UUID, String> playingVariants = new ConcurrentHashMap<>();
  // The stream sessions whose left variant runs beside the newest media-segment request's variant.
  // A start or a replacement in any stream session that finds no free slot may stop one of them.
  private final Set<UUID> sessionsKeepingLeftVariant = ConcurrentHashMap.newKeySet();
  // The job attempt of each variant whose refused copy waits while one request stops a left copy
  // for it. Other requests leave that job attempt alone until the stop settles, so none of them
  // exhausts the variant or stops a second left copy.
  private final ConcurrentHashMap<VariantKey, UUID> copyReclaims = new ConcurrentHashMap<>();
  // Evidence that a job attempt passed over an audio rendition's segment, per session and per job
  // attempt, read and written under the session lock (ADR 0043).
  private final ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, PassedOverAttempt>>
      passedOverAttempts = new ConcurrentHashMap<>();
  private final TranscodeLimit transcodeLimit = new TranscodeLimit();

  public enum RecoveryResult {
    WAITING,
    EXHAUSTED,
    SESSION_GONE,
    SEGMENT_NOT_ADVERTISED,
    // A request for another video variant stopped the variant, or its on-demand start failed.
    // Only a new request for the variant starts it again (ADR 0019).
    VARIANT_NOT_RUNNING,
    // A newer request positioned the variant, and the request's segment needs the variant
    // relocated or resumed. Only a request at least as new may relocate or resume it (ADR 0019).
    SUPERSEDED,
    // The segment lies past the normal end of the stream session's short copy, which no job attempt
    // can produce (ADR 0052).
    PAST_THE_NORMAL_END,
    // The segment lies past a short copy that a source stream outlasts, which no job attempt of the
    // copy can produce; the playback session falls back to an encode (ADR 0052).
    PAST_A_FAILED_COPY,
    // The variant's hardware encoder failed. The playback session continues on the software
    // encoder in a new format attempt, so no job attempt of this stream session replaces the
    // variant (ADR 0044).
    HARDWARE_ENCODER_FAILED,
    // A job attempt passed over the audio rendition's segment, so no job attempt will store it
    // (ADR 0043).
    PASSED_OVER
  }

  /**
   * A recovery answer with the request recovery examined under the session lock, which an audio
   * rendition's request may resolve to the variant the player requests now, not the one it arrived
   * with (ADR 0043).
   */
  public record Recovery(@NonNull RecoveryResult result, @NonNull SegmentRequest examined) {}

  private record VariantKey(UUID sessionId, String variantLabel) {}

  @Builder
  private record PendingSegment(
      SegmentRequest request, int requestedIndex, LeftVariantReclaim reclaim) {}

  // Whether a replacement that found no free worker job slot, or whose copy a worker refused,
  // asks its caller to stop another stream session's left variant and try once more. The caller
  // stops it only after it has released its own session mutex.
  private static final class LeftVariantReclaim {

    private final boolean allowed;
    // The job attempt of a refused copy whose reclaim this pass settles.
    private final UUID settledCopyAttempt;
    private ExecutionTargetId retryTarget;
    private SlotShortage requestedFor;
    private UUID refusedCopyAttempt;

    private LeftVariantReclaim(
        boolean allowed, UUID settledCopyAttempt, ExecutionTargetId retryTarget) {
      this.allowed = allowed;
      this.settledCopyAttempt = settledCopyAttempt;
      this.retryTarget = retryTarget;
    }

    private static LeftVariantReclaim allowed() {
      return new LeftVariantReclaim(true, null, null);
    }

    private static LeftVariantReclaim spent() {
      return new LeftVariantReclaim(false, null, null);
    }

    // After a left copy stopped on the worker that refused a copy, the next replacement tries that
    // worker once more, even when recovery has already tried it. A copy place shortage names only
    // the refusing worker.
    private LeftVariantReclaim afterStop(boolean stopped) {
      if (refusedCopyAttempt == null) {
        return spent();
      }

      ExecutionTargetId target = null;
      if (stopped) {
        target = requestedFor.usableTargets().iterator().next();
      }

      return new LeftVariantReclaim(false, refusedCopyAttempt, target);
    }

    private boolean settles(UUID jobAttemptId) {
      return jobAttemptId.equals(settledCopyAttempt);
    }

    private Optional<ExecutionTargetId> takeRetryTarget() {
      var target = Optional.ofNullable(retryTarget);
      retryTarget = null;
      return target;
    }

    private boolean tryRequestForRefusedCopy(ExecutionTargetId refusingWorker, UUID jobAttemptId) {
      if (!tryRequest(SlotShortage.copyPlaceOn(refusingWorker))) {
        return false;
      }

      refusedCopyAttempt = jobAttemptId;
      return true;
    }

    private Optional<UUID> refusedCopyAttempt() {
      return Optional.ofNullable(refusedCopyAttempt);
    }

    private boolean tryRequest(SlotShortage shortage) {
      if (allowed) {
        requestedFor = shortage;
      }

      return allowed;
    }

    private Optional<SlotShortage> requested() {
      return Optional.ofNullable(requestedFor);
    }
  }

  // The slots that a start found taken, and the execution targets that can run the start. Stopping
  // a left variant helps the start only when it frees each taken slot. A worker that refused a copy
  // lacks a copy place, which only a copy frees.
  @Builder(toBuilder = true)
  private record SlotShortage(
      boolean configuredTranscodeSlot,
      boolean workerJobSlot,
      boolean workerCopyPlace,
      Set<ExecutionTargetId> usableTargets) {

    private boolean any() {
      return configuredTranscodeSlot || workerJobSlot || workerCopyPlace;
    }

    private boolean onWorker() {
      return workerJobSlot || workerCopyPlace;
    }

    private static SlotShortage copyPlaceOn(ExecutionTargetId refusingWorker) {
      return SlotShortage.builder()
          .workerCopyPlace(true)
          .usableTargets(Set.of(refusingWorker))
          .build();
    }
  }

  /**
   * Observes progress and decides to wait, replace or exhaust under the session mutex. A request a
   * newer one superseded ends {@link RecoveryResult#SUPERSEDED} rather than relocate or resume the
   * variant (ADR 0019), yet still replaces a dead or stalled job attempt.
   */
  public RecoveryResult recover(SegmentRequest request) {
    return recoverResolved(request).result();
  }

  /**
   * {@link #recover}, which also answers the request recovery examined under the session lock: an
   * audio rendition's request may resolve to the variant the player requests now, not the one it
   * arrived with (ADR 0043).
   */
  public Recovery recoverResolved(@NonNull SegmentRequest request) {
    var reclaim = LeftVariantReclaim.allowed();
    var recovery = withSessionLock(request.sessionId(), () -> doRecover(request, reclaim));
    var shortage = reclaim.requested();
    if (shortage.isEmpty()) {
      return recovery;
    }

    try {
      var stopped = stopLeftVariantOfAnotherStreamSession(request.sessionId(), shortage.get());
      var afterStop = reclaim.afterStop(stopped);
      return withSessionLock(request.sessionId(), () -> doRecover(request, afterStop));
    } finally {
      reclaim
          .refusedCopyAttempt()
          .ifPresent(attemptId -> copyReclaims.remove(variantKeyOf(request), attemptId));
    }
  }

  // Also remembered when the relocation or resume fails, so the replacement starts at this
  // request's segment (ADR 0019).
  private void rememberNewestPositioningRequest(SegmentRequest request) {
    newestPositioningRequests.put(variantKeyOf(request), request);
  }

  // Once a newer request has positioned the variant, an older request that relocated or resumed it
  // would move the variant away from the newer request's segment.
  private boolean isSuperseded(SegmentRequest request) {
    return newestPositioningRequest(request)
        .filter(newest -> newest.arrival() > request.arrival())
        .isPresent();
  }

  private Optional<SegmentRequest> newestPositioningRequest(SegmentRequest request) {
    return Optional.ofNullable(newestPositioningRequests.get(variantKeyOf(request)));
  }

  private static VariantKey variantKeyOf(SegmentRequest request) {
    return new VariantKey(request.sessionId(), request.variantLabel());
  }

  /**
   * Restarts the stall clock of the variant's running job attempt when its worker reports that the
   * attempt's output advanced (ADR 0037), even before any request has needed recovery. Progress of
   * any other job attempt changes nothing.
   */
  public void restartStallClock(UUID sessionId, String variantLabel, UUID attemptId) {
    withSessionLock(
        sessionId,
        () ->
            runtimeRegistry
                .findById(sessionId)
                .flatMap(session -> session.getVariantHandle(variantLabel))
                .filter(handle -> handle.attemptId().equals(attemptId))
                .ifPresent(
                    handle ->
                        recoveryStates
                            .computeIfAbsent(
                                new VariantKey(sessionId, variantLabel),
                                _ -> new VariantDeliveryState())
                            .restartStallClock(handle, clock.instant())));
  }

  /**
   * How long a held segment request can wait for a wake before recovery must look at the variant
   * again: until the variant's tracked job attempt counts as stalled. Before recovery tracks a job
   * attempt of the variant, the startup stall threshold bounds the wait.
   */
  public Duration timeUntilStall(UUID sessionId, String variantLabel) {
    return withSessionLock(
        sessionId, () -> doTimeUntilStall(new VariantKey(sessionId, variantLabel)));
  }

  private Duration doTimeUntilStall(VariantKey key) {
    var state = recoveryStates.get(key);
    var session = runtimeRegistry.findById(key.sessionId());
    if (state == null || session.isEmpty()) {
      return startupStallThreshold(properties.targetSegmentDuration());
    }

    var deadline =
        state.stallDeadline(
            properties.producerStallThreshold(), startupStallThreshold(session.get(), state));
    var remaining = Duration.between(clock.instant(), deadline);
    if (remaining.isNegative()) {
      return Duration.ZERO;
    }

    return remaining;
  }

  public void forgetRecovery(UUID sessionId) {
    withSessionLock(
        sessionId,
        () -> {
          recoveryStates.keySet().removeIf(key -> key.sessionId().equals(sessionId));
          newestPositioningRequests.keySet().removeIf(key -> key.sessionId().equals(sessionId));
          newestMediaSegmentRequests.remove(sessionId);
          newestVariantArrivals.remove(sessionId);
          playingVariants.remove(sessionId);
          sessionsKeepingLeftVariant.remove(sessionId);
          copyReclaims.keySet().removeIf(key -> key.sessionId().equals(sessionId));
          passedOverAttempts.remove(sessionId);
        });
    seekPriority.forgetSession(sessionId);
  }

  // A gone session resolves to the default variant, so the lookup below still answers
  // SESSION_GONE.
  private Recovery doRecover(SegmentRequest prepared, LeftVariantReclaim reclaim) {
    var request = resolvedToRequestedVariant(prepared);
    return new Recovery(doRecoverOnResolved(request, reclaim), request);
  }

  private RecoveryResult doRecoverOnResolved(SegmentRequest request, LeftVariantReclaim reclaim) {
    var sessionId = request.sessionId();
    var segmentName = request.segmentName();
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null) {
      return RecoveryResult.SESSION_GONE;
    }

    var variantLabel = request.variantLabel();

    // A held request is the viewer's access: a long merged segment must not let the reaper
    // suspend the producer the viewer waits on.
    runtimeRegistry.touch(sessionId, clock.instant());
    if (!session.offersVariant(variantLabel)) {
      return RecoveryResult.SESSION_GONE;
    }

    var pastTheEnd = answerPastTheEnd(session, segmentName);
    if (pastTheEnd.isPresent()) {
      return pastTheEnd.get();
    }

    if (transcodeExecutor.terminalFailure(sessionId).isPresent()) {
      session
          .getVariantHandle(variantLabel)
          .ifPresent(handle -> doExhaust(sessionId, variantLabel, handle.attemptId()));
      return RecoveryResult.EXHAUSTED;
    }

    if (transcodeExecutor.hasHardwareEncoderFailed(sessionId, variantLabel)) {
      return RecoveryResult.HARDWARE_ENCODER_FAILED;
    }

    // No job attempt may start at or past the media segment count it advertises, so a request
    // beyond the playlist must neither relocate nor replace the variant's producer.
    if (isUnadvertisedMediaSegment(session, segmentName)) {
      return RecoveryResult.SEGMENT_NOT_ADVERTISED;
    }

    if (segmentStore.segmentExists(sessionId, segmentName)) {
      return RecoveryResult.WAITING;
    }

    if (wasPassedOver(request)) {
      return RecoveryResult.PASSED_OVER;
    }

    if (session.getVariantHandle(variantLabel).isEmpty()) {
      return RecoveryResult.VARIANT_NOT_RUNNING;
    }

    if (isSuperseded(request) && needsPositioning(session, variantLabel, segmentName)) {
      return superseded(request);
    }

    var positioning = tryEnsurePositioned(session, variantLabel, segmentName);
    if (positioning != Positioning.UNCHANGED) {
      rememberNewestPositioningRequest(request);
    }

    var handle = session.getVariantHandle(variantLabel).orElseThrow();
    var state =
        recoveryStates.computeIfAbsent(
            new VariantKey(sessionId, variantLabel), _ -> new VariantDeliveryState());
    var pending =
        PendingSegment.builder()
            .request(request)
            .requestedIndex(
                SegmentNames.indexOf(segmentName).orElseGet(() -> currentSegment(session)))
            .reclaim(reclaim)
            .build();
    if (handle.status() == TranscodeStatus.FAILED
        && !state.resetForFreshTargets(
            eligibleTargets(session, variantLabel), handle, clock.instant())) {
      return RecoveryResult.EXHAUSTED;
    }

    return attemptRecovery(state, pending, positioning != Positioning.FAILED);
  }

  private boolean needsPositioning(StreamSession session, String variantLabel, String segmentName) {
    return session.isSuspended() || requiresRelocation(session, variantLabel, segmentName);
  }

  private static RecoveryResult superseded(SegmentRequest request) {
    log.info(
        "Ended the request for {} of session {}: a newer request positioned variant {}",
        request.segmentName(),
        request.sessionId(),
        request.variantLabel());
    return RecoveryResult.SUPERSEDED;
  }

  private enum Positioning {
    UNCHANGED,
    MOVED,
    // The request's relocation or resume failed to start a job attempt. A relocation has already
    // stopped the earlier job attempt.
    FAILED
  }

  private Positioning tryEnsurePositioned(
      StreamSession session, String variantLabel, String segmentName) {
    if (SegmentNames.indexOf(segmentName).isEmpty() && !session.isSuspended()) {
      return Positioning.UNCHANGED;
    }

    try {
      if (tryRelocateOrResume(session.getSessionId(), variantLabel, segmentName)) {
        return Positioning.MOVED;
      }

      return Positioning.UNCHANGED;
    } catch (TranscodeException e) {
      log.warn(
          "Positioning failed for session {} segment {}: {}",
          session.getSessionId(),
          segmentName,
          e.getMessage());
      return Positioning.FAILED;
    }
  }

  private RecoveryResult attemptRecovery(
      VariantDeliveryState state, PendingSegment pending, boolean positioned) {
    var request = pending.request();
    while (true) {
      var session = runtimeRegistry.findById(request.sessionId()).orElse(null);
      if (session == null) {
        return RecoveryResult.SESSION_GONE;
      }

      var handle = session.getVariantHandle(request.variantLabel()).orElseThrow();
      syncProgress(state, handle, pending);
      var running = transcodeExecutor.isRunning(request.sessionId(), request.variantLabel());
      if (runsWithoutStall(running, state, session)) {
        return RecoveryResult.WAITING;
      }

      var reason = replacementReason(running, positioned, session);
      if (!isReplaceableStatus(handle, session, reason)) {
        return RecoveryResult.WAITING;
      }

      var eligibleTargets = eligibleTargets(session, request.variantLabel());
      // Segment publication is external to the session mutex and may advance during discovery.
      syncProgress(state, handle, pending);
      if (noLongerNeedsRecovery(pending, runsWithoutStall(running, state, session))) {
        return RecoveryResult.WAITING;
      }

      if (waitsForRoomForRefusedCopy(session, handle, pending)) {
        return RecoveryResult.WAITING;
      }

      var target =
          pending
              .reclaim()
              .takeRetryTarget()
              .filter(eligibleTargets::contains)
              .or(() -> state.nextTarget(eligibleTargets));
      if (target.isEmpty()) {
        return exhaust(state, pending, handle.attemptId());
      }

      var command =
          ReplaceProducerCommand.builder()
              .sessionId(request.sessionId())
              .variantLabel(request.variantLabel())
              .segmentName(request.segmentName())
              .segmentIndex(replacementStart(state, pending, session))
              .expectedAttemptId(handle.attemptId())
              .reason(reason)
              .target(target.get())
              .makesRoom(isMediaSegmentRequestOfRequestedVariant(request))
              .reclaim(pending.reclaim())
              .build();
      var outcome = replaceAndTrack(state, session, command);
      if (outcome.isPresent()) {
        return outcome.get();
      }
    }
  }

  private boolean runsWithoutStall(
      boolean running, VariantDeliveryState state, StreamSession session) {
    return running && !hasStalled(state, session);
  }

  private boolean waitsForRoomForRefusedCopy(
      StreamSession session, TranscodeHandle handle, PendingSegment pending) {
    return awaitsAnotherRequestsCopyReclaim(handle, pending)
        || requestsRoomForRefusedCopy(session, handle, pending);
  }

  // A worker that refused the variant's copy because its copy cap was full may run another stream
  // session's left copy, whose stop frees the place that the copy lacks (ADR 0019).
  private boolean requestsRoomForRefusedCopy(
      StreamSession session, TranscodeHandle handle, PendingSegment pending) {
    if (!makesRoomForRefusedCopy(session, pending.request())) {
      return false;
    }

    var refusingWorker = transcodeExecutor.refusedCopyStart(handle.attemptId());
    if (refusingWorker.isEmpty()
        || !pending.reclaim().tryRequestForRefusedCopy(refusingWorker.get(), handle.attemptId())) {
      return false;
    }

    copyReclaims.put(variantKeyOf(pending.request()), handle.attemptId());
    return true;
  }

  private boolean awaitsAnotherRequestsCopyReclaim(TranscodeHandle handle, PendingSegment pending) {
    return handle.attemptId().equals(copyReclaims.get(variantKeyOf(pending.request())))
        && !pending.reclaim().settles(handle.attemptId());
  }

  // Before the player's first media-segment request, a request of the first-listed variant also
  // makes room: the player requests its initialization segment first. An audio rendition's request
  // never makes room: its writer is the requested variant's own job attempt (ADR 0043).
  private boolean makesRoomForRefusedCopy(StreamSession session, SegmentRequest request) {
    if (request.isAudioRendition()) {
      return false;
    }

    if (isMediaSegmentRequestOfRequestedVariant(request)) {
      return true;
    }

    return !newestMediaSegmentRequests.containsKey(request.sessionId())
        && request.variantLabel().equals(firstListedVariant(session));
  }

  // A replacement that starts past an audio rendition's missing segment strands the player's held
  // request for it: the new job attempt writes every rendition from its own start (ADR 0043).
  private int replacementStart(
      VariantDeliveryState state, PendingSegment pending, StreamSession session) {
    var start = positioningStart(state, pending);
    return Math.min(start, firstMissingRenditionSegment(session, state.runStart(), start));
  }

  // Once a media-segment request positioned the variant, a replacement starts no later than that
  // segment until it is stored, then where the replaced attempt stopped: a later held request's
  // start would skip a superseded request's segment, which cannot move the variant back (ADR 0019).
  private int positioningStart(VariantDeliveryState state, PendingSegment pending) {
    var requestedIndex = pending.requestedIndex();
    var newest = newestPositioningRequest(pending.request());
    if (newest.isEmpty()) {
      return requestedIndex;
    }

    var newestIndex = SegmentNames.indexOf(newest.get().segmentName());
    if (newestIndex.isEmpty()) {
      return requestedIndex;
    }

    if (!segmentStore.segmentExists(newest.get().sessionId(), newest.get().segmentName())) {
      return Math.min(requestedIndex, newestIndex.getAsInt());
    }

    return state.frontier();
  }

  // The earliest media segment index below `bound` whose audio rendition segment no job attempt
  // stored, across every rendition the session delivers, scanned from the run's start. The
  // replacement starts at `bound` anyway, so the scan cannot lower the start further (ADR 0043).
  private int firstMissingRenditionSegment(StreamSession session, int runStart, int bound) {
    var streamIndexes = session.getTranscodeDecision().audioRenditionStreamIndexes();
    if (streamIndexes.isEmpty()) {
      return Integer.MAX_VALUE;
    }

    var timeline = timelineOf(session);
    var index = runStart;
    while (index < bound
        && timeline.advertises(index)
        && everyRenditionSegmentStored(session, streamIndexes, index)) {
      index++;
    }

    return index < bound && timeline.advertises(index) ? index : Integer.MAX_VALUE;
  }

  private boolean everyRenditionSegmentStored(
      StreamSession session, List<Integer> streamIndexes, int index) {
    return streamIndexes.stream()
        .allMatch(
            streamIndex ->
                segmentStore.segmentExists(
                    session.getSessionId(),
                    SegmentNames.storedAudioRenditionSegmentName(
                        streamIndex, SegmentNames.mediaSegmentName(index))));
  }

  // Every later job attempt of a pinned variant runs only where its encoder backend runs.
  private Set<ExecutionTargetId> eligibleTargets(StreamSession session, String variantLabel) {
    return session
        .getPinnedEncoder(variantLabel)
        .map(pinned -> transcodeExecutor.executionTargets(session.getTranscodeDecision(), pinned))
        .orElseGet(() -> transcodeExecutor.executionTargets(session.getTranscodeDecision()));
  }

  private boolean noLongerNeedsRecovery(PendingSegment pending, boolean runningWithoutStall) {
    return runningWithoutStall
        || segmentStore.segmentExists(
            pending.request().sessionId(), pending.request().segmentName());
  }

  private RecoveryResult exhaust(
      VariantDeliveryState state, PendingSegment pending, UUID expectedAttemptId) {
    if (!doExhaust(
        pending.request().sessionId(), pending.request().variantLabel(), expectedAttemptId)) {
      return RecoveryResult.WAITING;
    }

    log.warn(
        "Recovery exhausted for session {} variant {}: every eligible execution target in {} was tried",
        pending.request().sessionId(),
        pending.request().variantLabel(),
        state.attemptedTargets());
    return RecoveryResult.EXHAUSTED;
  }

  private Optional<RecoveryResult> replaceAndTrack(
      VariantDeliveryState state, StreamSession session, ReplaceProducerCommand command) {
    // Read before the replacement starts, so that none of its own output counts as stored before
    // it.
    var firstUnstored = firstUnstoredSegmentFromTheStart(session, command);
    return switch (doReplace(command)) {
      case ReplaceResult.Replaced(UUID newAttemptId) -> {
        state.trackReplacement(
            command.target(),
            session.getVariantHandle(command.variantLabel()).orElseThrow(),
            clock.instant());
        state.skipSegmentsStoredBefore(firstUnstored);
        log.info(
            "Replaced producer for session {} variant {} on target {} at segment {} (attempt {})",
            command.sessionId(),
            command.variantLabel(),
            command.target().value(),
            command.segmentIndex(),
            newAttemptId);
        yield Optional.of(RecoveryResult.WAITING);
      }
      case ReplaceResult.Refused(String refusal) -> {
        state.markRefused(command.target());
        log.warn(
            "Execution target {} refused replacement for session {} variant {}: {}",
            command.target().value(),
            command.sessionId(),
            command.variantLabel(),
            refusal);
        yield Optional.empty();
      }
      case ReplaceResult.NoFreeSlot() -> {
        log.info(
            "No job slot is free to replace the producer of session {} variant {}: looking for another stream session's left variant to stop",
            command.sessionId(),
            command.variantLabel());
        yield Optional.of(RecoveryResult.WAITING);
      }
      case ReplaceResult.Superseded() -> Optional.of(RecoveryResult.WAITING);
      case ReplaceResult.SessionGone() -> Optional.of(RecoveryResult.SESSION_GONE);
    };
  }

  // The variant the request resolved to writes its video segments under its own label, so an
  // audio rendition's request measures the variant's video progress, not its own track's (ADR
  // 0043). A video request's stored name already sits under its variant's label.
  private int firstUnstoredSegmentFromTheStart(
      StreamSession session, ReplaceProducerCommand command) {
    var index = startWithSourceMedia(session, command.segmentIndex());
    while (segmentStore.segmentExists(
        command.sessionId(),
        SegmentNames.storedSegmentName(
            command.variantLabel(), SegmentNames.mediaSegmentName(index)))) {
      index++;
    }

    return index;
  }

  // The frontier measures the variant's video progress under the variant the request resolved to,
  // which an audio rendition's request measures too: its own track's segments say nothing of the
  // variant's video progress (ADR 0043).
  private void syncProgress(
      VariantDeliveryState state, TranscodeHandle handle, PendingSegment pending) {
    state.syncProgress(
        handle,
        index ->
            segmentStore.segmentExists(
                pending.request().sessionId(),
                SegmentNames.storedSegmentName(
                    pending.request().variantLabel(), SegmentNames.mediaSegmentName(index))),
        clock.instant());
  }

  private boolean hasStalled(VariantDeliveryState state, StreamSession session) {
    return state.hasStalled(
        properties.producerStallThreshold(),
        startupStallThreshold(session, state),
        clock.instant());
  }

  // Before its first media segment is stored, a job attempt gets the stall threshold plus the grid
  // slots of each segment it encodes: its first segment and, when it encodes video from after
  // segment 0, the preroll segment before it, where the worker starts encoding.
  private Duration startupStallThreshold(StreamSession session, VariantDeliveryState state) {
    var timeline = timelineOf(session);
    if (session.getTranscodeDecision().transcodeMode().copiesVideo() || state.runStart() == 0) {
      return startupStallThreshold(timeline.slotSpan(state.runStart(), FIRST_SEGMENT_ONLY));
    }

    return startupStallThreshold(
        timeline.slotSpan(state.runStart() - 1, FIRST_SEGMENT_AND_PREROLL));
  }

  private Duration startupStallThreshold(Duration encodedBeforeFirstStored) {
    return properties.producerStallThreshold().plus(encodedBeforeFirstStored);
  }

  private static ReplacementReason replacementReason(
      boolean running, boolean positioned, StreamSession session) {
    if (running) {
      return ReplacementReason.STALLED;
    }

    if (!positioned && session.isSuspended()) {
      return ReplacementReason.RESUME_FAILED;
    }

    return ReplacementReason.DEAD;
  }

  private enum ReplacementReason {
    DEAD,
    STALLED,
    RESUME_FAILED
  }

  @Builder
  private record ReplaceProducerCommand(
      UUID sessionId,
      String variantLabel,
      String segmentName,
      int segmentIndex,
      UUID expectedAttemptId,
      ReplacementReason reason,
      ExecutionTargetId target,
      boolean makesRoom,
      LeftVariantReclaim reclaim) {}

  private sealed interface ReplaceResult {
    record Replaced(UUID newAttemptId) implements ReplaceResult {}

    record Refused(String reason) implements ReplaceResult {}

    // No worker job slot was free, so the caller looks for another stream session's left variant.
    record NoFreeSlot() implements ReplaceResult {}

    record Superseded() implements ReplaceResult {}

    record SessionGone() implements ReplaceResult {}
  }

  /**
   * Starts the variant the multivariant playlist lists first at the session's current segment (ADR
   * 0089). Throws {@link TranscodeLimitReachedException} and starts nothing when the transcode
   * limit leaves no place for a stream session that encodes the video.
   */
  public StreamSession startFirstListedVariant(StreamSession session) {
    var sessionId = session.getSessionId();
    var shortage = slotShortage(session, firstListedVariant(session));
    if (shortage.any()) {
      stopLeftVariantOfAnotherStreamSession(sessionId, shortage);
    }

    var started =
        withSessionLock(
            sessionId,
            () -> {
              var current =
                  runtimeRegistry
                      .findById(sessionId)
                      .orElseThrow(() -> new SessionNotFoundException(sessionId));
              try (var _ =
                  transcodeLimit
                      .tryReserve(current)
                      .orElseThrow(() -> new TranscodeLimitReachedException(sessionId))) {
                startVariant(current, firstListedVariant(current), current.getCurrentSegment());
                if (runtimeRegistry.findById(sessionId).isEmpty()) {
                  throw new SessionNotFoundException(sessionId);
                }

                runtimeRegistry.save(current);
              }

              return current;
            });
    publishUnmeasuredCopyStart(started);
    return started;
  }

  // Published after the copy's job attempt is dispatched and outside the session mutex. A worker
  // accepts no bitrate scan chunk from the start of a job attempt, so no chunk of the scan that
  // the library then moves forward starts on the job attempt's worker (ADR 0054).
  private void publishUnmeasuredCopyStart(StreamSession session) {
    if (!copiesVideo(session) || session.getMediaProbe().streamMeasurements().isPresent()) {
      return;
    }

    eventPublisher.publishEvent(new UnmeasuredCopyStartedEvent(session.getMediaFileId()));
  }

  private static String firstListedVariant(StreamSession session) {
    if (session.getVariants().isEmpty()) {
      return StreamSession.defaultVariant();
    }

    return session.getVariants().getFirst().label();
  }

  /**
   * Applies the on-demand rules of ADR 0089 to one segment request under one session lock; only the
   * newest media-segment request makes room. Returns the request numbered in order of arrival,
   * which the caller passes to every later {@link #recover}.
   */
  public SegmentRequest prepareRequestedVariant(
      UUID sessionId, String variantLabel, String segmentName) {
    var prepared =
        withSessionLock(
            sessionId, () -> doPrepareRequestedVariant(sessionId, variantLabel, segmentName));
    var shortage = prepared.shortage();
    if (shortage.isEmpty() || !isNewestMediaSegmentRequest(prepared.request())) {
      return prepared.request();
    }

    stopLeftVariantOfAnotherStreamSession(sessionId, shortage.get());
    withSessionLock(sessionId, () -> retryOnDemandStart(prepared.request()));
    return prepared.request();
  }

  private enum OnDemandStart {
    STARTED,
    NOT_STARTED,
    NO_FREE_SLOT
  }

  // The shortage is present when the start of the newest media-segment request's variant found no
  // free slot.
  @Builder
  private record PreparedRequest(SegmentRequest request, Optional<SlotShortage> shortage) {}

  private PreparedRequest doPrepareRequestedVariant(
      UUID sessionId, String variantLabel, String segmentName) {
    var request =
        SegmentRequest.builder()
            .sessionId(sessionId)
            .variantLabel(variantLabel)
            .segmentName(segmentName)
            .arrival(requestArrivals.incrementAndGet())
            .build();
    if (SegmentNames.indexOf(segmentName).isPresent()) {
      rememberNewestMediaSegmentRequest(request);
      doStopVariantsTheSwitchLeaves(request);
    }

    var start = tryStartVariantOnDemand(request);
    if (start == OnDemandStart.STARTED) {
      rememberNewestPositioningRequest(request);
    }

    return PreparedRequest.builder()
        .request(request)
        .shortage(shortageOfFailedStart(request, start))
        .build();
  }

  private Optional<SlotShortage> shortageOfFailedStart(
      SegmentRequest request, OnDemandStart start) {
    if (start != OnDemandStart.NO_FREE_SLOT || !isNewestMediaSegmentRequest(request)) {
      return Optional.empty();
    }

    return runtimeRegistry
        .findById(request.sessionId())
        .map(session -> slotShortage(session, request.variantLabel()))
        .filter(SlotShortage::any);
  }

  // A newer media-segment request decides which variants run, so the retry starts nothing after
  // one.
  private void retryOnDemandStart(SegmentRequest request) {
    if (!isNewestMediaSegmentRequest(request)) {
      return;
    }

    if (tryStartVariantOnDemand(request) == OnDemandStart.STARTED) {
      rememberNewestPositioningRequest(request);
    }
  }

  /**
   * Numbers an audio rendition's segment request under the session lock, as {@link
   * #prepareRequestedVariant} numbers a variant's, without positioning any variant: the requested
   * variant's job attempt writes every rendition (ADR 0043).
   */
  public SegmentRequest prepareAudioRenditionRequest(
      @NonNull UUID sessionId, int streamIndex, @NonNull String segmentName) {
    var storedName = SegmentNames.storedAudioRenditionSegmentName(streamIndex, segmentName);
    return withSessionLock(
        sessionId,
        () ->
            SegmentRequest.builder()
                .sessionId(sessionId)
                .variantLabel(requestedVariantOr(sessionId))
                .segmentName(storedName)
                .audioRenditionStreamIndex(OptionalInt.of(streamIndex))
                .arrival(requestArrivals.incrementAndGet())
                .build());
  }

  // An audio rendition's request belongs to the variant the player requests now, keeping its
  // arrival and its rendition; a video request's variant is the request's own. Recovery resolves
  // under the session lock, so the resolution holds through the look (ADR 0043).
  private SegmentRequest resolvedToRequestedVariant(SegmentRequest request) {
    if (!request.isAudioRendition()) {
      return request;
    }

    return SegmentRequest.builder()
        .sessionId(request.sessionId())
        .variantLabel(requestedVariantOr(request.sessionId()))
        .segmentName(request.segmentName())
        .audioRenditionStreamIndex(request.audioRenditionStreamIndex())
        .arrival(request.arrival())
        .build();
  }

  // The requested variant of the session, or the default variant once the session is gone, so a
  // stored rendition segment still serves and recovery then answers SESSION_GONE.
  private String requestedVariantOr(UUID sessionId) {
    return runtimeRegistry
        .findById(sessionId)
        .map(this::requestedVariant)
        .orElse(StreamSession.defaultVariant());
  }

  /**
   * Stops another stream session's left variant when no slot is free for a producer with this
   * decision, as a left variant never keeps a session from playing (ADR 0089). The caller holds no
   * session mutex. Answers whether it stopped one.
   */
  public boolean stopLeftVariantOfAnotherStreamSession(UUID sessionId, TranscodeDecision decision) {
    return stopLeftVariantOfAnotherStreamSession(
        sessionId,
        SlotShortage.builder()
            .configuredTranscodeSlot(
                countsAgainstTranscodeLimit(decision) && freeConfiguredTranscodeSlots() <= 0)
            .workerJobSlot(transcodeExecutor.availableSlots(decision) <= 0)
            .usableTargets(transcodeExecutor.executionTargets(decision))
            .build());
  }

  // Answers whether it stopped one. It takes another stream session's mutex only when that mutex is
  // free, so it never waits on another stream session's work. A caller that held its own mutex
  // would keep two stream sessions that look for room at once from taking each other's mutex.
  private boolean stopLeftVariantOfAnotherStreamSession(UUID sessionId, SlotShortage shortage) {
    if (sessionMutex.isAnyMutexHeldByCurrentThread()) {
      throw new IllegalStateException(
          "A stream session mutex is held while stopping another stream session's left variant");
    }

    if (!shortage.any()) {
      return false;
    }

    for (var other : List.copyOf(sessionsKeepingLeftVariant)) {
      if (!other.equals(sessionId) && tryStopLeftVariant(other, shortage)) {
        return true;
      }
    }

    return false;
  }

  private boolean tryStopLeftVariant(UUID sessionId, SlotShortage shortage) {
    var lock = sessionMutex.getMutex(sessionId);
    if (!lock.tryLock()) {
      return false;
    }

    try {
      return doStopLeftVariant(sessionId, shortage);
    } finally {
      lock.unlock();
    }
  }

  private boolean doStopLeftVariant(UUID sessionId, SlotShortage shortage) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    var left = Optional.ofNullable(session).flatMap(this::leftVariant);
    if (left.isEmpty()) {
      sessionsKeepingLeftVariant.remove(sessionId);
      return false;
    }

    if (!freesSlotFor(session, left.get(), shortage)) {
      return false;
    }

    try {
      stopVariant(session, left.get());
    } catch (IllegalStateException | TranscodeException e) {
      // The stream session keeps its left variant, so a later start may try to stop it again.
      log.warn(
          "Could not stop left variant {} of session {} to free a slot for another stream session: {}",
          left.get(),
          sessionId,
          e.getMessage());
      return false;
    }

    sessionsKeepingLeftVariant.remove(sessionId);
    runtimeRegistry.save(session);
    log.info(
        "Stopped left variant {} of session {} to free a slot for another stream session",
        left.get(),
        sessionId);
    return true;
  }

  // While the switched-to variant has no running attempt, only the left variant can serve the
  // player. Another session's left variant stops only while its attempt runs (ADR 0089); once it
  // ends, that session's next media-segment request stops it.
  private boolean freesSlotFor(StreamSession session, String leftVariant, SlotShortage shortage) {
    var sessionId = session.getSessionId();
    var switchedVariant = newestMediaSegmentRequests.get(sessionId).variantLabel();
    return transcodeExecutor.isRunning(sessionId, switchedVariant)
        && transcodeExecutor.runningExecutionTarget(sessionId, leftVariant).isPresent()
        && freesTakenSlots(session, leftVariant, shortage);
  }

  // A variant frees a configured transcode slot exactly when the limit counts it, whether or not
  // its job attempt still runs. An encode frees a worker job slot, and a copy a copy place, only
  // while its job attempt runs on a worker that can run the start.
  private boolean freesTakenSlots(
      StreamSession session, String variantLabel, SlotShortage shortage) {
    if (shortage.configuredTranscodeSlot()
        && !takesConfiguredTranscodeSlot(session, variantLabel)) {
      return false;
    }

    if (shortage.workerJobSlot() && copiesVideo(session)) {
      return false;
    }

    if (shortage.workerCopyPlace() && !copiesVideo(session)) {
      return false;
    }

    return !shortage.onWorker()
        || transcodeExecutor
            .runningExecutionTarget(session.getSessionId(), variantLabel)
            .filter(shortage.usableTargets()::contains)
            .isPresent();
  }

  private static boolean takesConfiguredTranscodeSlot(StreamSession session, String variantLabel) {
    return countsAgainstTranscodeLimit(session)
        && session
            .getVariantHandle(variantLabel)
            .filter(ProducerLifecycleService::takesConfiguredTranscodeSlot)
            .isPresent();
  }

  // Only the stream session's newest media-segment request makes room for an on-demand start, and
  // only that request tries the start once more. An initialization request never makes room.
  private boolean isNewestMediaSegmentRequest(SegmentRequest request) {
    var newest = newestMediaSegmentRequests.get(request.sessionId());
    return newest != null && newest.arrival() == request.arrival();
  }

  // Any media-segment request of the requested variant makes room for its replacement, so the
  // replacement does not depend on which of them looks first. An initialization or audio
  // rendition's request never does (ADR 0043).
  private boolean isMediaSegmentRequestOfRequestedVariant(SegmentRequest request) {
    if (request.isAudioRendition()) {
      return false;
    }

    var newest = newestMediaSegmentRequests.get(request.sessionId());
    return SegmentNames.indexOf(request.segmentName()).isPresent()
        && newest != null
        && newest.variantLabel().equals(request.variantLabel());
  }

  // The played variant while the newest media-segment request asks for another variant.
  private Optional<String> leftVariant(StreamSession session) {
    var newest = newestMediaSegmentRequests.get(session.getSessionId());
    if (newest == null) {
      return Optional.empty();
    }

    return Optional.ofNullable(playingVariants.get(session.getSessionId()))
        .filter(played -> !played.equals(newest.variantLabel()))
        .filter(played -> session.getVariantHandle(played).isPresent());
  }

  private void rememberNewestMediaSegmentRequest(SegmentRequest request) {
    var offered =
        runtimeRegistry
            .findById(request.sessionId())
            .filter(session -> session.offersVariant(request.variantLabel()));
    if (offered.isEmpty()) {
      return;
    }

    SegmentNames.indexOf(request.segmentName())
        .ifPresent(
            index ->
                seekPriority.mediaSegmentRequested(request.sessionId(), index, request.arrival()));
    var previous = newestMediaSegmentRequests.put(request.sessionId(), request);
    if (previous == null || !previous.variantLabel().equals(request.variantLabel())) {
      newestVariantArrivals.put(request.sessionId(), request.arrival());
      eventPublisher.publishEvent(new RequestedVariantChangedEvent(request.sessionId()));
    }
  }

  /**
   * The current segment (ADR 0089): the newest media-segment request's segment until it is stored,
   * then the one after unless it is the last advertised; before any such request, the start
   * segment.
   */
  private int currentSegment(StreamSession session) {
    var newest = newestMediaSegmentRequests.get(session.getSessionId());
    if (newest == null) {
      return session.getCurrentSegment();
    }

    var index = SegmentNames.indexOf(newest.segmentName()).orElseThrow();
    var next = index + 1;
    if (!segmentStore.segmentExists(session.getSessionId(), newest.segmentName())
        || !timelineOf(session).advertises(next)) {
      return index;
    }

    return next;
  }

  /** The request waits for its segment, so no seek pauses the job attempt that produces it. */
  public void segmentRequestWaits(SegmentRequest waiting) {
    runtimeRegistry
        .findById(waiting.sessionId())
        .ifPresent(session -> seekPriority.segmentRequestWaits(session, waiting.variantLabel()));
  }

  /** A job attempt's upload stored a segment of one of the session's audio renditions. */
  public void audioRenditionSegmentStored(@NonNull AudioRenditionSegmentStoredEvent stored) {
    withSessionLock(stored.streamSessionId(), () -> doAudioRenditionSegmentStored(stored));
  }

  /** The player received the request's segment, which ends a seek that waited for it. */
  public void segmentDelivered(SegmentRequest delivered) {
    seekPriority.segmentDelivered(
        delivered.sessionId(),
        delivered.variantLabel(),
        delivered.segmentName(),
        delivered.arrival());
  }

  /**
   * Whether the variant is the one that the player requests: the variant of the stream session's
   * newest media-segment request, or any variant before the player requests a media segment.
   */
  public boolean isRequestedVariant(UUID sessionId, String variantLabel) {
    return Optional.ofNullable(newestMediaSegmentRequests.get(sessionId))
        .map(newest -> newest.variantLabel().equals(variantLabel))
        .orElse(true);
  }

  /**
   * Once the player received the request's segment, stops every other video variant when the
   * request's variant is the newest request's and it arrived no earlier than the switch to it (ADR
   * 0089). A delivery from a left variant or an earlier switch to the same variant changes nothing.
   */
  public void completeVariantSwitch(SegmentRequest delivered) {
    if (SegmentNames.indexOf(delivered.segmentName()).isEmpty() || hasNoSwitchPending(delivered)) {
      return;
    }

    withSessionLock(delivered.sessionId(), () -> doCompleteVariantSwitch(delivered));
  }

  // Read without the session mutex so most deliveries skip it: with the delivered variant playing
  // and no left variant, the locked step could stop only variants an initialization request
  // started, and a stale read only sends the delivery on to the locked step.
  private boolean hasNoSwitchPending(SegmentRequest delivered) {
    return delivered.variantLabel().equals(playingVariants.get(delivered.sessionId()))
        && !sessionsKeepingLeftVariant.contains(delivered.sessionId());
  }

  private void doCompleteVariantSwitch(SegmentRequest delivered) {
    var session = runtimeRegistry.findById(delivered.sessionId()).orElse(null);
    var newest = newestMediaSegmentRequests.get(delivered.sessionId());
    if (session == null
        || newest == null
        || !newest.variantLabel().equals(delivered.variantLabel())
        || delivered.arrival() < newestVariantArrivals.getOrDefault(delivered.sessionId(), 0L)) {
      return;
    }

    playingVariants.put(delivered.sessionId(), delivered.variantLabel());
    sessionsKeepingLeftVariant.remove(delivered.sessionId());
    List<String> stopped;
    try {
      stopped = doStopVideoVariantsExcept(session, Set.of(delivered.variantLabel()));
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

  private void doStopVariantsTheSwitchLeaves(SegmentRequest request) {
    var session = runtimeRegistry.findById(request.sessionId()).orElse(null);
    if (session == null || !session.offersVariant(request.variantLabel())) {
      return;
    }

    var kept = new HashSet<String>();
    kept.add(request.variantLabel());
    var left = variantToKeepForSwitchBack(session, request);
    left.ifPresent(kept::add);
    if (left.isPresent()) {
      sessionsKeepingLeftVariant.add(request.sessionId());
    } else {
      sessionsKeepingLeftVariant.remove(request.sessionId());
    }

    var stopped = doStopVideoVariantsExcept(session, kept);
    if (stopped.isEmpty()) {
      return;
    }

    log.info(
        "Stopped variants {} of session {} for a request of variant {}",
        stopped,
        request.sessionId(),
        request.variantLabel());
  }

  // The variant that the player plays keeps running beside the requested variant while its job
  // attempt can produce the requested segment without a relocation, so the player can switch back
  // to it (ADR 0019).
  private Optional<String> variantToKeepForSwitchBack(
      StreamSession session, SegmentRequest request) {
    var requestedIndex = SegmentNames.indexOf(request.segmentName()).orElseThrow();
    return Optional.ofNullable(playingVariants.get(request.sessionId()))
        .filter(playing -> !playing.equals(request.variantLabel()))
        .filter(playing -> canProduceWithoutRelocation(session, playing, requestedIndex));
  }

  // A job attempt that no longer runs still holds its configured transcode slot until its handle
  // goes, so only a running job attempt keeps its variant.
  private boolean canProduceWithoutRelocation(
      StreamSession session, String variantLabel, int segmentIndex) {
    if (session.getVariantHandle(variantLabel).isEmpty()
        || !transcodeExecutor.isRunning(session.getSessionId(), variantLabel)) {
      return false;
    }

    var segmentName = variantLabel + "/" + SegmentNames.mediaSegmentName(segmentIndex);
    return !requiresRelocation(session, variantLabel, segmentName);
  }

  // Answers the labels of the variants it stopped.
  private List<String> doStopVideoVariantsExcept(StreamSession session, Set<String> keptLabels) {
    var stopped =
        session.getVariantHandles().keySet().stream()
            .filter(label -> !keptLabels.contains(label))
            .toList();
    if (stopped.isEmpty()) {
      return stopped;
    }

    for (var variantLabel : stopped) {
      stopVariant(session, variantLabel);
    }

    runtimeRegistry.save(session);
    return stopped;
  }

  private void stopVariant(StreamSession session, String variantLabel) {
    if (transcodeExecutor.isRunning(session.getSessionId(), variantLabel)) {
      transcodeExecutor.stopVariant(session.getSessionId(), variantLabel);
    }

    session.removeVariantHandle(variantLabel);
    seekPriority.variantChanged(session, variantLabel);
  }

  private OnDemandStart tryStartVariantOnDemand(SegmentRequest request) {
    var sessionId = request.sessionId();
    var variantLabel = request.variantLabel();
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null || !needsOnDemandStart(session, variantLabel, request.segmentName())) {
      return OnDemandStart.NOT_STARTED;
    }

    var startSequenceNumber =
        SegmentNames.indexOf(request.segmentName()).orElseGet(() -> currentSegment(session));
    // The played variant must not keep the requested one from starting: when no slot was free and
    // the start fails, it stops if that frees the slot and the start is tried once more (ADR 0089);
    // a start failing for another reason leaves it running.
    var shortage = slotShortage(session, variantLabel);
    var refusal = attemptOnDemandStart(session, variantLabel, startSequenceNumber);
    if (refusal.isPresent()
        && shortage.any()
        && isNewestMediaSegmentRequest(request)
        && stopOwnVariantsToMakeRoom(session, variantLabel, shortage)) {
      refusal = attemptOnDemandStart(session, variantLabel, startSequenceNumber);
    }

    if (refusal.isPresent()) {
      log.warn(
          "Variant {} of session {} did not start on demand at segment {}: {}",
          variantLabel,
          sessionId,
          startSequenceNumber,
          refusal.get());
      return refusedStart(shortage.any());
    }

    log.info(
        "Started variant {} of session {} on demand at segment {}",
        variantLabel,
        sessionId,
        startSequenceNumber);
    return OnDemandStart.STARTED;
  }

  private static OnDemandStart refusedStart(boolean slotShortage) {
    if (slotShortage) {
      return OnDemandStart.NO_FREE_SLOT;
    }

    return OnDemandStart.NOT_STARTED;
  }

  // Stops the stream session's other video variants, the left variant among them, whose stop frees
  // the slots that the start lacks. Answers whether it stopped any.
  private boolean stopOwnVariantsToMakeRoom(
      StreamSession session, String variantLabel, SlotShortage shortage) {
    var kept =
        session.getVariantHandles().keySet().stream()
            .filter(
                label -> label.equals(variantLabel) || !freesTakenSlots(session, label, shortage))
            .collect(Collectors.toSet());
    var stopped = doStopVideoVariantsExcept(session, kept);
    if (leftVariant(session).isEmpty()) {
      sessionsKeepingLeftVariant.remove(session.getSessionId());
    }

    if (stopped.isEmpty()) {
      return false;
    }

    log.info(
        "Stopped variants {} of session {} to make room for variant {}",
        stopped,
        session.getSessionId(),
        variantLabel);
    return true;
  }

  private Optional<String> attemptOnDemandStart(
      StreamSession session, String variantLabel, int startSequenceNumber) {
    var place = transcodeLimit.tryReserve(session);
    if (place.isEmpty()) {
      return Optional.of("the transcode limit is reached");
    }

    try (var _ = place.get()) {
      startVariant(session, variantLabel, startSequenceNumber);
      runtimeRegistry.save(session);
      return Optional.empty();
    } catch (TranscodeException e) {
      return Optional.of(e.getMessage());
    }
  }

  private boolean needsOnDemandStart(
      StreamSession session, String variantLabel, String segmentName) {
    if (!session.offersVariant(variantLabel)
        || session.isFinishedResume()
        || session.getVariantHandle(variantLabel).isPresent()
        || isUnadvertisedMediaSegment(session, segmentName)
        || transcodeExecutor.hasHardwareEncoderFailed(session.getSessionId(), variantLabel)) {
      return false;
    }

    return SegmentNames.indexOf(segmentName).isEmpty()
        || !segmentStore.segmentExists(session.getSessionId(), segmentName);
  }

  // Which of a configured transcode slot and a worker job slot are taken for the variant's start.
  private SlotShortage slotShortage(StreamSession session, String variantLabel) {
    return SlotShortage.builder()
        .configuredTranscodeSlot(!hasConfiguredTranscodeSlotFor(session))
        .workerJobSlot(!hasFreeWorkerJobSlotFor(session, variantLabel))
        .usableTargets(eligibleTargets(session, variantLabel))
        .build();
  }

  // Only a worker that can run the variant's job attempt offers it a slot: for a pinned variant,
  // a worker that advertises its pinned encoder.
  private boolean hasFreeWorkerJobSlotFor(StreamSession session, String variantLabel) {
    var freeSlots =
        session
            .getPinnedEncoder(variantLabel)
            .map(pinned -> transcodeExecutor.availableSlots(session.getTranscodeDecision(), pinned))
            .orElseGet(() -> transcodeExecutor.availableSlots(session.getTranscodeDecision()));
    return freeSlots > 0;
  }

  private boolean hasConfiguredTranscodeSlotFor(StreamSession session) {
    return !countsAgainstTranscodeLimit(session) || freeConfiguredTranscodeSlots() > 0;
  }

  /**
   * The configured transcode limit minus the running job attempts of every stream session that
   * encodes the video and the places that starts hold while their job attempts dispatch. A
   * suspended or stopped variant has no running job attempt.
   */
  public long freeConfiguredTranscodeSlots() {
    return transcodeLimit.freePlaces();
  }

  /**
   * The transcode limit across stream sessions that encode the video (ADR 0089). A start gives its
   * reserved place back once the limit counts its saved job attempt or the dispatch fails, so two
   * starts never both take the last place; the monitor guards only counts, never a dispatch.
   */
  private final class TranscodeLimit {

    private int reservedPlaces;

    private synchronized long freePlaces() {
      var runningJobAttempts =
          runtimeRegistry.findAll().stream()
              .filter(ProducerLifecycleService::countsAgainstTranscodeLimit)
              .mapToLong(ProducerLifecycleService::countRunningJobAttempts)
              .sum();
      return properties.maxConcurrentTranscodes() - runningJobAttempts - reservedPlaces;
    }

    // Empty when no place is free. A stream session that copies the video needs no place.
    private synchronized Optional<TranscodeLimitPlace> tryReserve(StreamSession session) {
      if (!countsAgainstTranscodeLimit(session)) {
        return Optional.of(() -> {});
      }

      if (freePlaces() <= 0) {
        return Optional.empty();
      }

      reservedPlaces++;
      return Optional.of(this::giveBack);
    }

    private synchronized void giveBack() {
      reservedPlaces--;
    }
  }

  // A place under the transcode limit that a start holds while its job attempt dispatches.
  private interface TranscodeLimitPlace extends AutoCloseable {

    @Override
    void close();
  }

  // A direct-play stream session starts no job attempt and holds no transcode decision.
  private static boolean countsAgainstTranscodeLimit(StreamSession session) {
    return session.getDelivery() == StreamDelivery.HLS
        && countsAgainstTranscodeLimit(session.getTranscodeDecision());
  }

  private static boolean copiesVideo(StreamSession session) {
    return session.getTranscodeDecision().transcodeMode().copiesVideo();
  }

  // A stream session that copies the video, with or without an audio encode, takes no place.
  private static boolean countsAgainstTranscodeLimit(TranscodeDecision decision) {
    return !decision.transcodeMode().copiesVideo();
  }

  private static long countRunningJobAttempts(StreamSession session) {
    return session.getVariantHandles().values().stream()
        .filter(ProducerLifecycleService::takesConfiguredTranscodeSlot)
        .count();
  }

  private static boolean takesConfiguredTranscodeSlot(TranscodeHandle handle) {
    return handle.status() == TranscodeStatus.ACTIVE;
  }

  public void ensurePositioned(UUID sessionId, String variantLabel, String segmentName) {
    tryRelocateOrResume(sessionId, variantLabel, segmentName);
  }

  // Throws TranscodeException when the new job attempt fails to start.
  private boolean tryRelocateOrResume(UUID sessionId, String variantLabel, String segmentName) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null || !session.offersVariant(variantLabel)) {
      return false;
    }

    if (segmentStore.segmentExists(sessionId, segmentName)) {
      return false;
    }

    if (session.isSuspended()) {
      return withSessionLock(sessionId, () -> tryResume(sessionId, variantLabel, segmentName));
    }

    if (!requiresRelocation(session, variantLabel, segmentName)) {
      return false;
    }

    return withSessionLock(sessionId, () -> tryRelocate(sessionId, variantLabel, segmentName));
  }

  public void suspend(UUID sessionId) {
    withSessionLock(sessionId, () -> doSuspend(sessionId));
  }

  private void doSuspend(UUID sessionId) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null) {
      return;
    }

    transcodeExecutor.stop(session.getSessionId());
    sessionsKeepingLeftVariant.remove(sessionId);
    for (var entry : session.getVariantHandles().entrySet()) {
      var handle = entry.getValue();
      if (handle.status() != TranscodeStatus.ACTIVE) {
        continue;
      }

      session.setVariantHandle(entry.getKey(), handle.withStatus(TranscodeStatus.SUSPENDED));
    }

    runtimeRegistry.save(session);
    session
        .getVariantHandles()
        .keySet()
        .forEach(label -> seekPriority.variantChanged(session, label));
  }

  /**
   * Removes the session from the registry under the session mutex, so an in-flight replace either
   * completes (and its saved session is removed here) or observes the removal — a destroyed session
   * can never be resurrected by a racing save.
   */
  public boolean removeSession(UUID sessionId) {
    return withSessionLock(sessionId, () -> runtimeRegistry.removeById(sessionId).isPresent());
  }

  /** {@link #removeSession}, but only when no request reached the session since the cutoff. */
  public boolean removeSessionIfLastAccessedBefore(UUID sessionId, Instant cutoff) {
    return withSessionLock(
        sessionId, () -> runtimeRegistry.removeIfLastAccessedBefore(sessionId, cutoff));
  }

  /**
   * Stops every producer of a session already removed from the registry. Taking the mutex closes
   * the window where a concurrent replace could start a producer for a destroyed session.
   */
  public void stopForDestroy(UUID sessionId) {
    withSessionLock(sessionId, () -> transcodeExecutor.destroySession(sessionId));
  }

  private ReplaceResult doReplace(ReplaceProducerCommand command) {
    var session = runtimeRegistry.findById(command.sessionId()).orElse(null);
    if (session == null) {
      return new ReplaceResult.SessionGone();
    }

    if (segmentStore.segmentExists(command.sessionId(), command.segmentName())) {
      return new ReplaceResult.Superseded();
    }

    var handle = session.getVariantHandle(command.variantLabel()).orElse(null);
    if (handle == null
        || !handle.attemptId().equals(command.expectedAttemptId())
        || !isReplaceableStatus(handle, session, command.reason())) {
      return new ReplaceResult.Superseded();
    }

    var producerRunning = transcodeExecutor.isRunning(command.sessionId(), command.variantLabel());
    if (producerRunning && command.reason() != ReplacementReason.STALLED) {
      // Only a stall observation licenses stopping a live producer; a caller claiming death
      // against a producer that is running holds a stale view (e.g. another waiter's healthy
      // replacement) and must re-observe instead.
      return new ReplaceResult.Superseded();
    }

    if (producerRunning) {
      transcodeExecutor.stopVariant(command.sessionId(), command.variantLabel());
    }

    var noFreeSlot = !hasFreeWorkerJobSlotFor(session, command.variantLabel());
    var result = startReplacement(session, command);
    if (result instanceof ReplaceResult.Refused && noFreeSlot && command.makesRoom()) {
      return makeRoomForReplacement(session, command, result);
    }

    return result;
  }

  private ReplaceResult startReplacement(StreamSession session, ReplaceProducerCommand command) {
    TranscodeHandle replacement;
    try {
      replacement =
          transcodeExecutor.start(
              jobAttemptRequest(session, command.variantLabel(), command.segmentIndex()),
              command.target());
    } catch (TranscodeException refusal) {
      return new ReplaceResult.Refused(refusal.getMessage());
    }

    installHandle(session, command.variantLabel(), replacement);
    runtimeRegistry.save(session);
    seekPriority.variantChanged(session, command.variantLabel());
    return new ReplaceResult.Replaced(replacement.attemptId());
  }

  // Like an on-demand start, a replacement that finds no free slot stops the stream session's own
  // left variant first when that frees a slot on the replacement's target, then asks its caller to
  // look for another stream session's left variant.
  private ReplaceResult makeRoomForReplacement(
      StreamSession session, ReplaceProducerCommand command, ReplaceResult refused) {
    var result = refused;
    var onTarget =
        replacementShortage(session, command.variantLabel()).toBuilder()
            .usableTargets(Set.of(command.target()))
            .build();
    if (stopOwnVariantsToMakeRoom(session, command.variantLabel(), onTarget)) {
      result = startReplacement(session, command);
    }

    if (result instanceof ReplaceResult.Replaced
        || !command.reclaim().tryRequest(replacementShortage(session, command.variantLabel()))) {
      return result;
    }

    return new ReplaceResult.NoFreeSlot();
  }

  // A replacement starts without checking the configured transcode limit, so it lacks only a
  // worker job slot.
  private SlotShortage replacementShortage(StreamSession session, String variantLabel) {
    return SlotShortage.builder()
        .configuredTranscodeSlot(false)
        .workerJobSlot(true)
        .usableTargets(eligibleTargets(session, variantLabel))
        .build();
  }

  private boolean doExhaust(UUID sessionId, String variantLabel, UUID expectedAttemptId) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null) {
      return false;
    }

    // SUSPENDED is exhaustible here: with a healthy suspension every replacement supersedes
    // instead of consuming a target, so exhaustion is only ever reached when nothing — not even a
    // resume — can produce the segment (e.g. no eligible targets after a failed resume).
    var handle = session.getVariantHandle(variantLabel).orElse(null);
    if (handle == null || !handle.attemptId().equals(expectedAttemptId)) {
      return false;
    }

    // The last attempt can be alive but stalled; FAILED promises "no producer", so honor it.
    if (transcodeExecutor.isRunning(sessionId, variantLabel)) {
      transcodeExecutor.stopVariant(sessionId, variantLabel);
    }

    session.setVariantHandle(variantLabel, handle.withStatus(TranscodeStatus.FAILED));
    runtimeRegistry.save(session);
    seekPriority.variantChanged(session, variantLabel);
    return true;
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

  private TranscodeRequest jobAttemptRequest(
      StreamSession session, String variantLabel, int requestedStart) {
    var request =
        baseRequest(session, variantLabel, startWithSourceMedia(session, requestedStart))
            .encoderPreset(pinEncoderPreset(session, variantLabel));

    var variant =
        session.getVariants().stream()
            .filter(candidate -> candidate.label().equals(variantLabel))
            .findFirst();
    if (variant.isPresent()) {
      var frameRate = variant.get().frameRate();
      request.width(variant.get().width());
      request.height(variant.get().height());
      request.bitrate(variant.get().videoBitrate());
      request.outputFrameRate(Optional.of(frameRate));
      return request.build();
    }

    // Only a copy runs without a ladder, and it keeps the displayed source picture.
    var probe = session.getMediaProbe();
    var source = probe.displayedSize();
    request.width(source.width());
    request.height(source.height());
    request.bitrate(probe.bitrate());
    return request.build();
  }

  /**
   * A media segment needs the encoder relocated when it lies behind the job attempt's start, or so
   * far ahead of its own output that waiting would stall longer than restarting; segments earlier
   * attempts stored are not that output. A request past the last source segment counts as for it.
   */
  private boolean requiresRelocation(
      StreamSession session, String variantLabel, String segmentName) {
    var requestedIndex = SegmentNames.indexOf(segmentName);
    var handle = session.getVariantHandle(variantLabel);
    if (requestedIndex.isEmpty() || handle.isEmpty()) {
      return false;
    }

    var startSequenceNumber = handle.get().startSequenceNumber();
    var neededStart = startWithSourceMedia(session, requestedIndex.getAsInt());
    if (neededStart < startSequenceNumber) {
      return true;
    }

    var probeIndex =
        timelineOf(session).mediaSegmentIndexBefore(neededStart, FORWARD_RELOCATION_GAP);
    if (probeIndex < startSequenceNumber) {
      return false;
    }

    return !seekPriority.runningJobAttemptHasStored(session, variantLabel, probeIndex);
  }

  // A relocation restarts only the requested variant (ADR 0019).
  private boolean tryRelocate(UUID sessionId, String variantLabel, String segmentName) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null || !requiresRelocation(session, variantLabel, segmentName)) {
      return false;
    }

    if (segmentStore.segmentExists(sessionId, segmentName)) {
      return false;
    }

    var segmentIndex = SegmentNames.indexOf(segmentName).orElseThrow();
    // Before the start, which can fail and leave the seek to a recovery replacement.
    seekPriority.seekStarted(session, variantLabel, segmentIndex);
    if (transcodeExecutor.isRunning(sessionId, variantLabel)) {
      transcodeExecutor.stopVariant(sessionId, variantLabel);
    }

    startVariant(session, variantLabel, segmentIndex);
    session.setLastAccessedAt(Instant.now());
    runtimeRegistry.save(session);
    seekPriority.variantChanged(session, variantLabel);

    log.info(
        "Relocated variant {} of session {} to segment {}", variantLabel, sessionId, segmentIndex);
    return true;
  }

  /**
   * Settles a stream copy's completed job attempt (ADR 0052). Completion comes only after the
   * server accepted the last segment, so stored segments ending short of the playlist's last show a
   * short copy. A source-ended-early report caps later starts.
   */
  public Optional<ShortCopy> settleCompletedJobAttempt(@NonNull CompletedJobAttempt completion) {
    return withSessionLock(
        completion.streamSessionId(),
        () ->
            runtimeRegistry
                .findById(completion.streamSessionId())
                .map(session -> recordCompletedJobAttempt(session, completion))
                .map(session -> rememberWhereTheSourceEnded(session, completion))
                .filter(session -> session.getTranscodeDecision().transcodeMode().copiesVideo())
                .flatMap(session -> shortCopyShownBy(session, completion)));
  }

  // A completed job attempt passed over every audio rendition segment it did not store, so its
  // completion is recorded before the short-copy filter, which only a copy's completion settles.
  private StreamSession recordCompletedJobAttempt(
      StreamSession session, CompletedJobAttempt completion) {
    handleOf(session, completion.jobAttemptId())
        .ifPresent(
            handle ->
                evidenceOf(session.getSessionId(), completion.jobAttemptId(), handle)
                    .markCompleted());
    return session;
  }

  private static StreamSession rememberWhereTheSourceEnded(
      StreamSession session, CompletedJobAttempt completion) {
    completion
        .sourceEndedEarly()
        .ifPresent(
            report -> session.markLastSegmentWithSourceMedia(report.lastSegmentWithSourceMedia()));
    return session;
  }

  // A job attempt never starts past the last segment that holds a source sample: one started there
  // fills every later advertised segment of an encode with the last frame and silence (ADR 0037,
  // early ends).
  private static int startWithSourceMedia(StreamSession session, int requestedStart) {
    var last = session.getLastSegmentWithSourceMedia();
    if (last.isEmpty()) {
      return requestedStart;
    }

    return Math.min(requestedStart, last.getAsInt());
  }

  private Optional<ShortCopy> shortCopyShownBy(
      StreamSession session, CompletedJobAttempt completion) {
    var variantLabel = completion.variantLabel();
    var handle =
        session
            .getVariantHandle(variantLabel)
            .filter(current -> current.attemptId().equals(completion.jobAttemptId()));
    if (handle.isEmpty()) {
      return Optional.empty();
    }

    var timeline = timelineOf(session);
    var firstMissing = handle.get().startSequenceNumber();
    while (timeline.advertises(firstMissing)
        && segmentStore.segmentExists(
            session.getSessionId(),
            SegmentNames.storedSegmentName(
                variantLabel, SegmentNames.mediaSegmentName(firstMissing)))) {
      firstMissing++;
    }

    // The worker fails a job attempt that stores no media segment instead of completing it.
    if (!timeline.advertises(firstMissing) || firstMissing == handle.get().startSequenceNumber()) {
      return Optional.empty();
    }

    var probed = ShortCopy.endingWith(firstMissing - 1, timeline, session.getMediaProbe());
    var shortCopy = completion.sourceEndedEarly().map(probed::settledBy).orElse(probed);
    if (!session.tryMarkShortCopy(shortCopy)) {
      return Optional.empty();
    }

    runtimeRegistry.save(session);
    log.info(
        "Copy of session {} ran short after media segment {} of {}: every source stream ended: {}",
        session.getSessionId(),
        shortCopy.lastMediaSegmentIndex(),
        timeline.mediaSegmentCount(),
        shortCopy.everySourceStreamEnded());
    return Optional.of(shortCopy);
  }

  private void doAudioRenditionSegmentStored(AudioRenditionSegmentStoredEvent stored) {
    var index = SegmentNames.indexOf(stored.segmentName());
    if (index.isEmpty()) {
      return;
    }

    var session = runtimeRegistry.findById(stored.streamSessionId()).orElse(null);
    if (session == null) {
      return;
    }

    var handle = handleOf(session, stored.jobAttemptId()).orElse(null);
    if (handle == null) {
      return;
    }

    evidenceOf(session.getSessionId(), stored.jobAttemptId(), handle)
        .storedRenditionSegment(stored.streamIndex(), index.getAsInt());
  }

  // A job attempt that started at or before an audio rendition's missing segment passed it over
  // when it stored a later segment of the rendition or completed (ADR 0043).
  private boolean wasPassedOver(SegmentRequest request) {
    var index = SegmentNames.indexOf(request.segmentName());
    if (!request.isAudioRendition() || index.isEmpty()) {
      return false;
    }

    var attempts = passedOverAttempts.get(request.sessionId());
    if (attempts == null) {
      return false;
    }

    var streamIndex = request.audioRenditionStreamIndex().orElseThrow();
    return attempts.values().stream()
        .anyMatch(attempt -> attempt.passedOverRenditionSegment(streamIndex, index.getAsInt()));
  }

  // The session's job attempt whose id matches, across every variant: an audio rendition's writer
  // is the requested variant's attempt, but the evidence names no variant (ADR 0043).
  private static Optional<TranscodeHandle> handleOf(StreamSession session, UUID attemptId) {
    return session.getVariantHandles().values().stream()
        .filter(handle -> handle.attemptId().equals(attemptId))
        .findFirst();
  }

  // The session's evidence for one job attempt, created from the handle that ran it. A seek that
  // replaces the attempt does not undo what it passed over, so the evidence outlives the handle.
  private PassedOverAttempt evidenceOf(UUID sessionId, UUID attemptId, TranscodeHandle handle) {
    return passedOverAttempts
        .computeIfAbsent(sessionId, _ -> new ConcurrentHashMap<>())
        .computeIfAbsent(attemptId, _ -> new PassedOverAttempt(handle.startSequenceNumber()));
  }

  // Accessed only under the session lock.
  private static final class PassedOverAttempt {

    private final int start;
    private boolean completed;
    private final Map<Integer, Integer> highestStoredSegmentIndex = new HashMap<>();

    private PassedOverAttempt(int start) {
      this.start = start;
    }

    private void storedRenditionSegment(int streamIndex, int index) {
      highestStoredSegmentIndex.merge(streamIndex, index, Math::max);
    }

    private void markCompleted() {
      completed = true;
    }

    private boolean passedOverRenditionSegment(int streamIndex, int requestedIndex) {
      return start <= requestedIndex
          && (completed
              || highestStoredSegmentIndex.getOrDefault(streamIndex, Integer.MIN_VALUE)
                  > requestedIndex);
    }
  }

  /**
   * Whether the segment lies past the stream session's normal end: past its short copy, or in a
   * stream session that has already ended normally because it resumes at or beyond its media end.
   */
  public boolean liesPastTheNormalEnd(UUID sessionId, String segmentName) {
    return runtimeRegistry
        .findById(sessionId)
        .map(session -> liesPastTheNormalEnd(session, segmentName))
        .orElse(false);
  }

  private static boolean liesPastTheNormalEnd(StreamSession session, String segmentName) {
    return answerPastTheEnd(session, segmentName)
        .filter(RecoveryResult.PAST_THE_NORMAL_END::equals)
        .isPresent();
  }

  // How recovery answers a segment that no job attempt of the stream session can produce: every
  // segment of a finished resume, and a segment past a short copy; empty for every other segment.
  private static Optional<RecoveryResult> answerPastTheEnd(
      StreamSession session, String segmentName) {
    if (session.isFinishedResume()) {
      return Optional.of(RecoveryResult.PAST_THE_NORMAL_END);
    }

    return session
        .getShortCopy()
        .filter(
            shortCopy ->
                SegmentNames.indexOf(segmentName).stream()
                    .anyMatch(index -> index > shortCopy.lastMediaSegmentIndex()))
        .map(ProducerLifecycleService::answerPast);
  }

  private static RecoveryResult answerPast(ShortCopy shortCopy) {
    if (shortCopy.everySourceStreamEnded()) {
      return RecoveryResult.PAST_THE_NORMAL_END;
    }

    return RecoveryResult.PAST_A_FAILED_COPY;
  }

  /**
   * The media time the requested variant's stored segments cover without a gap around the position;
   * the requested variant is the newest media-segment request's, else the first listed. Empty for
   * direct play and when the segment holding the position is not stored.
   */
  public Optional<MediaTimeRange> producedRangeAround(
      @NonNull StreamSession session, @NonNull Duration position) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Optional.empty();
    }

    var timeline = timelineOf(session);
    var variantLabel = requestedVariant(session);
    // Media that runs past its probed duration stores media segments that the playlist never
    // advertises, and the run ends at the last advertised one.
    IntPredicate stored =
        index ->
            timeline.advertises(index)
                && segmentStore.segmentExists(
                    session.getSessionId(),
                    SegmentNames.storedSegmentName(
                        variantLabel, SegmentNames.mediaSegmentName(index)));
    var holding = timeline.mediaSegmentIndexAt(position);
    if (!stored.test(holding)) {
      return Optional.empty();
    }

    var first = holding;
    while (stored.test(first - 1)) {
      first--;
    }

    var last = holding;
    while (stored.test(last + 1)) {
      last++;
    }

    var start = timeline.mediaSegmentEnd(first).minus(timeline.mediaSegmentDuration(first));
    return Optional.of(new MediaTimeRange(start, timeline.mediaSegmentEnd(last)));
  }

  private String requestedVariant(StreamSession session) {
    var newest = newestMediaSegmentRequests.get(session.getSessionId());
    if (newest == null) {
      return firstListedVariant(session);
    }

    return newest.variantLabel();
  }

  /** A session that no longer exists advertises nothing to refuse, so this answers false. */
  public boolean isUnadvertisedMediaSegment(UUID sessionId, String segmentName) {
    return runtimeRegistry
        .findById(sessionId)
        .map(session -> isUnadvertisedMediaSegment(session, segmentName))
        .orElse(false);
  }

  private boolean isUnadvertisedMediaSegment(StreamSession session, String segmentName) {
    return SegmentNames.indexOf(segmentName).stream()
        .anyMatch(index -> !timelineOf(session).advertises(index));
  }

  private MediaSegmentTimeline timelineOf(StreamSession session) {
    return MediaSegmentTimelines.of(session, properties);
  }

  private boolean tryResume(UUID sessionId, String variantLabel, String segmentName) {
    var session = runtimeRegistry.findById(sessionId).orElse(null);
    if (session == null || !session.isSuspended()) {
      return false;
    }

    var segmentIndex = SegmentNames.indexOf(segmentName).orElseGet(() -> currentSegment(session));

    startVariant(session, variantLabel, segmentIndex);
    session.setLastAccessedAt(Instant.now());
    runtimeRegistry.save(session);

    log.info(
        "Resumed variant {} of suspended session {} at segment {}",
        variantLabel,
        sessionId,
        segmentIndex);
    return true;
  }

  private void startVariant(StreamSession session, String variantLabel, int startSequenceNumber) {
    var request = jobAttemptRequest(session, variantLabel, startSequenceNumber);
    installHandle(session, variantLabel, transcodeExecutor.start(request));
  }

  // The first job attempt that reports an encoder pins the variant to that encoder backend. Every
  // started job attempt moves the session's start segment, which the current segment falls back to
  // before the player requests a media segment, to its first media segment.
  private void installHandle(StreamSession session, String variantLabel, TranscodeHandle handle) {
    seekPriority.jobAttemptStarted(session, variantLabel, handle);
    session.setVariantHandle(variantLabel, handle);
    session.setCurrentSegment(handle.startSequenceNumber());
    handle.encoder().ifPresent(encoder -> session.pinEncoder(variantLabel, encoder));
  }

  private TranscodeRequest.TranscodeRequestBuilder baseRequest(
      StreamSession session, String variantLabel, int startSequenceNumber) {
    var timeline = timelineOf(session);
    var readTime = timeline.lastKeyframeReadTime(startSequenceNumber);
    return TranscodeRequest.builder()
        .sessionId(session.getSessionId())
        .variantLabel(variantLabel)
        .pinnedEncoder(session.getPinnedEncoder(variantLabel))
        .sourcePath(session.getSourcePath())
        .keyframeSeekPosition(timeline.keyframeSeekPosition(startSequenceNumber))
        .readFromLastKeyframePresentingAtOrBefore(readTime)
        .videoEnd(readTime.flatMap(_ -> session.getMediaProbe().scannedVideoEnd()))
        .exactSegmentStarts(MediaSegmentTimelines.exactSegmentStartsOf(session, timeline))
        .targetSegmentDuration(timeline.targetSegmentDurationSeconds())
        .transcodeDecision(session.getTranscodeDecision())
        .startSequenceNumber(startSequenceNumber)
        .mediaSegmentCount(timeline.mediaSegmentCount())
        .advertisedEnd(advertisedEnd(timeline));
  }

  // Every encoded stream may hold its last frame or pad with silence up to the last advertised
  // segment's end, so a source that ends early still fills every advertised segment (ADR 0037).
  private static Optional<Duration> advertisedEnd(MediaSegmentTimeline timeline) {
    if (timeline.mediaSegmentCount() == 0) {
      return Optional.empty();
    }

    return Optional.of(timeline.mediaSegmentEnd(timeline.mediaSegmentCount() - 1));
  }

  private EncoderPreset pinEncoderPreset(StreamSession session, String variantLabel) {
    return session.pinEncoderPreset(
        variantLabel,
        () ->
            serverSettings.resolveEncoderPreset(session.getTranscodeDecision().videoCodecFamily()));
  }

  private void withSessionLock(UUID sessionId, Runnable action) {
    withSessionLock(
        sessionId,
        () -> {
          action.run();
          return null;
        });
  }

  private <T> T withSessionLock(UUID sessionId, Supplier<T> action) {
    var lock = sessionMutex.getMutex(sessionId);
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }
}
