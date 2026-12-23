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
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.segment.MediaSegmentTimelines;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
public class SeekPriority {

  // Clients report their timeline every 10 s of playback; a report older than three intervals is
  // too sparse to place the viewer.
  private static final Duration FRESH_REPORT = Duration.ofSeconds(30);
  private static final String YIELDED_ATTEMPTS_METRIC =
      "streamarr.streaming.seek_yielded_job_attempts";
  private static final String LOCK_WAIT_METRIC = "streamarr.streaming.pause_lock_wait";

  private final TranscodeExecutor transcodeExecutor;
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
  private final Map<VariantKey, PendingSeek> pendingSeeks = new HashMap<>();
  private final Map<UUID, Integer> highestRequestedSegments = new HashMap<>();
  private final Map<UUID, Integer> newestRequestedSegments = new HashMap<>();
  private final Map<UUID, Instant> latestSeeks = new HashMap<>();
  private final Map<ExecutionTargetId, Set<UUID>> yielding = new HashMap<>();
  private final Map<VariantKey, VariantOutput> outputs = new HashMap<>();

  @Builder
  private SeekPriority(
      @NonNull TranscodeExecutor transcodeExecutor,
      @NonNull RuntimeStreamSessionRegistry runtimeRegistry,
      @NonNull HeldRequestQuery heldRequests,
      @NonNull StreamingProperties properties,
      @NonNull MeterRegistry meterRegistry,
      Clock clock) {
    this.transcodeExecutor = transcodeExecutor;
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
    holdBack = new HoldBack(transcodeExecutor, properties, chosenClock, meterRegistry);
  }

  private <T> T withPauseLock(Supplier<T> action) {
    var wait = Timer.start(meterRegistry);
    synchronized (this) {
      wait.stop(lockWaits);
      return action.get();
    }
  }

  private void withPauseLock(Runnable action) {
    withPauseLock(() -> {
      action.run();
      return null;
    });
  }

  private record VariantKey(UUID sessionId, String variantLabel) {}

  // The segments that uploads of the variant's job attempts stored, its newest job attempt's apart
  // from all others. The newest is unknown while its first uploads come before its start is noted.
  private static final class VariantOutput {

    private final NavigableSet<Integer> storedByOthers = new TreeSet<>();
    private final Set<Integer> storedByNewest = new HashSet<>();
    private Optional<OwnOutput> newest = Optional.empty();

    private void start(TranscodeHandle handle) {
      storedByOthers.addAll(storedByNewest);
      storedByNewest.clear();
      newest = Optional.of(OwnOutput.atStart(handle));
    }

    private void store(MediaSegmentPublishedEvent published) {
      var own = newest.filter(output -> output.attemptId().equals(published.jobAttemptId()));
      if (own.isEmpty()) {
        storedByOthers.add(published.segmentIndex());
        return;
      }

      storedByNewest.add(published.segmentIndex());
      newest = own.map(output -> output.storedBy(published));
    }

    // Empty once the variant has started another job attempt.
    private Optional<OwnOutput> of(TranscodeHandle handle) {
      return newest.filter(output -> output.attemptId().equals(handle.attemptId()));
    }

    private boolean contains(int index) {
      return storedByNewest.contains(index) || storedByOthers.contains(index);
    }

    // The job attempt passes media that others stored right after its start. Past a gap, such
    // media ends what counts as its own, however late the server learns of it.
    private int ownThrough(OwnOutput own) {
      var firstMissing = own.start() + 1;
      while (storedByOthers.contains(firstMissing)) {
        firstMissing++;
      }

      var nextStored = storedByOthers.higher(firstMissing);
      if (nextStored == null) {
        return own.storedThrough();
      }

      return Math.min(own.storedThrough(), nextStored - 1);
    }
  }

  // A job attempt's own output: the segments its uploads stored, from its start through
  // storedThrough. Another attempt's upload, even a disconnected worker's late one, credits it
  // nothing.
  private record OwnOutput(
      UUID attemptId, int start, int storedThrough, Optional<ExecutionTargetId> uploadedFrom) {

    private static OwnOutput atStart(TranscodeHandle handle) {
      var start = handle.startSequenceNumber();
      return new OwnOutput(handle.attemptId(), start, start - 1, Optional.empty());
    }

    private OwnOutput storedBy(MediaSegmentPublishedEvent published) {
      return new OwnOutput(
          attemptId,
          start,
          Math.max(storedThrough, published.segmentIndex()),
          Optional.of(published.executionTarget()));
    }
  }

