package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TimelineReport;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.HeldRequestQuery;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.JobAttemptPauseCommands;
import com.streamarr.server.services.streaming.PlaybackLock;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * Names the job attempts that give up CPU to a seek's pending first segment, and with the same
 * leads those {@link HoldBack} holds back (ADR 0099). No job attempt that a player's segment
 * request waits on yields.
 */
@Slf4j
public class JobAttemptPauser {

  // Clients report their timeline every 10 s of playback; a report older than three intervals is
  // too sparse to place the viewer.
  private static final Duration FRESH_REPORT = Duration.ofSeconds(30);
  private static final String YIELDED_ATTEMPTS_METRIC =
      "streamarr.streaming.seek_yielded_job_attempts";
  private static final String LOCK_WAIT_METRIC = "streamarr.streaming.pause_lock_wait";

  private final JobAttemptControl jobAttemptControl;
  private final JobAttemptPauseCommands pauseCommands;
  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final HeldRequestQuery heldRequests;
  private final StreamingProperties properties;
  private final Clock clock;
  private final MeterRegistry meterRegistry;
  private final Counter yieldedAttempts;
  private final Timer lockWaits;
  private final Timer yieldSends;
  // Guarded by this monitor.
  private final HoldBack holdBack;

  // Guarded by this monitor.
  private final Map<StreamSessionRegistration, PauseEvidence> evidence = new HashMap<>();
  private final Map<ExecutionTargetId, Set<UUID>> yielding = new HashMap<>();

  @Builder
  private JobAttemptPauser(
      @NonNull JobAttemptControl jobAttemptControl,
      @NonNull JobAttemptPauseCommands pauseCommands,
      @NonNull RuntimeStreamSessionRegistry runtimeRegistry,
      @NonNull HeldRequestQuery heldRequests,
      @NonNull StreamingProperties properties,
      @NonNull MeterRegistry meterRegistry,
      Clock clock) {
    this.jobAttemptControl = jobAttemptControl;
    this.pauseCommands = pauseCommands;
    this.runtimeRegistry = runtimeRegistry;
    this.heldRequests = heldRequests;
    this.properties = properties;
    this.meterRegistry = meterRegistry;
    var chosenClock = clock;
    if (chosenClock == null) {
      chosenClock = Clock.systemUTC();
    }

    this.clock = chosenClock;
    yieldedAttempts =
        Counter.builder(YIELDED_ATTEMPTS_METRIC)
            .description("Job attempts that a yield-to-seek command names and the last one did not")
            .register(meterRegistry);
    lockWaits =
        Timer.builder(LOCK_WAIT_METRIC)
            .description("How long a thread waited for the lock that guards job attempt pauses")
            .register(meterRegistry);
    yieldSends = PauseCommand.YIELD_TO_SEEK.sendTimer(meterRegistry);
    holdBack = new HoldBack(pauseCommands, properties, chosenClock, meterRegistry);
  }

  private <T> T withPauseLock(Supplier<T> action) {
    var holding = PlaybackLock.PAUSES.beforeTaking(this);
    var wait = Timer.start(meterRegistry);
    synchronized (this) {
      wait.stop(lockWaits);
      return holding.call(action::get);
    }
  }

  private void withPauseLock(Runnable action) {
    withPauseLock(() -> {
      action.run();
      return null;
    });
  }

  // Guarded by this monitor.
  private Optional<PauseEvidence> evidenceOf(StreamSessionRegistration registration) {
    return Optional.ofNullable(evidence.get(registration));
  }

  // Guarded by this monitor. A stream session leaves the registry before it is forgotten here, so
  // evidence made for one that has left would never be removed.
  private Optional<PauseEvidence> evidenceToChange(StreamSessionRegistration registration) {
    return runtimeRegistry
        .find(registration)
        .map(_ -> evidence.computeIfAbsent(registration, _ -> new PauseEvidence()));
  }

  /**
   * A relocation for the request is about to start the variant's job attempt at the seek's first
   * segment. It replaces a seek that the variant still waited on. The seek's worker learns what to
   * pause once {@link #variantChanged} finds the seek's job attempt running.
   */
  void seekStarted(@NonNull SegmentRequest starting) {
    withPauseLock(() -> startSeek(starting));
  }

  private void startSeek(SegmentRequest starting) {
    evidenceToChange(starting.registration())
        .ifPresent(known -> known.seekStarted(starting, clock.instant()));
  }

