package com.streamarr.server.services.library;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.CurrentlyExecuting;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.jdbc.DefaultJdbcCustomization;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.config.SchedulerOverridesFactory;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.exceptions.ProbeWorkersBusyException;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.ProxiedNatsServer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.FfprobeService;
import com.streamarr.server.services.streaming.PlaybackProbeService;
import com.streamarr.server.services.streaming.ProbeCapacity;
import com.streamarr.server.services.streaming.ProbeWorkers;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

// This context is one server instance. The test builds the other, which reaches NATS through a
// proxy that can hold every message on its way to that instance.
@Tag("IntegrationTest")
@DisplayName("Scheduler wake-ups and periodic checks")
// Each delay outlasts the second within which an earlier check absorbs the timer's.
@TestPropertySource(
    properties = {
      "probe.busy-worker-retry-delay=3s",
      "library.watcher.stabilization-period-seconds=3"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SchedulerWakeUpsIT extends AbstractProbeSchedulerIntegrationTest {

  private static final ProxiedNatsServer NATS = ProxiedNatsServer.start();
  private static final Duration BOUND = Duration.ofSeconds(15);
  // Far longer than any test, so a scheduler that checks once an hour runs work within a test only
  // when something prompts a check.
  private static final Duration HOURLY = Duration.ofHours(1);
  private static final String PROBE = ServerScheduler.PROBE.schedulerName();
  // Checks one second apart, measured on another clock than the one that spaces them.
  private static final Duration ALMOST_A_SECOND = Duration.ofMillis(950);
  // A poll after the interval also claims and starts the work, which takes far less than this.
  private static final Duration POLL_SLACK = Duration.ofMillis(500);
  private static final Duration QUIET = Duration.ofSeconds(2);

  @Autowired private ProbeTaskRequests probeTaskRequests;
  @Autowired private PlaybackProbeService playbackProbes;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private TaskScheduler taskScheduler;
  @Autowired private SchedulerOverridesFactory overridesFactory;
  @Autowired private DataSource dataSource;

  @TestBean ProbeWorkers probeWorkers;

  static ProbeWorkers probeWorkers() {
    return _ -> true;
  }

  private final List<Scheduler> startedSchedulers = new ArrayList<>();
  private final List<CompletableFuture<Void>> heldProbes = new ArrayList<>();
  private final SimpleMeterRegistry otherMeters = new SimpleMeterRegistry();
  private NatsMessaging otherNats;
  private SchedulerChecks otherChecks;
  private ProbeEventBridge otherBridge;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NATS.server().url());
  }

  @AfterAll
  static void stopNats() {
    NATS.close();
  }

  @BeforeEach
  void connectAnotherServerInstance() {
    otherNats = new NatsMessaging(new NatsProperties(NATS.url()));
    var otherInstance = new ServerInstance();
    otherChecks =
        SchedulerChecks.builder()
            .clock(Clock.systemUTC())
            .taskScheduler(taskScheduler)
            .meterRegistry(otherMeters)
            .serverInstance(otherInstance)
            .nats(Optional.of(otherNats))
            .build();
    otherBridge =
        ProbeEventBridge.builder()
            .nats(otherNats)
            .serverInstance(otherInstance)
            .attemptEnds(new ProbeAttemptEnds(new SimpleMeterRegistry()))
            .build();
    otherNats.start();
    otherProcess = NATS.server().connect();
    awaitReceivingWakeUps();
  }

  @AfterEach
  void disconnectAnotherServerInstance() throws InterruptedException {
    NATS.release();
    releaseHeldProbes();
    startedSchedulers.forEach(Scheduler::stop);
    otherNats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName(
      "Should start work on another server instance through the wake-up alone when that instance"
          + " checks only once an hour")
  void shouldStartWorkOnAnotherServerInstanceThroughTheWakeUpAloneWhenItChecksOnceAnHour()
      throws Exception {
    var probed = new CountDownLatch(1);
    startOtherScheduler(HOURLY, countingOk(probed));

    var requests = requestUnchangedFiles(1);

    assertThat(probed.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(requests);
    assertThat(count(otherMeters, "streamarr.scheduler.wake_ups_received")).isPositive();
    assertThat(checks(otherMeters, "wake")).isPositive();
  }

  @Test
  @DisplayName(
      "Should start work on another server instance at its periodic check when the wake-up does"
          + " not reach it")
  void shouldStartWorkOnAnotherServerInstanceAtItsPeriodicCheckWhenTheWakeUpDoesNotReachIt()
      throws Exception {
    var periodicInterval = Duration.ofSeconds(2);
    var startedAt = new CompletableFuture<Long>();
    var probed = new CountDownLatch(1);
    var requests = createUnchangedFiles(1);
    NATS.holdServerReplies();
    startOtherScheduler(
        periodicInterval,
        new AbstractSchedulerListener() {
          @Override
          public void onExecutionStart(CurrentlyExecuting execution) {
            startedAt.complete(System.nanoTime());
          }

          @Override
          public void onExecutionComplete(ExecutionComplete executionComplete) {
            probed.countDown();
          }
        });

    var requestedAt = System.nanoTime();
    requests.forEach(probeTaskRequests::request);

    assertThat(Duration.ofNanos(startedAt.get(BOUND.toSeconds(), TimeUnit.SECONDS) - requestedAt))
        .as("The first poll after the request, one interval after the poll before it, finds it")
        .isLessThan(periodicInterval.plus(POLL_SLACK));
    assertThat(probed.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(requests);
    assertThat(count(otherMeters, "streamarr.scheduler.wake_ups_received")).isZero();
  }

  @Test
  @DisplayName(
      "Should return a never-probed file's probe within the probe wait limit when the wake-up for"
          + " its playback probe does not reach the instance that runs probes")
  void shouldReturnANeverProbedFilesProbeWithinTheWaitLimitWhenTheWakeUpDoesNotReachTheRunner()
      throws Exception {
    var mediaFileId = createUnchangedFiles(1).getFirst().mediaFileId();
    startOtherScheduler(Duration.ofSeconds(5), otherBridge);
    NATS.holdServerReplies();
    var started = System.nanoTime();

    var probe = accepted(playbackProbes.read(mediaFileId));

    assertThat(probe).isNotNull();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(15));
    assertThat(count(otherMeters, "streamarr.scheduler.wake_ups_received")).isZero();
  }

  @Test
  @DisplayName(
      "Should check the probe scheduler at most about once per second on each server instance"
          + " when 1,600 probes are scheduled")
  void shouldCheckTheProbeSchedulerAtMostAboutOncePerSecondWhen1600ProbesAreScheduled()
      throws Exception {
    var requests = createUnchangedFiles(1_600);
    var localChecks = new LinkedBlockingQueue<Long>();
    var otherInstanceChecks = new LinkedBlockingQueue<Long>();
    var probeWakeUps = new LinkedBlockingQueue<Long>();
    overridesFactory.getChecks().register(ServerScheduler.PROBE, recording(localChecks));
    otherChecks.register(ServerScheduler.PROBE, recording(otherInstanceChecks));
    // Only this test's server instance stores probes, so it sends every probe wake-up.
    otherProcess
        .createDispatcher(_ -> probeWakeUps.add(System.nanoTime()))
        .subscribe("streamarr.scheduler.wake." + PROBE);
    otherProcess.flush(BOUND);

    requests.forEach(probeTaskRequests::request);

    for (var times : List.of(localChecks, otherInstanceChecks, probeWakeUps)) {
      var recorded = untilQuiet(times);
      assertThat(recorded).hasSizeGreaterThan(1);
      assertThat(gaps(recorded)).allSatisfy(gap -> assertThat(gap).isGreaterThan(ALMOST_A_SECOND));
    }
  }

  @Test
  @DisplayName(
      "Should probe a file again when its busy-worker delay ends although the scheduler checks"
          + " only once an hour")
  void shouldProbeAFileAgainWhenItsBusyWorkerDelayEndsAlthoughTheSchedulerChecksOnceAnHour()
      throws Exception {
    var requests = requestUnchangedFiles(1);
    var attempts = new AtomicInteger();
    var worker = new FakeFfprobeService();
    FfprobeService busyOnce =
        request -> {
          if (attempts.incrementAndGet() == 1) {
            throw new ProbeWorkersBusyException("All compatible workers are busy");
          }

          return worker.probe(request);
        };
    var timerChecksBefore = checks(meterRegistry, "timer");
    var finished = new CountDownLatch(2);

    startScheduler(
        probeSchedulerStarter().toBuilder().pollingInterval(HOURLY).build(),
        busyOnce,
        countingCompletions(finished));

    assertThat(finished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(requests);
    assertThat(checks(meterRegistry, "timer")).isGreaterThan(timerChecksBefore);
  }

  @Test
  @DisplayName(
      "Should probe a changed file when its quiet period ends although the scheduler checks only"
          + " once an hour")
  void shouldProbeAChangedFileWhenItsQuietPeriodEndsAlthoughTheSchedulerChecksOnceAnHour()
      throws Exception {
    var request = requestUnchangedFiles(1).getFirst();
    var source = FilepathCodec.decode(request.filepathUri());
    var probes = new AtomicInteger();
    var worker = new FakeFfprobeService();
    FfprobeService changingOnce =
        probeRequest -> {
          if (probes.incrementAndGet() == 1) {
            append(source);
          }

          return worker.probe(probeRequest);
        };
    var timerChecksBefore = checks(meterRegistry, "timer");
    var finished = new CountDownLatch(2);

    startScheduler(
        probeSchedulerStarter().toBuilder().pollingInterval(HOURLY).build(),
        changingOnce,
        countingCompletions(finished));

    assertThat(finished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    var changed = SourceFileSnapshot.of(Files.readAttributes(source, BasicFileAttributes.class));
    assertThat(reader.find(request.mediaFileId()))
        .hasValueSatisfying(stored -> assertThat(stored.snapshot()).isEqualTo(changed));
    assertThat(checks(meterRegistry, "timer")).isGreaterThan(timerChecksBefore);
  }

  // The worker runs one probe at a time. The scheduler has checks of its own, which nothing but its
  // start and its executions prompts. A probe counts as running on the worker only while it runs.
  @Test
  @DisplayName(
      "Should start a waiting probe when the worker frees its capacity although the scheduler"
          + " checks only once an hour")
  void shouldStartAWaitingProbeWhenTheWorkerFreesItsCapacityAlthoughTheSchedulerChecksHourly()
      throws Exception {
    var requests = requestUnchangedFiles(2);
    var ownMeters = new SimpleMeterRegistry();
    var running = new AtomicInteger();
    var worker = new FakeFfprobeService();
    FfprobeService oneAtATime =
        request -> {
          running.incrementAndGet();
          try {
            return worker.probe(request);
          } finally {
            running.decrementAndGet();
          }
        };
    var finished = new CountDownLatch(2);

    startScheduler(
        probeSchedulerStarter().toBuilder()
            .overridesFactory(overridesFactoryWith(checksWithoutNats(ownMeters)))
            .pollingInterval(HOURLY)
            .probeCapacity(() ->
                ProbeCapacity.builder()
                    .backgroundProbeCapacity(1)
                    .freeBackgroundProbeUnits(1 - running.get())
                    .runningProbes(running.get())
                    .build())
            .build(),
        oneAtATime,
        countingOk(finished));

    assertThat(finished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(requests);
    assertThat(checks(ownMeters, "capacity")).isPositive();
  }

  // The scheduler's one thread runs the first probe, so db-scheduler skips the query that the
  // prompt asks for. The query after the probe ends is the prompt's.
  @Test
  @DisplayName(
      "Should count the query after an execution ends by the cause of a prompt that found every"
          + " scheduler thread busy")
  void shouldCountTheQueryAfterAnExecutionEndsByThePromptsCauseWhenEveryThreadWasBusy()
      throws Exception {
    var files = createUnchangedFiles(2);
    probeTaskRequests.request(files.getFirst());
    var ownMeters = new SimpleMeterRegistry();
    var ownChecks = checksOnAStoppedClock(ownMeters, new FakeTaskScheduler());
    var firstProbeStarted = new CompletableFuture<Void>();
    var finished = new CountDownLatch(2);
    startScheduler(
        probeSchedulerStarter().toBuilder()
            .overridesFactory(overridesFactoryWith(ownChecks))
            .applicationListeners(List.of())
            .threads(1)
            .pollingInterval(HOURLY)
            .build(),
        holdingFirstProbe(firstProbeStarted),
        countingOk(finished));
    firstProbeStarted.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    probeTaskRequests.request(files.getLast());

    ownChecks.checkAfterCommit(ServerScheduler.PROBE);
    releaseHeldProbes();

    assertThat(finished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(files);
    assertThat(checks(ownMeters, "local")).isEqualTo(1);
  }

  // A prompt during a query leads to one more query. The first probe ends on another thread before
  // that query, and the capacity check it requests waits for a timer that never runs.
  @Test
  @DisplayName(
      "Should count the query that follows a prompt by the prompt's cause when an execution ends"
          + " before that query")
  void shouldCountTheQueryThatFollowsAPromptByItsCauseWhenAnExecutionEndsBeforeThatQuery()
      throws Exception {
    var files = createUnchangedFiles(2);
    probeTaskRequests.request(files.getFirst());
    var ownMeters = new SimpleMeterRegistry();
    var capacityCheckWaits = new CompletableFuture<Void>();
    var ownChecks =
        checksOnAStoppedClock(
            ownMeters,
            new FakeTaskScheduler() {
              @Override
              public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
                capacityCheckWaits.complete(null);
                return super.schedule(task, startTime);
              }
            });
    var capacityReads = new AtomicInteger();
    var inSecondQuery = new CompletableFuture<Void>();
    var resumeSecondQuery = new CompletableFuture<Void>();
    var thirdQuery = new CompletableFuture<Void>();
    var firstProbeStarted = new CompletableFuture<Void>();
    var finished = new CountDownLatch(2);
    startScheduler(
        probeSchedulerStarter().toBuilder()
            .overridesFactory(overridesFactoryWith(ownChecks))
            .applicationListeners(List.of())
            .pollingInterval(HOURLY)
            .probeCapacity(() -> {
              var read = capacityReads.incrementAndGet();
              if (read == 2) {
                inSecondQuery.complete(null);
                resumeSecondQuery.orTimeout(BOUND.toSeconds(), TimeUnit.SECONDS).join();
              }

              if (read == 3) {
                thirdQuery.complete(null);
              }

              return ProbeSchedulerStarter.FAKE_WORKERS.probeCapacity();
            })
            .build(),
        holdingFirstProbe(firstProbeStarted),
        countingOk(finished));
    firstProbeStarted.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    startedSchedulers.getLast().triggerCheckForDueExecutions();
    inSecondQuery.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    probeTaskRequests.request(files.getLast());

    ownChecks.checkAfterCommit(ServerScheduler.PROBE);
    releaseHeldProbes();
    capacityCheckWaits.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    resumeSecondQuery.complete(null);

    thirdQuery.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    assertThat(finished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(files);
    assertThat(checks(ownMeters, "local")).isEqualTo(1);
  }

  // db-scheduler starts its due thread, then its housekeeping, and only then counts as started. The
  // request commits while the first check's probe runs and the housekeeping has not started.
  @Test
  @DisplayName(
      "Should start work requested after the scheduler's first check when the scheduler has not"
          + " finished starting and checks only once an hour")
  void shouldStartWorkRequestedAfterTheFirstCheckWhenTheSchedulerHasNotFinishedStarting()
      throws Exception {
    var files = createUnchangedFiles(2);
    probeTaskRequests.request(files.getFirst());
    var ownChecks = checksWithoutNats(new SimpleMeterRegistry());
    var firstProbeStarted = new CompletableFuture<Void>();
    var secondProbeFinished = new CountDownLatch(1);
    var housekeeping =
        housekeepingThatFirstRuns(() -> {
          firstProbeStarted.orTimeout(BOUND.toSeconds(), TimeUnit.SECONDS).join();
          probeTaskRequests.request(files.getLast());
          ownChecks.checkAfterCommit(ServerScheduler.PROBE);
        });

    startScheduler(
        probeSchedulerStarter().toBuilder()
            .overridesFactory(overridesFactoryWith(ownChecks))
            .applicationListeners(List.of())
            .pollingInterval(HOURLY)
            .adjustOverrides(
                overrides -> overrides.toBuilder().housekeeperExecutor(housekeeping).build())
            .build(),
        holdingFirstProbe(firstProbeStarted),
        countingOk(secondProbeFinished));

    assertThat(secondProbeFinished.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    assertPublished(List.of(files.getLast()));
  }

  private void startScheduler(
      ProbeSchedulerStarter starter, FfprobeService worker, AbstractSchedulerListener listener) {
    startedSchedulers.add(
        starter
            .start(probeExecution.toBuilder().producer(worker).build(), listener, Clock.systemUTC())
            .scheduler());
  }

  // The other instance's scheduler checks once at its start, then at its periodic interval or when
  // prompted. Each check reads the probe capacity first, and one thread runs them, so a check that
  // starts after the first shows that the first ended. Its periodic interval counts from then.
  private void startOtherScheduler(Duration pollingInterval, AbstractSchedulerListener listener)
      throws InterruptedException {
    var checksStarted = new Semaphore(0);
    var started =
        probeSchedulerStarter().toBuilder()
            .overridesFactory(overridesFactoryWith(otherChecks))
            .probeCapacity(() -> {
              checksStarted.release();
              return ProbeSchedulerStarter.FAKE_WORKERS.probeCapacity();
            })
            .applicationListeners(List.of())
            .pollingInterval(pollingInterval)
            .build()
            .start(
                probeExecution.toBuilder().producer(new FakeFfprobeService()).build(),
                listener,
                Clock.systemUTC())
            .scheduler();
    startedSchedulers.add(started);
    assertThat(checksStarted.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    started.triggerCheckForDueExecutions();
    assertThat(checksStarted.tryAcquire(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  private static BooleanSupplier recording(Collection<Long> nanoTimes) {
    return () -> nanoTimes.add(System.nanoTime());
  }

  // Every check and wake-up goes out within a second of the last request, so a quiet spell of two
  // seconds shows that all of them went out.
  private static List<Long> untilQuiet(BlockingQueue<Long> nanoTimes) throws InterruptedException {
    var recorded = new ArrayList<Long>();
    var next = nanoTimes.poll(QUIET.toMillis(), TimeUnit.MILLISECONDS);
    while (next != null) {
      recorded.add(next);
      next = nanoTimes.poll(QUIET.toMillis(), TimeUnit.MILLISECONDS);
    }

    return recorded;
  }

  // The starter claims through a customization of its own, which counts its claims as these checks.
  private SchedulerOverridesFactory overridesFactoryWith(SchedulerChecks checks) {
    return SchedulerOverridesFactory.builder()
        .serializer(overridesFactory.getSerializer())
        .dataSource(dataSource)
        .jdbcCustomization(new DefaultJdbcCustomization(false))
        .checks(checks)
        .build();
  }

  // A check within a second of the last one waits for one of these timers, which never run.
  private static SchedulerChecks checksOnAStoppedClock(
      MeterRegistry meters, FakeTaskScheduler timers) {
    return SchedulerChecks.builder()
        .clock(new MutableClock())
        .taskScheduler(timers)
        .meterRegistry(meters)
        .serverInstance(new ServerInstance())
        .nats(Optional.empty())
        .build();
  }

  // Runs the action where db-scheduler's start schedules its first housekeeping task.
  private static ScheduledExecutorService housekeepingThatFirstRuns(Runnable action) {
    var first = new AtomicBoolean(true);
    return new ScheduledThreadPoolExecutor(
        1, SystemWork.newThreadFactoryRunningAsSystemActor("scheduler-housekeeper-")) {
      @Override
      public ScheduledFuture<?> scheduleWithFixedDelay(
          Runnable command, long initialDelay, long delay, TimeUnit unit) {
        if (first.getAndSet(false)) {
          action.run();
        }

        return super.scheduleWithFixedDelay(command, initialDelay, delay, unit);
      }
    };
  }

  private FfprobeService holdingFirstProbe(CompletableFuture<Void> started) {
    var release = new CompletableFuture<Void>();
    heldProbes.add(release);
    var probes = new AtomicInteger();
    var worker = new FakeFfprobeService();
    return request -> {
      if (probes.incrementAndGet() == 1) {
        started.complete(null);
        release.orTimeout(BOUND.toSeconds(), TimeUnit.SECONDS).join();
      }

      return worker.probe(request);
    };
  }

  private void releaseHeldProbes() {
    heldProbes.forEach(release -> release.complete(null));
  }

  private SchedulerChecks checksWithoutNats(MeterRegistry meters) {
    return SchedulerChecks.builder()
        .clock(Clock.systemUTC())
        .taskScheduler(taskScheduler)
        .meterRegistry(meters)
        .serverInstance(new ServerInstance())
        .nats(Optional.empty())
        .build();
  }

  // A wake-up from a process that is no server instance prompts a check that finds no work.
  private void awaitReceivingWakeUps() {
    var scheduler = ServerScheduler.LIBRARY_OPERATION.schedulerName();
    var wakeUp =
        SchedulerWakeUp.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setScheduler(scheduler)
            .build();
    NatsTraffic.publishUntil(
        otherProcess,
        "streamarr.scheduler.wake." + scheduler,
        wakeUp.toByteArray(),
        () -> otherMeters.find("streamarr.scheduler.wake_ups_received").counter() != null);
  }

  private static double checks(MeterRegistry meters, String cause) {
    return Optional.ofNullable(
            meters
                .find("streamarr.scheduler.checks")
                .tags("scheduler", PROBE, "cause", cause)
                .counter())
        .map(Counter::count)
        .orElse(0.0);
  }

  private static List<Duration> gaps(Collection<Long> nanoTimes) {
    var times = List.copyOf(nanoTimes);
    return IntStream.range(1, times.size())
        .mapToObj(index -> Duration.ofNanos(times.get(index) - times.get(index - 1)))
        .toList();
  }

  private static double count(MeterRegistry meters, String name) {
    return Optional.ofNullable(meters.find(name).tag("scheduler", PROBE).counter())
        .map(Counter::count)
        .orElse(0.0);
  }

  private static void append(Path source) {
    try {
      Files.write(source, new byte[] {9}, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