  // The arrival names the request that started the seek. The target is the worker whose pauses the
  // seek holds, empty before the seek's first attempt runs and the earlier seek's worker until the
  // new one runs; then it is announced.
  private record PendingSeek(long arrival, Optional<ExecutionTargetId> target, boolean announced) {

    private PendingSeek announcedOn(ExecutionTargetId running) {
      return new PendingSeek(arrival, Optional.of(running), true);
    }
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
    var sessionId = starting.sessionId();
    var segmentIndex = SegmentNames.indexOf(starting.segmentName()).orElseThrow();
    // A video request, noted before its relocation, places the viewer until the next one. When a
    // newer request was noted first, an older request relocates, so every position since stays.
    var position = segmentIndex;
    if (newestRequestedSegments.getOrDefault(sessionId, segmentIndex) != segmentIndex) {
      position = Math.max(position, highestRequestedSegments.getOrDefault(sessionId, position));
    }

    highestRequestedSegments.put(sessionId, position);
    latestSeeks.put(sessionId, clock.instant());
    var key = new VariantKey(sessionId, starting.variantLabel());
    var earlierWorker = Optional.ofNullable(pendingSeeks.get(key)).flatMap(PendingSeek::target);
    pendingSeeks.put(key, new PendingSeek(starting.arrival(), earlierWorker, false));
  }

  /**
   * A segment request of the variant waits for its segment, so the variant's job attempt stops
   * yielding at once.
   */
  void segmentRequestWaits(@NonNull StreamSession session, @NonNull String variantLabel) {
    withPauseLock(() -> stopYielding(session, variantLabel));
  }