  /**
   * A segment request of the variant waits for its segment, so the variant's job attempt stops
   * yielding at once.
   */
  void segmentRequestWaits(@NonNull StreamSession session, @NonNull String variantLabel) {
    withPauseLock(() -> releasePausesFor(session, variantLabel));
  }

  private void releasePausesFor(StreamSession session, String variantLabel) {
    reconsiderHoldBacks(session.getRegistration());
    var attempt = session.getVariantHandle(variantLabel).map(TranscodeHandle::attemptId);
    if (attempt.isEmpty()) {
      return;
    }

    // The yields name the worker, so no lookup waits on a worker connection under this monitor.
    yielding.entrySet().stream()
        .filter(entry -> entry.getValue().contains(attempt.get()))
        .map(Map.Entry::getKey)
        .toList()
        .forEach(this::sendYields);
  }

  /**
   * The player requested the media segment, which counts toward its position. A request within
   * stored media can move the viewer past the lead of a job attempt that a yield named, so the
   * yield is sent again without it.
   */
  void mediaSegmentRequested(@NonNull StreamSessionRegistration registration, int segmentIndex) {
    withPauseLock(() -> moveViewer(registration, segmentIndex));
  }

  private void moveViewer(StreamSessionRegistration registration, int segmentIndex) {
    evidenceToChange(registration).ifPresent(known -> known.segmentRequested(segmentIndex));
    var attempts =
        runtimeRegistry.find(registration).stream()
            .flatMap(session -> session.getVariantHandles().values().stream())
            .map(TranscodeHandle::attemptId)
            .collect(Collectors.toSet());
    yielding.entrySet().stream()
        .filter(entry -> entry.getValue().stream().anyMatch(attempts::contains))
        .map(Map.Entry::getKey)
        .toList()
        .forEach(this::sendYields);
    reconsiderHoldBacks(registration);
  }

  /**
   * The request ended, with its segment, without it or with a failure, which ends the seek that it
   * started. An audio rendition's request can have moved to another variant since.
   */
  void segmentRequestEnded(@NonNull SegmentRequest ended) {
    withPauseLock(() -> endSeekOf(ended));
  }

  private void endSeekOf(SegmentRequest ended) {
    evidenceOf(ended.registration())
        .map(known -> known.endSeekOf(ended))
        .ifPresent(targets -> targets.forEach(this::sendYields));
  }

  /**
   * The variant's job attempt started, was replaced, stopped or exhausted. A seek that waits on the
   * variant follows its running job attempt to that job attempt's worker, which then pauses what
   * the seek needs, and ends when its job attempt stops.
   */
  void variantChanged(@NonNull StreamSession session, @NonNull String variantLabel) {
    // Learned before this monitor: the lookup can wait behind a stop that waits for a segment
    // publication's file I/O, and no other stream session's request may wait with it.
    var running =
        new RunningVariant(
            session.getVariantHandle(variantLabel).map(TranscodeHandle::attemptId),
            runningTarget(session, variantLabel));
    withPauseLock(() -> variantChangedTo(session, variantLabel, running));
  }

  private record RunningVariant(Optional<UUID> attemptId, Optional<ExecutionTargetId> target) {}

  private void variantChangedTo(
      StreamSession session, String variantLabel, RunningVariant running) {
    reconsiderHoldBacks(session.getRegistration());
    var sessionEvidence = evidenceOf(session.getRegistration());
    var pending = sessionEvidence.flatMap(known -> known.pendingSeek(variantLabel));
    // A later change of the variant follows with the worker that it learned.
    var current = session.getVariantHandle(variantLabel).map(TranscodeHandle::attemptId);
    if (pending.isEmpty() || !running.attemptId().equals(current)) {
      return;
    }

    var target = running.target();
    if (target.isEmpty()) {
      endSeekWithoutJobAttempt(session, variantLabel, pending.get());
      return;
    }

    var earlier = pending.get().target();
    if (pending.get().announced() && target.equals(earlier)) {
      return;
    }

    sessionEvidence.ifPresent(known -> known.announceSeek(variantLabel, target.get()));
    earlier.filter(worker -> !worker.equals(target.get())).ifPresent(this::sendYields);
    var named = yieldingAttempts(target.get());
    if (!named.isEmpty() || yielding.containsKey(target.get())) {
      send(target.get(), named);
    }
  }

