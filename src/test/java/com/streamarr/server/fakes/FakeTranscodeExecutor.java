package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.EncoderInventory;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.ViewerStatus;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.TargetedStart;
import com.streamarr.server.services.streaming.VariantRequirements;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class FakeTranscodeExecutor implements ConnectedWorkers, JobAttemptControl {

  private static final long OBSERVATION_TIMEOUT_SECONDS = 5;
  private static final UUID CONNECTED_WORKER_ID = UUID.randomUUID();

  private record ProcessKey(UUID sessionId, String variantLabel) {}

  // As a worker session does, the executor tells the starts of one stream session apart. A restart
  // can run beside the start that the server still cleans up.
  private record RunningVariant(StreamSessionRegistration registration, String variantLabel) {

    private boolean belongsTo(UUID sessionId) {
      return registration.streamSessionId().equals(sessionId);
    }
  }

  // The default variant, or the ladder, whose variants run one decision.
  private record FailedPart(StreamSessionRegistration registration, boolean defaultVariant) {
    private static FailedPart of(StreamSessionRegistration registration, String variantLabel) {
      return new FailedPart(registration, StreamSession.defaultVariant().equals(variantLabel));
    }
  }

  private record RefusedStart(StreamSessionRegistration registration, ExecutionTargetId target) {}

  private final Map<RunningVariant, UUID> running = new ConcurrentHashMap<>();
  private final Map<RunningVariant, ExecutionTargetId> runningTargets = new ConcurrentHashMap<>();
  // The running job attempts that copy the video, which take no job slot.
  private final Set<RunningVariant> runningCopies = ConcurrentHashMap.newKeySet();
  private final Set<ProcessKey> started = ConcurrentHashMap.newKeySet();
  private final Map<UUID, Integer> stopCounts = new ConcurrentHashMap<>();
  private final Map<FailedPart, TranscodeFailure> terminalFailures = new ConcurrentHashMap<>();
  private final Set<RunningVariant> hardwareEncoderFailures = ConcurrentHashMap.newKeySet();
  private final Set<UUID> failingOnStop = ConcurrentHashMap.newKeySet();
  private final List<TranscodeRequest> startedRequests =
      Collections.synchronizedList(new ArrayList<>());
  private final List<ExecutionTargetId> startedTargets =
      Collections.synchronizedList(new ArrayList<>());
  private final List<String> stoppedVariants = Collections.synchronizedList(new ArrayList<>());
  private final Map<UUID, List<ViewerStatus>> viewerStatuses = new ConcurrentHashMap<>();
  private final Set<ExecutionTargetId> refusingTargets = ConcurrentHashMap.newKeySet();
  private final Set<ExecutionTargetId> failingNextSends = ConcurrentHashMap.newKeySet();
  private Set<ExecutionTargetId> executionTargets =
      new LinkedHashSet<>(Set.of(ExecutionTargetId.LOCAL));
  private final Map<ExecutionTargetId, Set<String>> encodableVideoCodecFamiliesByTarget =
      new ConcurrentHashMap<>();
  private final Map<ExecutionTargetId, Map<String, WorkerVerifiedEncoder>> encodersByTarget =
      new ConcurrentHashMap<>();
  private final Map<ExecutionTargetId, Map<String, WorkerVerifiedEncoder>>
      softwareEncodersByTarget = new ConcurrentHashMap<>();
  private final AtomicLong livenessChecks = new AtomicLong();
  private final AtomicLong jobSlotRefusals = new AtomicLong();
  private final Map<ProcessKey, AtomicLong> livenessChecksByVariant = new ConcurrentHashMap<>();
  private final Set<UUID> failingOnStopVariant = ConcurrentHashMap.newKeySet();
  private final Set<ProcessKey> endingAfterNextLivenessCheck = ConcurrentHashMap.newKeySet();
  private final SimpleMeterRegistry heldRequestsMetrics = new SimpleMeterRegistry();
  private final HeldSegmentRequests heldRequests = new HeldSegmentRequests(heldRequestsMetrics);
  private volatile Consumer<TranscodeRequest> afterEachStart = _ -> {};
  private final Object observationMonitor = new Object();
  private int availableSlots = ConnectedWorkers.UNBOUNDED_SLOTS;
  private volatile int jobSlots = ConnectedWorkers.UNBOUNDED_SLOTS;
  private final Map<ExecutionTargetId, Integer> jobSlotsByTarget = new ConcurrentHashMap<>();
  private final Map<ExecutionTargetId, Integer> copiesByTarget = new ConcurrentHashMap<>();
  private final Set<ExecutionTargetId> targetsWithoutAudioRenditions =
      ConcurrentHashMap.newKeySet();
  private final Map<ExecutionTargetId, Integer> encodesByTarget = new ConcurrentHashMap<>();
  private final Map<UUID, RefusedStart> startsRefusedAsFull = new ConcurrentHashMap<>();
  private final Map<String, Integer> encodeSlotsByVideoCodecFamily =
      new ConcurrentHashMap<>(unboundedEncodeSlots(Set.of("h264", "hevc", "av1")));
  private Set<String> hardwareEncodableVideoCodecFamilies = Set.of();
  private boolean healthy = true;
  private final Set<ExecutionTargetId> targetsAskedForRoom = ConcurrentHashMap.newKeySet();
  private final Set<ExecutionTargetId> targetsThatMakeRoom = ConcurrentHashMap.newKeySet();
  private final AtomicReference<Runnable> beforeNextTerminalFailureRead = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextDecisionEncoderRead = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextDecisionEncoderRead = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextSlotCount = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextStart = new AtomicReference<>();
  private final AtomicReference<Runnable> beforeNextTargetedStart = new AtomicReference<>();
  private final AtomicReference<Runnable> duringNextStreamSessionEnd = new AtomicReference<>();
  private final AtomicReference<Runnable> afterNextVariantStop = new AtomicReference<>();
  private final AtomicReference<RuntimeException> nextViewerStatusFailure = new AtomicReference<>();
  private final AtomicReference<WorkerChange> workerChangeAroundNextVerifiedFamiliesRead =
      new AtomicReference<>();
  private volatile List<WorkerVerifiedCodecFamilies> listedWorkers;
  private volatile List<WorkerVideoCopySupport> videoCopySupport = List.of();
  private volatile boolean deliversAudioRenditions;
  private volatile boolean failUntargetedStarts;

  @Override
  public TranscodeHandle start(TranscodeRequest request) {
    Optional.ofNullable(beforeNextStart.getAndSet(null)).ifPresent(Runnable::run);
    if (failUntargetedStarts) {
      throw new TranscodeException("No connected transcode worker can run this variant");
    }

    var accepting = acceptingTarget(request);
    if (request.pinnedEncoder().isPresent() && accepting.isEmpty()) {
      throw new TranscodeException("No connected transcode worker runs the pinned encoder");
    }

    if (request.transcodeDecision().softwareEncoder() && accepting.isEmpty()) {
      throw new TranscodeException("No connected transcode worker runs this software encode");
    }

    // A start that no target advertises an encoder for runs on an eligible target.
    var runningTarget = accepting.or(() -> firstWithFreeJobSlot(candidateTargets(request)));
    return switch (doStart(request, runningTarget)) {
      case TargetedStart.Accepted(var accepted) -> accepted;
      case TargetedStart.Refused(var reason) -> throw untargetedRefusal(reason);
    };
  }

  @Override
  public void sendViewerStatus(UUID jobAttemptId, ViewerStatusSource source) {
    Optional.ofNullable(nextViewerStatusFailure.getAndSet(null))
        .ifPresent(failure -> {
          throw failure;
        });
    if (running.containsValue(jobAttemptId)) {
      tellViewerStatus(jobAttemptId, source);
    }
  }

  private void tellViewerStatus(UUID jobAttemptId, ViewerStatusSource source) {
    viewerStatuses.compute(
        jobAttemptId,
        (_, told) ->
            Stream.concat(
                    Stream.ofNullable(told).flatMap(List::stream),
                    source.takeUpdateFor(jobAttemptId).stream())
                .toList());
  }

  /** What the workers know of the job attempt's viewer. A job attempt's start tells it first. */
  public ViewerStatus viewerStatus(UUID jobAttemptId) {
    return viewerStatuses(jobAttemptId).getLast();
  }

  /** Every viewer status that the job attempt's worker got, oldest first. */
  public List<ViewerStatus> viewerStatuses(UUID jobAttemptId) {
    return viewerStatuses.getOrDefault(jobAttemptId, List.of());
  }

  /** Fails the next viewer status once, before any worker gets it. */
  public void failNextViewerStatus(RuntimeException failure) {
    nextViewerStatusFailure.set(failure);
  }

  // The first target, in failover order, that runs the pinned encoder or advertises an encoder the
  // request can run on.
  private Optional<ExecutionTargetId> acceptingTarget(TranscodeRequest request) {
    var pinned = request.pinnedEncoder().isPresent();
    return firstWithFreeJobSlot(
        candidateTargets(request).stream()
            .filter(target ->
                pinned || advertisedEncoder(target, request.transcodeDecision()).isPresent())
            .toList());
  }

  // Prefers a target with a free job slot. When every target is full, the first refuses the start.
  private Optional<ExecutionTargetId> firstWithFreeJobSlot(Collection<ExecutionTargetId> targets) {
    return targets.stream()
        .filter(target -> freeJobSlotsOn(target) > 0)
        .findFirst()
        .or(() -> targets.stream().findFirst());
  }

  private Set<ExecutionTargetId> candidateTargets(TranscodeRequest request) {
    return executionTargets(
        new VariantRequirements(request.transcodeDecision(), request.pinnedEncoder()));
  }

  private static TranscodeException untargetedRefusal(StartRefusal reason) {
    if (reason == StartRefusal.NO_FREE_JOB_SLOT) {
      return new NoFreeJobSlotException();
    }

    return new TranscodeException("No connected transcode worker can encode this variant");
  }

  @Override
  public TargetedStart start(TranscodeRequest request, ExecutionTargetId target) {
    Optional.ofNullable(beforeNextTargetedStart.getAndSet(null)).ifPresent(Runnable::run);
    if (refusingTargets.contains(target)
        || !canRun(target, request.transcodeDecision())
        || !request.pinnedEncoder().map(pinned -> advertises(target, pinned)).orElse(true)) {
      return new TargetedStart.Refused(StartRefusal.INCOMPATIBLE);
    }

    if (hasFreeJobSlotFor(request, target) && failingNextSends.remove(target)) {
      signalObservation();
      return new TargetedStart.Refused(StartRefusal.SEND_FAILED);
    }

    var start = doStart(request, Optional.of(target));
    // A recorded start names a job that already runs, so a test that awaits it can end the job.
    if (request.attemptId().equals(running.get(variantOf(request)))) {
      startedTargets.add(target);
    }

    signalObservation();
    return start;
  }

  private Optional<WorkerVerifiedEncoder> advertisedEncoder(
      ExecutionTargetId target, TranscodeDecision decision) {
    if (!encodesVideo(decision)) {
      return Optional.empty();
    }

    var encoders = decision.softwareEncoder() ? softwareEncodersByTarget : encodersByTarget;
    return Optional.ofNullable(
        encoders.getOrDefault(target, Map.of()).get(decision.videoCodecFamily()));
  }

  private TargetedStart doStart(
      TranscodeRequest request, Optional<ExecutionTargetId> runningTarget) {
    if (encodesVideo(request.transcodeDecision()) && !tryTakeEncodeSlot(request)) {
      return new TargetedStart.Refused(StartRefusal.INCOMPATIBLE);
    }

    if (reachedItsMaximumFor(request, runningTarget) && !makesRoomFor(request, runningTarget)) {
      return new TargetedStart.Accepted(refuseAsFull(request, runningTarget.orElseThrow()));
    }

    if (!tryTakeJobSlot(runningTarget, request)) {
      jobSlotRefusals.incrementAndGet();
      signalObservation();
      return new TargetedStart.Refused(StartRefusal.NO_FREE_JOB_SLOT);
    }

    started.add(new ProcessKey(request.registration().streamSessionId(), request.variantLabel()));
    tellViewerStatus(request.attemptId(), request.viewerStatusSource());
    startedRequests.add(request);
    afterEachStart.accept(request);
    var handle =
        new TranscodeHandle(
            1L, request.attemptId(), TranscodeStatus.ACTIVE, request.startSequenceNumber());
    signalObservation();
    return new TargetedStart.Accepted(handle);
  }

  private boolean reachedItsMaximumFor(
      TranscodeRequest request, Optional<ExecutionTargetId> target) {
    return encodesVideo(request.transcodeDecision())
        ? runsItsMaximumEncodes(target)
        : holdsNoMoreCopies(target);
  }

  // The worker accepts the job, then reports that it runs its maximum. The job attempt never runs,
  // and its end wakes the requests held on the variant.
  private TranscodeHandle refuseAsFull(TranscodeRequest request, ExecutionTargetId target) {
    startsRefusedAsFull.put(request.attemptId(), new RefusedStart(request.registration(), target));
    heldRequests.wakeVariant(request.registration(), request.variantLabel());
    signalObservation();
    return new TranscodeHandle(
        1L, request.attemptId(), TranscodeStatus.ACTIVE, request.startSequenceNumber());
  }

  private synchronized boolean runsItsMaximumEncodes(Optional<ExecutionTargetId> target) {
    var maximum = target.map(encodesByTarget::get);
    if (maximum.isEmpty()) {
      return false;
    }

    var encodes =
        runningTargets.entrySet().stream()
            .filter(entry -> !runningCopies.contains(entry.getKey()))
            .filter(entry -> entry.getValue().equals(target.get()))
            .count();
    return encodes >= maximum.get();
  }

  private synchronized boolean holdsNoMoreCopies(Optional<ExecutionTargetId> target) {
    var limit = target.map(copiesByTarget::get);
    if (limit.isEmpty()) {
      return false;
    }

    var copies =
        runningTargets.entrySet().stream()
            .filter(entry -> runningCopies.contains(entry.getKey()))
            .filter(entry -> entry.getValue().equals(target.get()))
            .count();
    return copies >= limit.get();
  }

  /**
   * The target's worker holds this many running copies. It accepts a copy beyond them, then reports
   * its full copy cap: the job attempt never runs, and {@link #takeStartRefusedAsFull} names the
   * target once. A target left unset holds any number of copies.
   */
  public void limitCopies(ExecutionTargetId target, int copies) {
    copiesByTarget.put(target, copies);
  }

  /**
   * The target's worker runs at most this many encodes, other server instances' encodes included.
   * It accepts an encode beyond them, then reports that it runs its maximum number of encodes: the
   * job attempt never runs, and {@link #takeStartRefusedAsFull} names the target once.
   */
  public void limitEncodes(ExecutionTargetId target, int encodes) {
    encodesByTarget.put(target, encodes);
  }

  @Override
  public Optional<ExecutionTargetId> takeStartRefusedAsFull(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return Optional.ofNullable(startsRefusedAsFull.get(jobAttemptId))
        .filter(refused -> refused.registration().equals(registration))
        .filter(refused -> startsRefusedAsFull.remove(jobAttemptId, refused))
        .map(RefusedStart::target);
  }

  @Override
  public Optional<ExecutionTargetId> takeStopToMakeRoom(
      StreamSessionRegistration registration, UUID jobAttemptId) {
    return Optional.empty();
  }

  /**
   * Untargeted (first-fit) starts fail as when no worker is connected; targeted starts still honor
   * per-target refusals independently.
   */
  public void failUntargetedStarts() {
    failUntargetedStarts = true;
  }

  @Override
  public void stop(StreamSessionRegistration registration) {
    var sessionId = registration.streamSessionId();
    if (failingOnStop.contains(sessionId)) {
      throw new TranscodeException("Simulated stop failure for session: " + sessionId);
    }
    endEach(variant -> variant.registration().equals(registration));
    stopCounts.merge(sessionId, 1, Integer::sum);
    signalObservation();
  }

  @Override
  public void stopAndForgetFailures(StreamSessionRegistration registration) {
    Optional.ofNullable(duringNextStreamSessionEnd.getAndSet(null)).ifPresent(Runnable::run);
    try {
      stop(registration);
    } finally {
      terminalFailures.keySet().removeIf(failed -> failed.registration().equals(registration));
      hardwareEncoderFailures.removeIf(failed -> failed.registration().equals(registration));
      startsRefusedAsFull.values().removeIf(refused -> refused.registration().equals(registration));
    }
  }

  /** Runs once while the server cleans up the next stream session that ended. */
  public void duringNextStreamSessionEnd(Runnable callback) {
    duringNextStreamSessionEnd.set(callback);
  }

  @Override
  public synchronized void stopVariant(
      StreamSessionRegistration registration, String variantLabel, UUID attemptId) {
    var sessionId = registration.streamSessionId();
    var variant = new RunningVariant(registration, variantLabel);
    if (!attemptId.equals(running.get(variant))) {
      return;
    }

    if (failingOnStopVariant.contains(sessionId)) {
      throw new IllegalStateException("Simulated variant stop failure for session: " + sessionId);
    }

    end(variant);
    stoppedVariants.add(sessionId + "/" + variantLabel);
    Optional.ofNullable(afterNextVariantStop.getAndSet(null)).ifPresent(Runnable::run);
  }

  /** Runs once when the next variant's job attempt stopped and left its job slot. */
  public void afterNextVariantStop(Runnable callback) {
    afterNextVariantStop.set(callback);
  }

  /**
   * The requests held until this executor's job attempts store their segments. Like the worker
   * session server, the executor wakes a variant's held requests when one of its job attempts ends.
   */
  public HeldSegmentRequests heldSegmentRequests() {
    return heldRequests;
  }

  /** Runs once before the next targeted start, as a report that a worker sends just before it. */
  public void beforeNextTargetedStart(Runnable action) {
    beforeNextTargetedStart.set(action);
  }

  /** Runs after each job attempt starts, as a worker's first output follows its start. */
  public void afterEachStart(Consumer<TranscodeRequest> action) {
    afterEachStart = action;
  }

  /**
   * The requests that hold a wake that has not fired yet, as the held-requests gauge counts them.
   */
  public int heldRequestCount() {
    return (int)
        heldRequestsMetrics.get("streamarr.streaming.held_segment_requests").gauge().value();
  }

  private void endEach(Predicate<RunningVariant> ending) {
    running.keySet().stream().filter(ending).toList().forEach(this::end);
  }

  private void endAll(UUID sessionId) {
    endEach(variant -> variant.belongsTo(sessionId));
  }

  private void endAll(UUID sessionId, String variantLabel) {
    endEach(variant -> variant.belongsTo(sessionId) && variant.variantLabel().equals(variantLabel));
  }

  private synchronized void end(RunningVariant variant) {
    runningTargets.remove(variant);
    runningCopies.remove(variant);
    if (running.remove(variant) != null) {
      heldRequests.wakeVariant(variant.registration(), variant.variantLabel());
    }
  }

  private static RunningVariant variantOf(TranscodeRequest request) {
    return new RunningVariant(request.registration(), request.variantLabel());
  }

  public List<String> getStoppedVariants() {
    return List.copyOf(stoppedVariants);
  }

  public void failOnStop(UUID sessionId) {
    failingOnStop.add(sessionId);
  }

  /** Every later stop of one of the session's variants throws, as a server that shuts down does. */
  public void failOnStopVariant(UUID sessionId) {
    failingOnStopVariant.add(sessionId);
  }

  @Override
  public boolean isRunning(StreamSessionRegistration registration, String variantLabel) {
    var key = new ProcessKey(registration.streamSessionId(), variantLabel);
    livenessChecks.incrementAndGet();
    livenessChecksByVariant.computeIfAbsent(key, _ -> new AtomicLong()).incrementAndGet();
    var variant = new RunningVariant(registration, variantLabel);
    var result = running.containsKey(variant);
    if (endingAfterNextLivenessCheck.remove(key)) {
      end(variant);
    }

    signalObservation();
    return result;
  }

  @Override
  public boolean isRunningWithoutKnownFailure(
      StreamSessionRegistration registration, String variantLabel) {
    return isRunning(registration, variantLabel)
        && terminalFailure(registration, variantLabel).isEmpty()
        && !hasHardwareEncoderFailed(registration, variantLabel);
  }

  /**
   * The variant's job attempt ends right after the next look at its liveness, which still finds it
   * running, as a job attempt that reaches the end of its file between two looks does.
   */
  public void endAfterNextLivenessCheck(UUID sessionId, String variantLabel) {
    endingAfterNextLivenessCheck.add(new ProcessKey(sessionId, variantLabel));
  }

  /** The job attempt that a worker runs, which the stream session can learn of only later. */
  public Optional<UUID> runningJobAttempt(
      StreamSessionRegistration registration, String variantLabel) {
    return Optional.ofNullable(running.get(new RunningVariant(registration, variantLabel)));
  }

  @Override
  public Optional<ExecutionTargetId> runningExecutionTarget(
      StreamSessionRegistration registration, String variantLabel) {
    return Optional.ofNullable(runningTargets.get(new RunningVariant(registration, variantLabel)));
  }

  /** Each job attempt counts as started as soon as it runs. */
  @Override
  public boolean hasStarted(UUID jobAttemptId) {
    return running.containsValue(jobAttemptId);
  }

  @Override
  public boolean choosesPausesAndMakesRoom(ExecutionTargetId target) {
    return targetsAskedForRoom.contains(target);
  }

  /**
   * Per-variant liveness checks observed so far. The delivery coordinator calls this once in each
   * pass that looks for a segment and finds none (after {@code syncProgress}), so awaiting an
   * increment is a deterministic signal that a held request has looked at its variant.
   */
  public long livenessChecks() {
    return livenessChecks.get();
  }

  public void awaitLivenessCheckCount(long count) {
    awaitObservation(() -> livenessChecks.get() >= count, "liveness check count " + count);
  }

  /**
   * The liveness checks of one variant observed so far. A request checks the liveness of other
   * variants while it applies the on-demand rules, so only a check of its own variant shows that it
   * has looked for its segment.
   */
  public long livenessChecks(UUID sessionId, String variantLabel) {
    var checks = livenessChecksByVariant.get(new ProcessKey(sessionId, variantLabel));
    if (checks == null) {
      return 0;
    }

    return checks.get();
  }

  public void awaitLivenessCheckCount(UUID sessionId, String variantLabel, long count) {
    awaitObservation(
        () -> livenessChecks(sessionId, variantLabel) >= count,
        "liveness check count " + count + " of variant " + variantLabel);
  }

  /** The starts refused so far because every job slot was taken. */
  public long jobSlotRefusals() {
    return jobSlotRefusals.get();
  }

  public void awaitStartedRequestCount(int count) {
    awaitObservation(() -> startedRequests.size() >= count, "started request count " + count);
  }

  /** The stops of one stream session so far: its end stops it after it leaves the registry. */
  public int stopCount(UUID sessionId) {
    return stopCounts.getOrDefault(sessionId, 0);
  }

  public void awaitStopCount(UUID sessionId, int count) {
    awaitObservation(
        () -> stopCount(sessionId) >= count, "stop count " + count + " of " + sessionId);
  }

  public void awaitStartedTargetCount(int count) {
    awaitObservation(() -> startedTargets.size() >= count, "started target count " + count);
  }

  public void awaitStartedTarget(ExecutionTargetId target) {
    awaitObservation(() -> startedTargets.contains(target), "started target " + target.value());
  }

  private void signalObservation() {
    synchronized (observationMonitor) {
      observationMonitor.notifyAll();
    }
  }

  private void awaitObservation(BooleanSupplier observed, String description) {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(OBSERVATION_TIMEOUT_SECONDS);
    synchronized (observationMonitor) {
      while (!observed.getAsBoolean()) {
        var remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new AssertionError("Timed out waiting for " + description);
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(observationMonitor, remaining);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("Interrupted while waiting for " + description, e);
        }
      }
    }
  }

  @Override
  public Optional<TranscodeFailure> terminalFailure(
      StreamSessionRegistration registration, String variantLabel) {
    Optional.ofNullable(beforeNextTerminalFailureRead.getAndSet(null)).ifPresent(Runnable::run);
    return Optional.ofNullable(terminalFailures.get(FailedPart.of(registration, variantLabel)));
  }

  /** Runs once just before recovery next reads a terminal failure, as a worker's report would. */
  public void beforeNextTerminalFailureRead(Runnable callback) {
    beforeNextTerminalFailureRead.set(callback);
  }

  /** Fails every variant of the stream session. */
  public void failTerminally(StreamSessionRegistration registration, TranscodeFailure failure) {
    terminalFailures.put(new FailedPart(registration, true), failure);
    terminalFailures.put(new FailedPart(registration, false), failure);
    endEach(variant -> variant.registration().equals(registration));
  }

  /** Fails one variant's job attempt, as every attempt of its copy or of its ladder would fail. */
  public void failTerminally(
      StreamSessionRegistration registration, String variantLabel, TranscodeFailure failure) {
    terminalFailures.put(FailedPart.of(registration, variantLabel), failure);
    end(new RunningVariant(registration, variantLabel));
  }

  @Override
  public boolean hasHardwareEncoderFailed(
      StreamSessionRegistration registration, String variantLabel) {
    return hardwareEncoderFailures.contains(new RunningVariant(registration, variantLabel));
  }

  /** Ends the variant's job attempt as a worker whose hardware encoder failed does. */
  public void failHardwareEncoder(StreamSessionRegistration registration, String variantLabel) {
    var failed = new RunningVariant(registration, variantLabel);
    hardwareEncoderFailures.add(failed);
    endEach(failed::equals);
  }

  @Override
  public boolean isHealthy() {
    return healthy;
  }

  public void setHealthy(boolean healthy) {
    this.healthy = healthy;
  }

  @Override
  public int availableSlots() {
    return Math.min(Math.min(availableSlots, freeJobSlots()), freeJobSlotsOn(executionTargets));
  }

  @Override
  public int availableSlots(VariantRequirements requirements) {
    Optional.ofNullable(beforeNextSlotCount.getAndSet(null)).ifPresent(Runnable::run);
    var decision = requirements.decision();
    var pin = requirements.pinnedEncoder();
    var targets = executionTargets(requirements);
    if (pin.isEmpty() && !encodesVideo(decision)) {
      return targets.isEmpty() ? 0 : UNBOUNDED_SLOTS;
    }

    if (pin.isEmpty() && decision.softwareEncoder() && targets.isEmpty()) {
      return 0;
    }

    var slots = Math.min(availableSlots(), freeJobSlotsOn(targets));
    var family =
        pin.map(encoder -> encoder.backend().codecFamily()).orElse(decision.videoCodecFamily());
    return Math.min(slots, encodeSlots(family));
  }

  private int encodeSlots(String videoCodecFamily) {
    return encodeSlotsByVideoCodecFamily.getOrDefault(videoCodecFamily, 0);
  }

  public void setAvailableSlots(int availableSlots) {
    this.availableSlots = availableSlots;
  }

  /**
   * The workers have this many job slots in all. Each running job attempt that encodes the video
   * takes one, and an encode's start finds no worker when every slot is taken. A copy takes none.
   * Ending a job attempt frees its slot.
   */
  public void limitJobSlots(int jobSlots) {
    this.jobSlots = jobSlots;
  }

  /**
   * The target has this many job slots. Each job attempt that encodes the video on it takes one,
   * and an encode's start on it is refused when every slot is taken. A copy takes none. A target
   * left unset has unbounded job slots.
   */
  public void limitJobSlots(ExecutionTargetId target, int jobSlots) {
    jobSlotsByTarget.put(target, jobSlots);
  }

  private synchronized int freeJobSlots() {
    if (jobSlots == UNBOUNDED_SLOTS) {
      return UNBOUNDED_SLOTS;
    }

    var taken = running.keySet().stream().filter(key -> !runningCopies.contains(key)).count();
    return (int) Math.max(0, jobSlots - taken);
  }

  private synchronized int freeJobSlotsOn(ExecutionTargetId target) {
    var limit = jobSlotsByTarget.get(target);
    if (limit == null) {
      return UNBOUNDED_SLOTS;
    }

    var taken =
        runningTargets.entrySet().stream()
            .filter(entry -> !runningCopies.contains(entry.getKey()))
            .filter(entry -> entry.getValue().equals(target))
            .count();
    return (int) Math.max(0, limit - taken);
  }

  private synchronized int freeJobSlotsOn(Collection<ExecutionTargetId> targets) {
    if (jobSlotsByTarget.isEmpty()) {
      return UNBOUNDED_SLOTS;
    }

    var free = targets.stream().mapToLong(this::freeJobSlotsOn).sum();
    return (int) Math.min(UNBOUNDED_SLOTS, free);
  }

  private synchronized boolean hasFreeJobSlotFor(
      TranscodeRequest request, ExecutionTargetId target) {
    return !encodesVideo(request.transcodeDecision())
        || (freeJobSlots() > 0 && freeJobSlotsOn(target) > 0);
  }

  // A copy takes no job slot, so it starts whatever the encodes hold.
  private synchronized boolean tryTakeJobSlot(
      Optional<ExecutionTargetId> runningTarget, TranscodeRequest request) {
    var copiesVideo = !encodesVideo(request.transcodeDecision());
    if (!copiesVideo && isFull(runningTarget) && !makesRoomFor(request, runningTarget)) {
      return false;
    }

    var variant = variantOf(request);
    if (copiesVideo) {
      runningCopies.add(variant);
    } else {
      runningCopies.remove(variant);
    }

    running.put(variant, request.attemptId());
    runningTarget.ifPresentOrElse(
        target -> runningTargets.put(variant, target), () -> runningTargets.remove(variant));
    return true;
  }

  private boolean isFull(Optional<ExecutionTargetId> target) {
    return freeJobSlots() <= 0 || target.filter(full -> freeJobSlotsOn(full) <= 0).isPresent();
  }

  private boolean makesRoomFor(TranscodeRequest request, Optional<ExecutionTargetId> target) {
    return request.preemptionPolicy() == PreemptionPolicy.LEFT_VARIANT
        && target.filter(targetsThatMakeRoom::contains).isPresent();
  }

  @Override
  public Set<ExecutionTargetId> executionTargets(VariantRequirements requirements) {
    return executionTargets.stream()
        .filter(
            target -> requirements.pinnedEncoder().map(pin -> advertises(target, pin)).orElse(true))
        .filter(target -> canRun(target, requirements.decision()))
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  // As a worker does, the target runs the pinned backend with the same keyframe verification,
  // whatever encode features its encoder lists. A target that lists none runs the implicit one.
  private boolean advertises(ExecutionTargetId target, WorkerVerifiedEncoder pinnedEncoder) {
    var family = pinnedEncoder.backend().codecFamily();
    var listed = encodersByTarget.getOrDefault(target, Map.of()).get(family);
    var counted = listed == null ? encoderForFamily(family) : listed;
    return Stream.of(counted, softwareEncodersByTarget.getOrDefault(target, Map.of()).get(family))
        .filter(Objects::nonNull)
        .filter(encoder -> encoder.backend().equals(pinnedEncoder.backend()))
        .anyMatch(encoder -> encoder.keyframeVerified() == pinnedEncoder.keyframeVerified());
  }

  /**
   * The target advertises these worker-verified encoders, one for each codec family, and refuses an
   * encode of any other family. Starts on the target report its encoder for the codec family.
   */
  public void setTargetEncoders(ExecutionTargetId target, List<WorkerVerifiedEncoder> encoders) {
    encodersByTarget.put(
        target,
        encoders.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    encoder -> encoder.backend().codecFamily(), Function.identity())));
    setTargetEncodableVideoCodecFamilies(
        target,
        encoders.stream()
            .map(encoder -> encoder.backend().codecFamily())
            .collect(Collectors.toUnmodifiableSet()));
  }

  /**
   * The target runs these software encoders, one for each codec family, for a software encode after
   * a hardware encoder failure (ADR 0044).
   */
  public void setTargetSoftwareEncoders(
      ExecutionTargetId target, List<WorkerVerifiedEncoder> encoders) {
    softwareEncodersByTarget.put(
        target,
        encoders.stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    encoder -> encoder.backend().codecFamily(), Function.identity())));
  }

  public void setExecutionTargets(List<ExecutionTargetId> targets) {
    executionTargets = new LinkedHashSet<>(targets);
  }

  /** The target refuses an encode of any other family. A target left unset encodes every one. */
  public void setTargetEncodableVideoCodecFamilies(ExecutionTargetId target, Set<String> families) {
    encodableVideoCodecFamiliesByTarget.put(target, Set.copyOf(families));
  }

  /**
   * The target lists no audio renditions, as a worker from before ADR 0043, and refuses a job that
   * delivers them (#1025).
   */
  public void refuseAudioRenditions(ExecutionTargetId target) {
    targetsWithoutAudioRenditions.add(target);
  }

  private boolean canRun(ExecutionTargetId target, TranscodeDecision decision) {
    if (!decision.audioRenditionStreamIndexes().isEmpty()
        && targetsWithoutAudioRenditions.contains(target)) {
      return false;
    }

    var families = encodableVideoCodecFamiliesByTarget.get(target);
    return !encodesVideo(decision)
        || (families == null || families.contains(decision.videoCodecFamily()))
            && writesThePlannedOutput(target, decision);
  }

  // A target's advertised encoder must list every encode feature that the planned output needs. As
  // a worker does, a target runs a software encode only on a software encoder of its codec family.
  private boolean writesThePlannedOutput(ExecutionTargetId target, TranscodeDecision decision) {
    var needed = decision.videoEncodeFeatures();
    return advertisedEncoder(target, decision)
        .map(encoder -> encoder.encodeFeatures().containsAll(needed))
        .orElse(needed.isEmpty() && !decision.softwareEncoder());
  }

  @Override
  public List<WorkerVerifiedCodecFamilies> verifiedVideoCodecFamiliesByWorker() {
    var change = workerChangeAroundNextVerifiedFamiliesRead.getAndSet(null);
    if (change != null) {
      change.before().run();
    }

    var workers = connectedWorkers();
    if (change != null) {
      change.after().run();
    }

    return workers;
  }

  // While healthy, one connected worker has a verified encoder for each family with encode slots,
  // unless a test lists the connected workers.
  private List<WorkerVerifiedCodecFamilies> connectedWorkers() {
    var listed = listedWorkers;
    if (listed != null) {
      return listed;
    }

    if (!healthy) {
      return List.of();
    }

    return List.of(
        new WorkerVerifiedCodecFamilies(
            CONNECTED_WORKER_ID, Set.copyOf(encodeSlotsByVideoCodecFamily.keySet())));
  }

  private Set<String> verifiedVideoCodecFamilies() {
    return connectedWorkers().stream()
        .flatMap(worker -> worker.codecFamilies().stream())
        .collect(Collectors.toUnmodifiableSet());
  }

  /** Lists these connected workers in place of the one worker that the encode slots describe. */
  public void setVerifiedVideoCodecFamiliesByWorker(List<WorkerVerifiedCodecFamilies> workers) {
    listedWorkers = List.copyOf(workers);
  }

  /** Lists what each connected worker delivers beyond passing a copy through; none by default. */
  public void setVideoCopySupportByWorker(List<WorkerVideoCopySupport> support) {
    videoCopySupport = List.copyOf(support);
  }

  @Override
  public List<WorkerVideoCopySupport> videoCopySupportByWorker() {
    return videoCopySupport;
  }

  public void setDeliversAudioRenditions(boolean delivers) {
    deliversAudioRenditions = delivers;
  }

  @Override
  public boolean deliversAudioRenditions() {
    return deliversAudioRenditions;
  }

  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope) {
    return encoders(scope, _ -> true);
  }

  // A family that no target lists still counts its implicit encoder.
  @Override
  public EncoderInventory encoders(EncoderInventory.Scope scope, TranscodeDecision decision) {
    Optional.ofNullable(beforeNextDecisionEncoderRead.getAndSet(null)).ifPresent(Runnable::run);
    var inventory = encoders(scope, target -> canRun(target, decision));
    Optional.ofNullable(afterNextDecisionEncoderRead.getAndSet(null)).ifPresent(Runnable::run);
    return inventory;
  }

  /**
   * The targets' workers make room themselves (ADR 0137): a start that allows it runs there
   * although the target is full, as when the worker stops another server instance's left variant
   * for it.
   */
  public void makeRoomOn(ExecutionTargetId... targets) {
    targetsAskedForRoom.addAll(List.of(targets));
    targetsThatMakeRoom.addAll(List.of(targets));
  }

  /**
   * The targets' workers can make room themselves, but have no left variant to stop. The server
   * asks them, and each refuses the start while it is full.
   */
  public void refuseRoomOn(ExecutionTargetId... targets) {
    targetsAskedForRoom.addAll(List.of(targets));
  }

  /**
   * Runs the action just before the next read of the encoders on targets that can run a decision,
   * as a worker that leaves after the stream session's admission would.
   */
  public void runBeforeNextDecisionEncoderRead(Runnable action) {
    beforeNextDecisionEncoderRead.set(action);
  }

  /**
   * Runs the action just after the next read of the encoders on targets that can run a decision, as
   * another start between the choice of an encoder and its job attempt would.
   */
  public void runAfterNextDecisionEncoderRead(Runnable action) {
    afterNextDecisionEncoderRead.set(action);
  }

  /** Runs the action just before the free job slots for a decision are counted the next time. */
  public void runBeforeNextSlotCount(Runnable action) {
    beforeNextSlotCount.set(action);
  }

  /** Runs the action just before the next start on no named target looks for a free job slot. */
  public void runBeforeNextStart(Runnable action) {
    beforeNextStart.set(action);
  }

  private EncoderInventory encoders(
      EncoderInventory.Scope scope, Predicate<ExecutionTargetId> runsTheJob) {
    if (scope == EncoderInventory.Scope.MAKES_ROOM && targetsAskedForRoom.isEmpty()) {
      return new EncoderInventory(List.of(), List.of());
    }

    Predicate<ExecutionTargetId> included =
        switch (scope) {
          case VERIFIED -> _ -> true;
          case FREE_NOW -> target -> freeJobSlotsOn(target) > 0;
          case MAKES_ROOM -> targetsAskedForRoom::contains;
        };
    var families =
        scope == EncoderInventory.Scope.FREE_NOW
            ? familiesWithFreeSlots()
            : verifiedVideoCodecFamilies();
    var implicit = new LinkedHashSet<>(families);
    advertisedEncoders(encodersByTarget, _ -> true)
        .forEach(encoder -> implicit.remove(encoder.backend().codecFamily()));
    var advertised =
        advertisedEncoders(encodersByTarget, included.and(runsTheJob)).stream()
            .filter(encoder -> families.contains(encoder.backend().codecFamily()))
            .toList();
    return new EncoderInventory(
        Stream.concat(advertised.stream(), implicit.stream().map(this::encoderForFamily)).toList(),
        advertisedEncoders(softwareEncodersByTarget, included.and(runsTheJob)));
  }

  // A test may specify just the slots for a family without naming a target or any features.
  private WorkerVerifiedEncoder encoderForFamily(String family) {
    var kind =
        hardwareEncodableVideoCodecFamilies.contains(family)
            ? EncoderBackend.Kind.HARDWARE
            : EncoderBackend.Kind.SOFTWARE;
    return WorkerVerifiedEncoder.builder()
        .backend(EncoderBackend.builder().codecFamily(family).encoder(family).kind(kind).build())
        .keyframeVerified(true)
        .build();
  }

  private List<WorkerVerifiedEncoder> advertisedEncoders(
      Map<ExecutionTargetId, Map<String, WorkerVerifiedEncoder>> encoders,
      Predicate<ExecutionTargetId> targets) {
    return executionTargets.stream()
        .filter(targets)
        .flatMap(target -> encoders.getOrDefault(target, Map.of()).values().stream())
        .toList();
  }

  /** Changes the connected workers just before and just after the next verified families read. */
  public void changeWorkersAroundNextVerifiedFamiliesRead(Runnable before, Runnable after) {
    workerChangeAroundNextVerifiedFamiliesRead.set(new WorkerChange(before, after));
  }

  private record WorkerChange(Runnable before, Runnable after) {}

  /**
   * A family whose encoders some targets advertise is encodable only while one of those targets has
   * a free job slot, so the encoders of one target share its job slots.
   */
  private Set<String> familiesWithFreeSlots() {
    if (!healthy) {
      return Set.of();
    }

    return encodeSlotsByVideoCodecFamily.entrySet().stream()
        .filter(entry -> entry.getValue() > 0)
        .map(Map.Entry::getKey)
        .filter(family -> !advertisedOnlyByFullTargets(family))
        .collect(Collectors.toUnmodifiableSet());
  }

  private boolean advertisedOnlyByFullTargets(String family) {
    var advertising =
        encodersByTarget.entrySet().stream()
            .filter(entry -> entry.getValue().containsKey(family))
            .map(Map.Entry::getKey)
            .toList();
    return !advertising.isEmpty()
        && advertising.stream().allMatch(target -> freeJobSlotsOn(target) <= 0);
  }

  /** Each listed family that has a free encode slot is encoded in hardware. */
  public void setHardwareEncodableVideoCodecFamilies(Set<String> families) {
    hardwareEncodableVideoCodecFamilies = Set.copyOf(families);
  }

  /** Every listed family gets unbounded encode slots; any other family has none. */
  public void setEncodableVideoCodecFamilies(Set<String> families) {
    setEncodeSlots(unboundedEncodeSlots(families));
  }

  /**
   * Free encode slots for each video codec family, as if each family's encoder ran on its own
   * worker. Each started encode takes one slot from its family.
   */
  public void setEncodeSlots(Map<String, Integer> slotsByVideoCodecFamily) {
    encodeSlotsByVideoCodecFamily.clear();
    encodeSlotsByVideoCodecFamily.putAll(slotsByVideoCodecFamily);
  }

  private synchronized boolean tryTakeEncodeSlot(TranscodeRequest request) {
    var family = request.transcodeDecision().videoCodecFamily();
    var slots = encodeSlotsByVideoCodecFamily.getOrDefault(family, 0);
    if (slots <= 0) {
      return false;
    }

    if (slots != UNBOUNDED_SLOTS) {
      encodeSlotsByVideoCodecFamily.put(family, slots - 1);
    }

    return true;
  }

  private static Map<String, Integer> unboundedEncodeSlots(Set<String> families) {
    return families.stream().collect(Collectors.toMap(Function.identity(), _ -> UNBOUNDED_SLOTS));
  }

  private static boolean encodesVideo(TranscodeDecision decision) {
    return switch (decision.transcodeMode()) {
      case VIDEO_TRANSCODE, FULL_TRANSCODE -> true;
      case REMUX, AUDIO_TRANSCODE -> false;
    };
  }

  public void refuseTarget(ExecutionTargetId target) {
    refusingTargets.add(target);
  }

  public void acceptTarget(ExecutionTargetId target) {
    refusingTargets.remove(target);
  }

  /**
   * The next targeted start that finds a free job slot on the target fails to send, as one does
   * before the worker's disconnect is processed. The slot stays free.
   */
  public void failNextSend(ExecutionTargetId target) {
    failingNextSends.add(target);
  }

  public Set<UUID> getStarted() {
    return started.stream().map(ProcessKey::sessionId).collect(Collectors.toUnmodifiableSet());
  }

  public Set<String> getStartedVariants() {
    return started.stream().map(ProcessKey::variantLabel).collect(Collectors.toUnmodifiableSet());
  }

  public Set<UUID> getStopped() {
    return Set.copyOf(stopCounts.keySet());
  }

  public int getRunningCount() {
    return running.size();
  }

  public void markDead(UUID sessionId) {
    endAll(sessionId);
  }

  public void markDead(UUID sessionId, String variantLabel) {
    endAll(sessionId, variantLabel);
  }

  public List<TranscodeRequest> getStartedRequests() {
    return List.copyOf(startedRequests);
  }

  public List<ExecutionTargetId> getStartedTargets() {
    return List.copyOf(startedTargets);
  }

  public void reset() {
    running.clear();
    runningTargets.clear();
    runningCopies.clear();
    started.clear();
    stopCounts.clear();
    startedRequests.clear();
    startedTargets.clear();
    startsRefusedAsFull.clear();
    targetsAskedForRoom.clear();
    targetsThatMakeRoom.clear();
    encodersByTarget.clear();
    softwareEncodersByTarget.clear();
    encodableVideoCodecFamiliesByTarget.clear();
    healthy = true;
    jobSlots = UNBOUNDED_SLOTS;
    deliversAudioRenditions = false;
  }
}