  private void stopYielding(StreamSession session, String variantLabel) {
    reconsiderHoldBacks(session.getSessionId());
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
  void mediaSegmentRequested(@NonNull UUID sessionId, int segmentIndex) {
    withPauseLock(() -> moveViewer(sessionId, segmentIndex));
  }

  private void moveViewer(UUID sessionId, int segmentIndex) {
    highestRequestedSegments.merge(sessionId, segmentIndex, Math::max);
    newestRequestedSegments.put(sessionId, segmentIndex);
    var attempts =
        runtimeRegistry.findById(sessionId).stream()
            .flatMap(session -> session.getVariantHandles().values().stream())
            .map(TranscodeHandle::attemptId)
            .collect(Collectors.toSet());
    yielding.entrySet().stream()
        .filter(entry -> entry.getValue().stream().anyMatch(attempts::contains))
        .map(Map.Entry::getKey)
        .toList()
        .forEach(this::sendYields);
    reconsiderHoldBacks(sessionId);
  }

  /**
   * The request ended, with its segment, without it or with a failure, which ends the seek that it
   * started. An audio rendition's request can have moved to another variant since.
   */
  void segmentRequestEnded(@NonNull SegmentRequest ended) {
    withPauseLock(() -> endSeeks((_, seek) -> seek.arrival() == ended.arrival()));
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
    reconsiderHoldBacks(session.getSessionId());
    var key = new VariantKey(session.getSessionId(), variantLabel);
    var pending = pendingSeeks.get(key);
    // A later change of the variant follows with the worker that it learned.
    var current = session.getVariantHandle(variantLabel).map(TranscodeHandle::attemptId);
    if (pending == null || !running.attemptId().equals(current)) {
      return;
    }

    var target = running.target();
    if (target.isEmpty()) {
      endSeekWithoutJobAttempt(session, key, pending);
      return;
    }

    if (pending.announced() && target.equals(pending.target())) {
      return;
    }

    pendingSeeks.put(key, pending.announcedOn(target.get()));
    pending.target().filter(earlier -> !earlier.equals(target.get())).ifPresent(this::sendYields);
    var named = yieldingAttempts(target.get());
    if (!named.isEmpty() || yielding.containsKey(target.get())) {
      send(target.get(), named);
    }
  }

  // A seek whose job attempt failed to start keeps waiting for a recovery replacement while the
  // variant's handle stays active; a stopped, exhausted or suspended variant ends it.
  private void endSeekWithoutJobAttempt(
      StreamSession session, VariantKey key, PendingSeek pending) {
    var active = isActive(session, key.variantLabel());
    if (active && !pending.announced()) {
      return;
    }

    pendingSeeks.remove(key);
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

    return transcodeExecutor.runningExecutionTarget(session.getRegistration(), variantLabel);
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
    noteOutput(new VariantKey(session.getSessionId(), variantLabel)).start(handle);
  }

  private VariantOutput noteOutput(VariantKey key) {
    return outputs.computeIfAbsent(key, _ -> new VariantOutput());
  }

  /** A job attempt's upload stored the media segment, which counts as that job attempt's output. */
  void mediaSegmentPublished(@NonNull MediaSegmentPublishedEvent published) {
    withPauseLock(() -> noteStored(published));
  }

  private void noteStored(MediaSegmentPublishedEvent published) {
    // An upload can end after its stream session, which may have started again since. A stream
    // session leaves the registry before it is forgotten here.
    if (!isRegistered(published.registration())) {
      return;
    }

    var sessionId = published.streamSessionId();
    noteOutput(new VariantKey(sessionId, published.variantLabel())).store(published);
    reconsiderHoldBacks(sessionId);
  }

  private boolean isRegistered(StreamSessionRegistration registration) {
    return runtimeRegistry
        .findById(registration.streamSessionId())
        .filter(session -> session.getRegistration().equals(registration))
        .isPresent();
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
  private void reconsiderHoldBacks(UUID sessionId) {
    var session =
        runtimeRegistry
            .findById(sessionId)
            .filter(found -> found.getDelivery() == StreamDelivery.HLS);
    if (session.isEmpty()) {
      holdBack.forget(sessionId);
      return;
    }

    holdBack.reconsider(sessionId, leadsOf(session.get()));
  }

  private List<HoldBack.AttemptLead> leadsOf(StreamSession session) {
    var viewerSegment = viewerSegment(session);
    if (viewerSegment.isEmpty()) {
      return List.of();
    }

    var sessionId = session.getSessionId();
    return session.getVariantHandles().entrySet().stream()
        .filter(entry -> !heldRequests.holdsRequestsOn(sessionId, entry.getKey()))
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
  void forgetSession(@NonNull UUID sessionId) {
    withPauseLock(() -> forget(sessionId));
  }

  private void forget(UUID sessionId) {
    holdBack.forget(sessionId);
    highestRequestedSegments.remove(sessionId);
    newestRequestedSegments.remove(sessionId);
    outputs.keySet().removeIf(key -> key.sessionId().equals(sessionId));
    latestSeeks.remove(sessionId);
    endSeeks((key, _) -> key.sessionId().equals(sessionId));
  }

  // Guarded by this monitor.
  private void endSeeks(BiPredicate<VariantKey, PendingSeek> ends) {
    var ended =
        pendingSeeks.entrySet().stream()
            .filter(entry -> ends.test(entry.getKey(), entry.getValue()))
            .toList();
    ended.forEach(entry -> pendingSeeks.remove(entry.getKey()));
    ended.stream()
        .flatMap(entry -> entry.getValue().target().stream())
        .distinct()
        .forEach(this::sendYields);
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
        () -> transcodeExecutor.yieldToSeek(target, named, properties.seekPriorityHoldLimit()));
    yieldedAttempts.increment((double) newlyNamed);
    log.debug(
        "Sent a yield to seek to {} naming {} job attempts, {} newly",
        target,
        named.size(),
        newlyNamed);
  }

  // Guarded by this monitor.
  private Set<UUID> yieldingAttempts(ExecutionTargetId target) {
    var waitedOn =
        pendingSeeks.entrySet().stream()
            .filter(entry -> entry.getValue().target().filter(target::equals).isPresent())
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    if (waitedOn.isEmpty()) {
      return Set.of();
    }

    var named = new HashSet<UUID>();
    for (var session : runtimeRegistry.findAll()) {
      attemptsAhead(session, target, waitedOn).forEach(named::add);
    }

    return Set.copyOf(named);
  }

  private Stream<UUID> attemptsAhead(
      StreamSession session, ExecutionTargetId target, Set<VariantKey> waitedOn) {
    if (session.getDelivery() != StreamDelivery.HLS) {
      return Stream.empty();
    }

    var viewerSegment = viewerSegment(session);
    if (viewerSegment.isEmpty()) {
      return Stream.empty();
    }

    var sessionId = session.getSessionId();
    return session.getVariantHandles().entrySet().stream()
        .filter(entry -> !waitedOn.contains(new VariantKey(sessionId, entry.getKey())))
        .filter(entry -> !heldRequests.holdsRequestsOn(sessionId, entry.getKey()))
        .filter(entry ->
            uploadTarget(session, entry.getKey(), entry.getValue())
                .filter(target::equals)
                .isPresent())
        .filter(entry ->
            leadsItsViewer(session, entry.getKey(), entry.getValue(), viewerSegment.getAsInt()))
        .map(entry -> entry.getValue().attemptId());
  }

  // The worker comes from the job attempt's own uploads rather than from the executor, so that no
  // request waits for a worker connection that is busy publishing a segment. A job attempt that has
  // uploaded nothing has no own lead to name it for.
  private Optional<ExecutionTargetId> uploadTarget(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return ownOutput(session, variantLabel, handle).flatMap(OwnOutput::uploadedFrom);
  }

  private Optional<OwnOutput> ownOutput(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return outputOf(session, variantLabel).flatMap(output -> output.of(handle));
  }

  // Guarded by this monitor.
  private Optional<VariantOutput> outputOf(StreamSession session, String variantLabel) {
    return Optional.ofNullable(outputs.get(new VariantKey(session.getSessionId(), variantLabel)));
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
    var ownOutput = ownOutputOf(session, variantLabel, handle);
    var stored = Duration.ZERO;
    var next = viewerSegment + 1;
    while (timeline.advertises(next) && ownOutput.test(next)) {
      stored = stored.plus(timeline.mediaSegmentDuration(next));
      next++;
    }

    if (handle.startSequenceNumber() >= next || isStored(session, variantLabel, next)) {
      return Optional.empty();
    }

    return Optional.of(new OwnLead(stored, next));
  }

  private record OwnLead(Duration stored, int nextIndex) {}

  // Stored media that the job attempt's own uploads published. Media that it found stored, or that
  // another job attempt's upload stored, counts once its own upload publishes that segment again.
  private IntPredicate ownOutputOf(
      StreamSession session, String variantLabel, TranscodeHandle handle) {
    return outputOf(session, variantLabel)
        .flatMap(output -> output.of(handle).map(output::ownThrough))
        .<IntPredicate>map(
            ownThrough -> index -> index <= ownThrough && isStored(session, variantLabel, index))
        .orElse(_ -> false);
  }

  // Guarded by this monitor. Uploads tell it what the segment store holds, because a disk that
  // answers slowly for one stream session must not hold up the others here.
  private boolean isStored(StreamSession session, String variantLabel, int index) {
    return outputOf(session, variantLabel).filter(output -> output.contains(index)).isPresent();
  }

  // The farther of the reported position and the highest requested segment: a seek within stored
  // media relocates nothing, so the player's requests can run ahead of its last report.
  private OptionalInt viewerSegment(StreamSession session) {
    var requested = Optional.ofNullable(highestRequestedSegments.get(session.getSessionId()));
    var reported =
        reportedPosition(session)
            .map(MediaSegmentTimelines.of(session, properties)::mediaSegmentIndexAt);
    return Stream.of(reported, requested)
        .flatMap(Optional::stream)
        .mapToInt(Integer::intValue)
        .max();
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

    var latestSeek = latestSeeks.get(session.getSessionId());
    if (latestSeek != null && !report.reportedAt().isAfter(latestSeek)) {
      return false;
    }

    return !report.reportedAt().plus(FRESH_REPORT).isBefore(clock.instant());
  }
}