  // A seek whose job attempt failed to start keeps waiting for a recovery replacement while the
  // variant's handle stays active; a stopped, exhausted or suspended variant ends it.
  private void endSeekWithoutJobAttempt(
      StreamSession session, String variantLabel, PauseEvidence.PendingSeek pending) {
    var active = isActive(session, variantLabel);
    if (active && !pending.announced()) {
      return;
    }

    evidenceOf(session.getRegistration()).ifPresent(known -> known.endSeek(variantLabel));
    pending.target().ifPresent(this::sendYields);
  }

  private static boolean isActive(StreamSession session, String variantLabel) {
    return session
        .getVariantHandle(variantLabel)
        .filter(handle -> handle.status() == TranscodeStatus.ACTIVE)
        .isPresent();
  }

  private Optional<ExecutionTargetId> runningTarget(StreamSession session, String variantLabel) {
    if (!isActive(session, variantLabel)) {
      return Optional.empty();
    }

    return jobAttemptControl.runningExecutionTarget(session.getRegistration(), variantLabel);
  }

  /**
   * The job attempt started. A relocation, a recovery replacement or an on-demand start can begin
   * before media that the variant already stored, which the job attempt reproduces first.
   */
  void jobAttemptStarted(
      @NonNull StreamSession session,
      @NonNull String variantLabel,
      @NonNull TranscodeHandle handle) {
    withPauseLock(() -> noteStart(session, variantLabel, handle));
  }

  private void noteStart(StreamSession session, String variantLabel, TranscodeHandle handle) {
    evidenceToChange(session.getRegistration())
        .ifPresent(known -> known.jobAttemptStarted(variantLabel, handle));
  }

  /** A job attempt's upload stored the media segment, which counts as that job attempt's output. */
  void mediaSegmentPublished(@NonNull MediaSegmentPublishedEvent published) {
    withPauseLock(() -> recordSegmentStored(published));
  }

  // An upload can end after its stream session, which may have started again since.
  private void recordSegmentStored(MediaSegmentPublishedEvent published) {
    evidenceToChange(published.registration())
        .ifPresent(known -> {
          known.segmentStored(published);
          reconsiderHoldBacks(published.registration());
        });
  }

  /**
   * Whether the variant's running job attempt stored the segment itself, uploading in order from
   * its first segment; a segment only another attempt stored says nothing of its progress (ADR
   * 0019). It does not say whether the segment store still holds the segment.
   */
  boolean runningJobAttemptHasStored(
      @NonNull StreamSession session, @NonNull String variantLabel, int segmentIndex) {
    return withPauseLock(() -> hasReached(session, variantLabel, segmentIndex));
  }

  private boolean hasReached(StreamSession session, String variantLabel, int segmentIndex) {
    return session
        .getVariantHandle(variantLabel)
        .filter(handle -> handle.startSequenceNumber() <= segmentIndex)
        .flatMap(handle -> ownOutput(session, variantLabel, handle))
        .filter(output -> segmentIndex <= output.storedThrough())
        .isPresent();
  }

  // Guarded by this monitor. A job attempt's lead changes when its viewer moves, when it stores
  // media and when a player starts to wait on it.
  private void reconsiderHoldBacks(StreamSessionRegistration registration) {
    var session =
        runtimeRegistry
            .find(registration)
            .filter(found -> found.getDelivery() == StreamDelivery.HLS);
    if (session.isEmpty()) {
      holdBack.forget(registration);
      return;
    }

    holdBack.reconsider(registration, leadsOf(session.get()));
  }

  private List<HoldBack.AttemptLead> leadsOf(StreamSession session) {
    var viewerSegment = viewerSegment(session);
    if (viewerSegment.isEmpty()) {
      return List.of();
    }

    var registration = session.getRegistration();
    return session.getVariantHandles().entrySet().stream()
        .filter(entry -> !heldRequests.holdsRequestsOn(registration, entry.getKey()))
        .flatMap(entry ->
            attemptLead(session, entry.getKey(), entry.getValue(), viewerSegment.getAsInt())
                .stream())
        .toList();
  }

  private Optional<HoldBack.AttemptLead> attemptLead(
      StreamSession session, String variantLabel, TranscodeHandle handle, int viewerSegment) {
    var target = uploadTarget(session, variantLabel, handle);
    if (target.isEmpty() || !isActive(session, variantLabel)) {
      return Optional.empty();
    }

    return ownLead(session, variantLabel, handle, viewerSegment)
        .map(lead ->
            HoldBack.AttemptLead.builder()
                .attemptId(handle.attemptId())
                .target(target.get())
                .lead(lead.stored())
                .longestSegmentAhead(longestSegmentFrom(session, lead.nextIndex()))
                .build());
  }

  // A hold delays every segment that the job attempt makes after it, and a long merged segment
  // well past the next one can then reach the viewer too late.
  private Duration longestSegmentFrom(StreamSession session, int firstIndex) {
    var timeline = MediaSegmentTimelines.of(session, properties);
    var longest = Duration.ZERO;
    for (var index = firstIndex; timeline.advertises(index); index++) {
      var duration = timeline.mediaSegmentDuration(index);
      if (duration.compareTo(longest) > 0) {
        longest = duration;
      }
    }

    return longest;
  }

  /** The stream session ended, so its seeks wait for nothing. */
  void forgetSession(@NonNull StreamSessionRegistration registration) {
    withPauseLock(() -> forget(registration));
  }

  private void forget(StreamSessionRegistration registration) {
    holdBack.forget(registration);
    Optional.ofNullable(evidence.remove(registration))
        .map(PauseEvidence::seekTargets)
        .ifPresent(targets -> targets.forEach(this::sendYields));
  }

  // Guarded by this monitor. Sends only a change, because the hold limit still runs on the job
  // attempts that the last yield named.
  private void sendYields(ExecutionTargetId target) {
    var named = yieldingAttempts(target);
    if (!named.equals(yielding.getOrDefault(target, Set.of()))) {
      send(target, named);
    }
  }

  // Guarded by this monitor. Each new seek restarts the hold limit of the job attempts it names.
  private void send(ExecutionTargetId target, Set<UUID> named) {
    var previous = yielding.getOrDefault(target, Set.of());
    var newlyNamed = named.stream().filter(attemptId -> !previous.contains(attemptId)).count();
    if (named.isEmpty()) {
      yielding.remove(target);
    } else {
      yielding.put(target, named);
    }

    yieldSends.record(
        () -> pauseCommands.yieldToSeek(target, named, properties.seekPriorityHoldLimit()));
    yieldedAttempts.increment((double) newlyNamed);
    log.debug(
        "Sent a yield to seek to {} naming {} job attempts, {} newly",
        target,
        named.size(),
        newlyNamed);
  }

  // Guarded by this monitor.
  private Set<UUID> yieldingAttempts(ExecutionTargetId target) {
    if (!hasPendingSeekOn(target)) {
      return Set.of();
    }

    var named = new HashSet<UUID>();
    for (var session : runtimeRegistry.findAll()) {
      attemptsAhead(session, target).forEach(named::add);
    }

    return Set.copyOf(named);
  }

  // The seek of an ended start stays in the evidence until its cleanup, and nobody waits for it.
  private boolean hasPendingSeekOn(ExecutionTargetId target) {
    return evidence.entrySet().stream()
        .filter(entry -> entry.getValue().hasSeekOn(target))
        .anyMatch(entry -> runtimeRegistry.find(entry.getKey()).isPresent());
  }

  private Stream<UUID> attemptsAhead(StreamSession session, ExecutionTargetId target) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Stream.empty();
    }

    var viewerSegment = viewerSegment(session);
    if (viewerSegment.isEmpty()) {
      return Stream.empty();
    }

    var registration = session.getRegistration();
    return session.getVariantHandles().entrySet().stream()
        .filter(entry -> !hasSeekOn(target, registration, entry.getKey()))
        .filter(entry -> !heldRequests.holdsRequestsOn(registration, entry.getKey()))
        .filter(entry ->
            uploadTarget(session, entry.getKey(), entry.getValue())
                .filter(target::equals)
                .isPresent())
        .filter(entry ->
            leadsItsViewer(session, entry.getKey(), entry.getValue(), viewerSegment.getAsInt()))
        .map(entry -> entry.getValue().attemptId());
  }

  private boolean hasSeekOn(
      ExecutionTargetId target, StreamSessionRegistration registration, String variantLabel) {
    return evidenceOf(registration)
        .filter(known -> known.hasSeekOn(target, variantLabel))
        .isPresent();
  }

  // The worker comes from the job attempt's own uploads, not from jobAttemptControl, so that no
  // request waits for a worker connection that is busy publishing a segment. A job attempt that has
  // uploaded nothing has no own lead to name it for.
  private Optional<ExecutionTargetId> uploadTarget(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return ownOutput(session, variantLabel, handle).flatMap(PauseEvidence.OwnOutput::uploadedFrom);
  }

  private Optional<PauseEvidence.OwnOutput> ownOutput(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return evidenceOf(session.getRegistration())
        .flatMap(known -> known.ownOutput(variantLabel, handle));
  }

  // The attempt's own gapless stored media past the viewer's segment outlasts the hold limit, the
  // time to produce the longest segment ahead at real time, and the position margin, so its viewer
  // plays through the longest pause and every segment after it, even after many pauses.
  private boolean leadsItsViewer(
      StreamSession session, String variantLabel, TranscodeHandle handle, int viewerSegment) {
    return ownLead(session, variantLabel, handle, viewerSegment)
        .filter(lead ->
            lead.stored()
                    .compareTo(
                        properties
                            .seekPriorityHoldLimit()
                            .plus(longestSegmentFrom(session, lead.nextIndex()))
                            .plus(properties.seekPriorityPositionMargin()))
                > 0)
        .isPresent();
  }

  // The attempt's own gapless stored media past the viewer's segment, and its next segment's index;
  // empty when it produced nothing past the viewer or stored media not its own follows, as its next
  // work then reproduces that media rather than a budgeted segment.
  private Optional<OwnLead> ownLead(
      StreamSession session, String variantLabel, TranscodeHandle handle, int viewerSegment) {
    var timeline = MediaSegmentTimelines.of(session, properties);
    var ownSegments = ownSegments(session, variantLabel, handle);
    var stored = Duration.ZERO;
    var next = viewerSegment + 1;
    while (timeline.advertises(next) && ownSegments.test(next)) {
      stored = stored.plus(timeline.mediaSegmentDuration(next));
      next++;
    }

    if (handle.startSequenceNumber() >= next || isStored(session, variantLabel, next)) {
      return Optional.empty();
    }

    return Optional.of(new OwnLead(stored, next));
  }

  private record OwnLead(Duration stored, int nextIndex) {}

  private IntPredicate ownSegments(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return evidenceOf(session.getRegistration())
        .map(known -> known.ownSegments(variantLabel, handle))
        .orElse(_ -> false);
  }

  // Uploads tell it what the segment store holds, because a disk that answers slowly for one
  // stream session must not hold up the others here.
  private boolean isStored(StreamSession session, String variantLabel, int index) {
    return evidenceOf(session.getRegistration())
        .filter(known -> known.isStored(variantLabel, index))
        .isPresent();
  }

  // The farther of the reported position and the highest requested segment: a seek within stored
  // media relocates nothing, so the player's requests can run ahead of its last report.
  private OptionalInt viewerSegment(StreamSession session) {
    var requested =
        evidenceOf(session.getRegistration()).stream()
            .flatMapToInt(known -> known.highestRequestedSegment().stream());
    var reported =
        reportedPosition(session).stream()
            .mapToInt(MediaSegmentTimelines.of(session, properties)::mediaSegmentIndexAt);
    return IntStream.concat(reported, requested).max();
  }

  // A playing viewer's position advances with the clock from its report.
  private Optional<Duration> reportedPosition(StreamSession session) {
    var report = session.getLatestTimelineReport();
    if (report.isEmpty() || !isFreshReportAfterTheLatestSeek(session, report.get())) {
      return Optional.empty();
    }

    var position = Duration.ofSeconds(report.get().positionSeconds());
    if (report.get().state() == PlaybackState.PLAYING) {
      return Optional.of(
          position.plus(Duration.between(report.get().reportedAt(), clock.instant())));
    }

    return Optional.of(position);
  }

  private boolean isFreshReportAfterTheLatestSeek(StreamSession session, TimelineReport report) {
    if (report.state() == PlaybackState.STOPPED) {
      return false;
    }

    var latestSeek = evidenceOf(session.getRegistration()).flatMap(PauseEvidence::latestSeek);
    if (latestSeek.filter(seek -> !report.reportedAt().isAfter(seek)).isPresent()) {
      return false;
    }

    return !report.reportedAt().plus(FRESH_REPORT).isBefore(clock.instant());
  }
}
