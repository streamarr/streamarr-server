package com.streamarr.server.services.library;

import static com.streamarr.server.fixtures.ProbeTaskRequestFixture.requestFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.SchedulerName;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerOverrides;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.Priority;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.exceptions.ProbeExecutionException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.CapturingKeyframePacketScanRequests;
import com.streamarr.server.fakes.FakeFfprobeService;
import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.BitrateScanRequesters;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import com.streamarr.server.properties.LibraryWatcherProperties;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.ProbeTaskPriorityRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.probe.ProbeTaskRequests;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.probe.PlaybackProbeService;
import io.micrometer.core.instrument.search.Search;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import lombok.Builder;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Media probe scheduling")
class SchedulerProbeTaskRequestsIT extends AbstractIntegrationTest {

  @TempDir Path tempDir;

  @Autowired private ProbeTaskRequests scheduling;
  @Autowired private DataSource dataSource;
  @Autowired private Serializer probeTaskSerializer;
  @Autowired private MediaFileContainerInfoRepository outcomes;
  @Autowired private PersistedProbeReader reader;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private DSLContext dsl;
  @Autowired private ProbeTaskCompletion completion;
  @Autowired private DbSchedulerOverrides schedulerOverrides;
  @Autowired private LibraryWatcherProperties watcherProperties;
  @Autowired private PlaybackProbeService playbackProbeService;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ProbeTaskPriorityRepository priorities;
  @Autowired private ApplicationContext applicationContext;

  private static final NatsServerContainer NATS = NatsServerContainer.shared();
  private static final String WAKE_UPS = "streamarr.scheduler.wake.*";

  private final MutableClock checkClock = new MutableClock();
  private final AtomicBoolean timersComeDueWhenSet = new AtomicBoolean();
  // When a test asks, the clock reaches a timer's start as the timer is set.
  private final FakeTaskScheduler timers =
      new FakeTaskScheduler() {
        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
          if (timersComeDueWhenSet.get()) {
            checkClock.advance(Duration.between(checkClock.instant(), startTime));
          }

          return super.schedule(task, startTime);
        }
      };
  private final SimpleMeterRegistry checkMeters = new SimpleMeterRegistry();
  private NatsMessaging nats;
  private Connection peer;
  private final FakeFfprobeService producer = new FakeFfprobeService();
  private final List<MediaFile> createdFiles = new ArrayList<>();
  private final CountDownLatch firstExecutionFinished = new CountDownLatch(1);
  private final LinkedBlockingQueue<String> completedInstances = new LinkedBlockingQueue<>();
  private ProbeExecution probeExecution;
  private Task<ProbeTaskRequest> task;
  private SchedulerClient client;
  private Scheduler scheduler;

  @BeforeEach
  void setUp() {
    // The completion latch counts any execution, so a due execution left by an earlier class
    // would release it before the test's own probe runs.
    dsl.deleteFrom(DSL.table("scheduled_tasks")).execute();
    probeExecution =
        ProbeExecution.builder()
            .mediaFiles(mediaFileRepository)
            .reader(reader)
            .producer(producer)
            .fileSystem(FileSystems.getDefault())
            .outcomes(outcomes)
            .packetScans(new CapturingKeyframePacketScanRequests())
            .bitrateScans(BitrateScanRequesters.none())
            .eventPublisher(new CapturingEventPublisher())
            .transactionManager(transactionManager)
            .playbackProbeClaims(
                new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()))
            .build();
    task = MediaProbeTask.create(probeExecution, completion);
    client =
        SchedulerClient.Builder.create(dataSource, task).serializer(probeTaskSerializer).build();
  }

  @AfterEach
  void tearDown() throws InterruptedException {
    if (scheduler != null) {
      scheduler.stop();
    }

    if (nats != null) {
      nats.stop();
    }

    if (peer != null) {
      peer.close();
    }

    dsl.deleteFrom(DSL.table("scheduled_tasks")).execute();
    mediaFileRepository.deleteAll(createdFiles);
    createdFiles.clear();
  }

  @Test
  @DisplayName("Should keep no probe request when the requesting transaction rolls back")
  void shouldKeepNoProbeRequestWhenTheRequestingTransactionRollsBack() throws IOException {
    var request = requestFor(createMediaFile());

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(status -> {
          scheduling.request(request);
          status.setRollbackOnly();
        });

    assertThat(client.getScheduledExecution(instanceOf(request))).isEmpty();
    assertThat(outcomes.findProbeStates(List.of(request.mediaFileId())))
        .singleElement()
        .satisfies(state -> assertThat(state.requested()).isEmpty());
  }

  @Test
  @DisplayName("Should record one instance when the same probe is requested twice")
  void shouldRecordOneInstanceWhenTheSameProbeIsRequestedTwice() throws IOException {
    var request = requestFor(createMediaFile());

    scheduling.request(request);
    scheduling.request(request);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(execution -> {
          assertThat(execution.getData()).isEqualTo(request);
          assertThat(execution.isPicked()).isFalse();
        });
    assertThat(dsl.fetchCount(DSL.table("scheduled_tasks"))).isEqualTo(1);
  }

  @Test
  @DisplayName("Should replace the pending inputs when a request carries a new snapshot")
  void shouldReplaceThePendingInputsWhenARequestCarriesANewSnapshot() throws IOException {
    var file = createMediaFile();
    var first = requestFor(file);
    scheduling.request(first);
    var second =
        first.toBuilder()
            .snapshot(new SourceFileSnapshot(first.snapshot().size() + 1, Instant.EPOCH))
            .build();

    scheduling.request(second);

    assertThat(client.getScheduledExecution(instanceOf(second)))
        .hasValueSatisfying(execution -> assertThat(execution.getData()).isEqualTo(second));
  }

  @Test
  @DisplayName("Should delete a stored outcome when a request carries a different snapshot")
  void shouldDeleteAStoredOutcomeWhenARequestCarriesADifferentSnapshot() throws IOException {
    var file = createMediaFile();
    var stale = requestFor(file);
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(file.getId())
            .snapshot(stale.snapshot())
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(
                producer.probe(
                    ProbeExecutionRequest.builder()
                        .sourcePath(FilepathCodec.decode(file.getFilepathUri()))
                        .attemptId(UUID.randomUUID())
                        .probeVersion(ProbeVersion.CURRENT)
                        .priority(ProbePriority.BACKGROUND)
                        .build()))
            .build());

    scheduling.request(
        stale.toBuilder()
            .snapshot(new SourceFileSnapshot(stale.snapshot().size() + 1, Instant.EPOCH))
            .build());

    assertThat(reader.find(file.getId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should publish the outcome and remove the instance when the scheduler executes a request")
  void shouldPublishTheOutcomeAndRemoveTheInstanceWhenTheSchedulerExecutesARequest()
      throws Exception {
    var file = createMediaFile();
    var request = requestFor(file);
    scheduling.request(request);

    startScheduler();

    assertThat(firstExecutionFinished.await(15, TimeUnit.SECONDS)).isTrue();
    assertThat(reader.find(file.getId()))
        .hasValueSatisfying(stored -> assertThat(stored.snapshot()).isEqualTo(request.snapshot()));
    assertThat(client.getScheduledExecution(instanceOf(request))).isEmpty();
    assertThat(producer.wasLastProbeOnVirtualThread()).isTrue();
  }

  @Test
  @DisplayName("Should run a failed probe's retry at once when discovery requests it again")
  void shouldRunAFailedProbesRetryAtOnceWhenDiscoveryRequestsItAgain() throws IOException {
    var request = requestFor(createMediaFile());
    scheduling.request(request);
    saveFailure(request);
    delay(request, 2);
    var requestedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    scheduling.requestRetryingFailure(request);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(pending -> {
          assertThat(pending.getExecutionTime())
              .isAfterOrEqualTo(requestedAt)
              .isBeforeOrEqualTo(Instant.now());
          assertThat(pending.getData()).isEqualTo(request);
        });
  }

  @Test
  @DisplayName("Should run a failed probe at once when discovery requests new inputs for it")
  void shouldRunAFailedProbeAtOnceWhenDiscoveryRequestsNewInputsForIt() throws IOException {
    var file = createMediaFile();
    var request = requestFor(file);
    scheduling.request(request);
    saveFailure(request);
    delay(request, 2);
    Files.write(FilepathCodec.decode(file.getFilepathUri()), new byte[] {4, 5, 6, 7, 8});
    var changed = requestFor(file);
    var requestedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    scheduling.requestRetryingFailure(changed);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(pending -> {
          assertThat(pending.getExecutionTime())
              .isAfterOrEqualTo(requestedAt)
              .isBeforeOrEqualTo(Instant.now());
          assertThat(pending.getData()).isEqualTo(changed);
        });
  }

  @Test
  @DisplayName(
      "Should keep the backoff when discovery requests a probe whose last attempt was cancelled")
  void shouldKeepTheBackoffWhenDiscoveryRequestsAProbeWhoseLastAttemptWasCancelled()
      throws IOException {
    var request = requestFor(createMediaFile());
    scheduling.request(request);
    var retryAt = delay(request, 1);

    scheduling.requestRetryingFailure(request);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(pending -> assertThat(pending.getExecutionTime()).isEqualTo(retryAt));
  }

  @Test
  @DisplayName("Should keep a failed probe's backoff when playback reads its missing outcome")
  void shouldKeepAFailedProbesBackoffWhenPlaybackReadsItsMissingOutcome() throws IOException {
    var file = createMediaFile();
    var request = requestFor(file);
    scheduling.request(request);
    saveFailure(request);
    var retryAt = delay(request, 2);

    playbackProbeService.read(file.getId());

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(pending -> assertThat(pending.getExecutionTime()).isEqualTo(retryAt));
  }

  @Test
  @DisplayName(
      "Should keep a failed probe's time and failure count when playback requests it ahead of"
          + " queued probes")
  void shouldKeepAFailedProbesTimeAndFailureCountWhenPlaybackRequestsItAheadOfQueuedProbes()
      throws IOException {
    var request = requestFor(createMediaFile());
    scheduling.request(request);
    saveFailure(request);
    var retryAt = delay(request, 2);

    scheduling.requestAheadOfQueuedProbes(request);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(pending -> {
          assertThat(pending.getExecutionTime()).isEqualTo(retryAt);
          assertThat(pending.getConsecutiveFailures()).isEqualTo(2);
        });
  }

  @Test
  @DisplayName(
      "Should start the probe that playback requests through a single check when the scheduler"
          + " polls only once an hour")
  void shouldStartTheProbeThatPlaybackRequestsThroughASingleCheckWhenTheSchedulerPollsHourly()
      throws Exception {
    var earlier = requestFor(createMediaFile());
    var requested = requestFor(createMediaFile());
    scheduling.request(earlier);
    var completed = new LinkedBlockingQueue<String>();
    var delayedChecks = new FakeTaskScheduler();
    var checks = SchedulerChecksFixture.defaultChecksBuilder().taskScheduler(delayedChecks).build();
    // The scheduler polls when it starts and then once an hour, and it does not poll when a
    // request is stored. With a free thread left after the earlier probe, it polls no further,
    // so only a trigger from the request runs the requested probe within the bound.
    scheduler =
        Scheduler.create(schedulerOverrides.dataSource().orElseThrow(), task)
            .threads(2)
            .pollUsingLockAndFetch(0.5, 1.0)
            .pollingInterval(Duration.ofHours(1))
            .enablePriority()
            .executorService(Executors.newVirtualThreadPerTaskExecutor())
            .serializer(probeTaskSerializer)
            .addSchedulerListener(
                new AbstractSchedulerListener() {
                  @Override
                  public void onExecutionComplete(ExecutionComplete executionComplete) {
                    completed.add(executionComplete.getExecution().taskInstance.getId());
                  }
                })
            .addSchedulerListener(checks.listener(ServerScheduler.PROBE))
            .schedulerName(new SchedulerName.Fixed("media-probe-dispatch-it"))
            .build();
    scheduler.start();
    assertThat(completed.poll(15, TimeUnit.SECONDS)).isEqualTo(earlier.mediaFileId().toString());
    checks.register(ServerScheduler.PROBE, () -> SchedulerChecks.trigger(scheduler));
    var playbackRequests =
        SchedulerProbeTaskRequests.builder()
            .client(scheduler)
            .task(task)
            .outcomes(outcomes)
            .priorities(priorities)
            .checks(checks)
            .clock(Clock.systemUTC())
            .build();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> playbackRequests.requestAheadOfQueuedProbes(requested));

    assertThat(completed.poll(15, TimeUnit.SECONDS)).isEqualTo(requested.mediaFileId().toString());
    assertThat(delayedChecks.pendingTaskCount())
        .as("No second check or wake-up waits for the next second")
        .isZero();
  }

  @Test
  @DisplayName(
      "Should store the probe, check once and wake the other server instances once after the"
          + " commit when a transaction requests a playback probe")
  void shouldStoreCheckAndWakeAfterTheCommitWhenATransactionRequestsAPlaybackProbe()
      throws Exception {
    var request = requestFor(createMediaFile());
    var playbackRequests = playbackRequests();
    var otherServerInstance = otherServerInstance();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> {
          playbackRequests.requestAheadOfQueuedProbes(request);
          assertThat(client.getScheduledExecution(instanceOf(request)))
              .as("The probe that another connection reads before the commit")
              .isEmpty();
          assertThat(localChecks()).as("Checks before the commit").isZero();
          assertThat(wakeUpsSoFar(otherServerInstance)).as("Wake-ups before the commit").isEmpty();
        });

    assertThat(client.getScheduledExecution(instanceOf(request))).isPresent();
    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUpsSoFar(otherServerInstance)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should store no probe, check nothing and wake no other server instance when the transaction"
          + " that requests a playback probe rolls back")
  void shouldStoreNothingCheckNothingAndWakeNoInstanceWhenThePlaybackRequestRollsBack()
      throws Exception {
    var request = requestFor(createMediaFile());
    var playbackRequests = playbackRequests();
    var otherServerInstance = otherServerInstance();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(status -> {
          playbackRequests.requestAheadOfQueuedProbes(request);
          status.setRollbackOnly();
        });

    assertThat(client.getScheduledExecution(instanceOf(request))).isEmpty();
    assertThat(localChecks()).isZero();
    assertThat(wakeUpsSoFar(otherServerInstance)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep a queued probe's inputs and priority, check nothing and wake no other server"
          + " instance when the transaction in which playback replaces them rolls back")
  void shouldKeepAQueuedProbeAndWakeNoInstanceWhenThePlaybackReplacementRollsBack()
      throws Exception {
    var stale = requestFor(createMediaFile());
    queue(
        QueuedProbe.builder()
            .request(stale)
            .priority(Priority.LOW)
            .executionTime(checkClock.instant())
            .build());
    var playbackRequests = playbackRequests();
    var otherServerInstance = otherServerInstance();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(status -> {
          playbackRequests.requestAheadOfQueuedProbes(withNewInputs(stale));
          status.setRollbackOnly();
        });

    assertThat(client.getScheduledExecution(instanceOf(stale)))
        .hasValueSatisfying(pending -> assertThat(pending.getData()).isEqualTo(stale));
    assertThat(pendingPriority(stale)).isEqualTo(Priority.LOW);
    assertThat(localChecks()).isZero();
    assertThat(wakeUpsSoFar(otherServerInstance)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should check once and wake the other server instances once when playback requests a probe"
          + " that is not queued")
  void shouldCheckOnceAndWakeTheOtherServerInstancesOnceWhenPlaybackRequestsANewProbe()
      throws Exception {
    var request = requestFor(createMediaFile());

    requestForPlayback(request);

    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUps()).isEqualTo(1);
    assertThat(timers.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should store the new inputs at high priority, check once and wake the other server"
          + " instances once after the commit when playback replaces the inputs of a queued"
          + " background probe")
  void shouldStoreNewInputsAtHighPriorityCheckAndWakeAfterTheCommitWhenPlaybackReplacesThem()
      throws Exception {
    var stale = requestFor(createMediaFile());
    queue(
        QueuedProbe.builder()
            .request(stale)
            .priority(Priority.LOW)
            .executionTime(checkClock.instant())
            .build());
    var replacement = withNewInputs(stale);
    var playbackRequests = playbackRequests();
    var otherServerInstance = otherServerInstance();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> {
          playbackRequests.requestAheadOfQueuedProbes(replacement);
          assertThat(client.getScheduledExecution(instanceOf(stale)))
              .as("The inputs that another connection reads before the commit")
              .hasValueSatisfying(pending -> assertThat(pending.getData()).isEqualTo(stale));
          assertThat(wakeUpsSoFar(otherServerInstance)).as("Wake-ups before the commit").isEmpty();
        });

    assertThat(client.getScheduledExecution(instanceOf(stale)))
        .hasValueSatisfying(pending -> assertThat(pending.getData()).isEqualTo(replacement));
    assertThat(pendingPriority(stale)).isEqualTo(Priority.HIGH);
    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUpsSoFar(otherServerInstance)).hasSize(1);
    assertThat(timers.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should check once and wake no other server instance when playback requests a probe already"
          + " queued at high priority")
  void shouldCheckOnceAndWakeNoOtherServerInstanceWhenPlaybackRequestsAProbeQueuedAtHighPriority()
      throws Exception {
    var request = requestFor(createMediaFile());
    queue(
        QueuedProbe.builder()
            .request(request)
            .priority(Priority.HIGH)
            .executionTime(checkClock.instant())
            .build());

    requestForPlayback(request);

    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUps()).isZero();
    assertThat(timers.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should check once and wake the other server instances once when playback raises a due"
          + " background probe")
  void shouldCheckOnceAndWakeTheOtherServerInstancesOnceWhenPlaybackRaisesADueBackgroundProbe()
      throws Exception {
    var request = requestFor(createMediaFile());
    queue(
        QueuedProbe.builder()
            .request(request)
            .priority(Priority.LOW)
            .executionTime(checkClock.instant())
            .build());

    requestForPlayback(request);

    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUps()).isEqualTo(1);
    assertThat(timers.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should check at once and wake the other server instances only at the retry when playback"
          + " replaces the inputs of a probe waiting for its retry")
  void shouldWakeTheOtherServerInstancesOnlyAtTheRetryWhenPlaybackReplacesAProbeWaitingForIt()
      throws Exception {
    var stale = requestFor(createMediaFile());
    var retryAt = checkClock.instant().plus(Duration.ofMinutes(5));
    queue(
        QueuedProbe.builder().request(stale).priority(Priority.LOW).executionTime(retryAt).build());

    requestForPlayback(withNewInputs(stale));

    assertThat(localChecks()).isEqualTo(1);
    assertThat(wakeUps()).isZero();
    assertThat(timers.pendingStartTimes()).containsExactly(retryAt);
    checkClock.advance(Duration.ofMinutes(5));
    timers.runTasksDueAt(checkClock.instant());
    assertThat(wakeUps()).isEqualTo(1);
  }

  // The retry comes due as the listener sets its timer, before playback's commit callback runs.
  @Test
  @DisplayName(
      "Should check at once when a retry whose inputs playback replaces comes due between the"
          + " commit's callbacks")
  void shouldCheckAtOnceWhenAReplacedRetryComesDueBetweenTheCommitsCallbacks() throws Exception {
    var stale = requestFor(createMediaFile());
    var retryAt = checkClock.instant().plusMillis(1);
    queue(
        QueuedProbe.builder().request(stale).priority(Priority.LOW).executionTime(retryAt).build());
    timersComeDueWhenSet.set(true);

    requestForPlayback(withNewInputs(stale));

    assertThat(localChecks()).as("Checks before the retry's timer runs").isEqualTo(1);
    assertThat(wakeUps()).as("Wake-ups before the retry's timer runs").isZero();
    assertThat(timers.pendingStartTimes()).containsExactly(retryAt);
  }

  // The retry comes due while the request's transaction commits, so the listener checks for it too.
  @Test
  @DisplayName(
      "Should check at once and wake the other server instances once when a retry whose inputs"
          + " playback replaces comes due before the commit")
  void shouldCheckAtOnceAndWakeOnceWhenAReplacedRetryComesDueBeforeTheCommit() throws Exception {
    var stale = requestFor(createMediaFile());
    queue(
        QueuedProbe.builder()
            .request(stale)
            .priority(Priority.LOW)
            .executionTime(checkClock.instant().plusMillis(1))
            .build());
    var playbackRequests = playbackRequests();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> {
          playbackRequests.requestAheadOfQueuedProbes(withNewInputs(stale));
          assertThat(localChecks()).as("Checks before the commit").isZero();
          checkClock.advance(Duration.ofMillis(1));
        });

    assertThat(localChecks()).as("The listener's check and playback's check").isEqualTo(2);
    assertThat(wakeUps()).isEqualTo(1);
    assertThat(timers.pendingTaskCount()).as("Checks that wait for the next second").isZero();
  }

  @Test
  @DisplayName(
      "Should run the probe that playback requests during its running attempt before queued probes"
          + " when the probe runs again")
  void shouldRunTheProbeThatPlaybackRequestsDuringItsRunningAttemptBeforeQueuedProbes()
      throws Exception {
    var running = requestFor(createMediaFile());
    var queued = requestFor(createMediaFile());
    var probing = new CountDownLatch(1);
    var release = new CompletableFuture<Void>();
    producer.runDuringProbe(() -> {
      probing.countDown();
      release.orTimeout(15, TimeUnit.SECONDS).join();
    });
    scheduling.request(running);
    startScheduler();
    assertThat(probing.await(15, TimeUnit.SECONDS)).isTrue();
    scheduling.request(queued);

    scheduling.requestAheadOfQueuedProbes(
        running.toBuilder()
            .snapshot(new SourceFileSnapshot(running.snapshot().size() + 1, Instant.EPOCH))
            .build());
    release.complete(null);

    assertThat(completedInstances.poll(15, TimeUnit.SECONDS))
        .isEqualTo(running.mediaFileId().toString());
    assertThat(completedInstances.poll(15, TimeUnit.SECONDS))
        .isEqualTo(running.mediaFileId().toString());
  }

  @Test
  @DisplayName("Should keep a quiet period when discovery requests the same inputs again")
  void shouldKeepAQuietPeriodWhenDiscoveryRequestsTheSameInputsAgain() throws IOException {
    var request = requestFor(createMediaFile());
    scheduling.request(request);
    var quietUntil = delay(request, 0);

    scheduling.requestRetryingFailure(request);

    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(
            pending -> assertThat(pending.getExecutionTime()).isEqualTo(quietUntil));
  }

  @Test
  @DisplayName("Should reschedule with backoff when the producer fails transiently")
  void shouldRescheduleWithBackoffWhenTheProducerFailsTransiently() throws Exception {
    var file = createMediaFile();
    var request = requestFor(file);
    producer.failWith(
        new ProbeExecutionException(ItemFailureReason.TEMPORARY, "no worker connected"));
    var requestedAt = Instant.now();
    scheduling.request(request);

    startScheduler();

    assertThat(firstExecutionFinished.await(15, TimeUnit.SECONDS)).isTrue();
    assertThat(client.getScheduledExecution(instanceOf(request)))
        .hasValueSatisfying(execution -> {
          assertThat(execution.getConsecutiveFailures()).isEqualTo(1);
          assertThat(execution.isPicked()).isFalse();
          assertThat(execution.getExecutionTime()).isAfterOrEqualTo(requestedAt.plusSeconds(4));
        });
    assertThat(reader.find(file.getId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should wait a quiet period with the observed snapshot when the source changed before"
          + " execution")
  void shouldWaitAQuietPeriodWithTheObservedSnapshotWhenTheSourceChangedBeforeExecution()
      throws Exception {
    var file = createMediaFile();
    var original = requestFor(file);
    scheduling.request(original);
    Files.write(FilepathCodec.decode(file.getFilepathUri()), new byte[] {4, 5, 6, 7, 8});
    var changed = requestFor(file);
    var observedAt = Instant.now();

    startScheduler();

    assertThat(firstExecutionFinished.await(15, TimeUnit.SECONDS)).isTrue();
    assertThat(client.getScheduledExecution(instanceOf(original)))
        .hasValueSatisfying(retry -> {
          assertThat(retry.getData()).isEqualTo(changed);
          assertThat(retry.isPicked()).isFalse();
          assertThat(retry.getExecutionTime())
              .isAfterOrEqualTo(
                  observedAt.plusSeconds(watcherProperties.stabilizationPeriodSeconds()));
        });
    assertThat(producer.probeCount()).isZero();
    assertThat(reader.find(file.getId())).isEmpty();
  }

  // One thread caps the claim, which db-scheduler's own lock-and-fetch can exceed. No timed poll
  // runs: it reads the time before counting executions in progress, so it can claim a retry that
  // was rescheduled after that time.
  private void startScheduler() {
    scheduler =
        ProbeSchedulerStarter.fromContext(applicationContext).toBuilder()
            .threads(1)
            .pollingInterval(Duration.ofHours(1))
            .build()
            .start(
                probeExecution,
                new AbstractSchedulerListener() {
                  @Override
                  public void onExecutionComplete(ExecutionComplete executionComplete) {
                    completedInstances.add(executionComplete.getExecution().taskInstance.getId());
                    firstExecutionFinished.countDown();
                  }
                },
                Clock.systemUTC())
            .scheduler();
  }

  private MediaFile createMediaFile() throws IOException {
    var source = Files.createTempFile(tempDir, "probe", ".mkv");
    Files.write(source, new byte[] {1, 2, 3});
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var file =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename(source.getFileName().toString())
                .filepathUri(FilepathCodec.encode(source))
                .size(3)
                .build());
    createdFiles.add(file);
    return file;
  }

  private void saveFailure(ProbeTaskRequest request) {
    assertThat(
            outcomes.trySaveProbeFailure(
                request.mediaFileId(),
                request.inputs(),
                ProbeAttemptFailure.builder()
                    .reason(ItemFailureReason.SOURCE_INACCESSIBLE)
                    .detail("Worker could not read the source")
                    .failedAt(Instant.now())
                    .build()))
        .isTrue();
  }

  private Instant delay(ProbeTaskRequest request, int consecutiveFailures) {
    return ScheduledProbeTasks.delay(dsl, request.mediaFileId(), consecutiveFailures);
  }

  // Another client stores the probe, so this server instance's listener does not hear of it.
  private void queue(QueuedProbe queued) {
    var request = queued.request();
    var instance =
        task.instanceBuilder(request.mediaFileId().toString())
            .data(request)
            .priority(queued.priority())
            .build();
    assertThat(outcomes.trySaveProbeRequest(request.mediaFileId(), request.inputs())).isTrue();
    assertThat(
            SchedulerClient.Builder.create(dataSource, task)
                .serializer(probeTaskSerializer)
                .enablePriority()
                .build()
                .scheduleIfNotExists(instance, queued.executionTime()))
        .isTrue();
  }

  @Builder
  private record QueuedProbe(ProbeTaskRequest request, int priority, Instant executionTime) {}

  private static ProbeTaskRequest withNewInputs(ProbeTaskRequest request) {
    return request.toBuilder()
        .snapshot(new SourceFileSnapshot(request.snapshot().size() + 1, Instant.EPOCH))
        .build();
  }

  private void requestForPlayback(ProbeTaskRequest request) {
    var playbackRequests = playbackRequests();

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(_ -> playbackRequests.requestAheadOfQueuedProbes(request));
  }

  // The scheduler is never started: its listener hears of stored probes, and each check this
  // server instance runs counts as a query by its cause. It writes as the application's does.
  private SchedulerProbeTaskRequests playbackRequests() {
    nats = new NatsMessaging(new NatsProperties(NATS.url()));
    var checks =
        SchedulerChecks.builder()
            .clock(checkClock)
            .taskScheduler(timers)
            .meterRegistry(checkMeters)
            .serverInstance(new ServerInstance())
            .nats(Optional.of(nats))
            .build();
    var subscriptionsBefore = NATS.subscriptionsOn(WAKE_UPS);
    nats.start();
    // NATS messaging subscribes to wake-ups once it has connected.
    await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> NATS.subscriptionsOn(WAKE_UPS) > subscriptionsBefore);
    checks.register(
        ServerScheduler.PROBE,
        () -> {
          checks.countCheck(ServerScheduler.PROBE);
          return true;
        });
    scheduler =
        Scheduler.create(schedulerOverrides.dataSource().orElseThrow(), task)
            .serializer(probeTaskSerializer)
            .enablePriority()
            .addSchedulerListener(checks.listener(ServerScheduler.PROBE))
            .build();
    return SchedulerProbeTaskRequests.builder()
        .client(scheduler)
        .task(task)
        .outcomes(outcomes)
        .priorities(priorities)
        .checks(checks)
        .clock(checkClock)
        .build();
  }

  private NatsTraffic<SchedulerWakeUp> otherServerInstance() throws InterruptedException {
    peer = NATS.connect();
    return NatsTraffic.listen(
        peer,
        "streamarr.scheduler.wake." + ServerScheduler.PROBE.schedulerName(),
        SchedulerWakeUp.parser());
  }

  // The sender publishes the marker after every wake-up it sent, and NATS keeps their order. Server
  // instances ignore a wake-up for a scheduler they do not know.
  private List<SchedulerWakeUp> wakeUpsSoFar(NatsTraffic<SchedulerWakeUp> otherServerInstance) {
    var marker =
        SchedulerWakeUp.newBuilder()
            .setServerInstanceId(UUID.randomUUID().toString())
            .setScheduler("marker")
            .build();
    nats.publish(NatsSubject.schedulerWakeUps(ServerScheduler.PROBE.schedulerName()), marker);
    try {
      var received = otherServerInstance.through(marker);
      return received.subList(0, received.size() - 1);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private int pendingPriority(ProbeTaskRequest request) {
    return dsl.select(DSL.field(DSL.name("priority"), Integer.class))
        .from(DSL.table("scheduled_tasks"))
        .where(DSL.field(DSL.name("task_instance")).eq(request.mediaFileId().toString()))
        .fetchSingle()
        .value1();
  }

  private double localChecks() {
    return probeCount(checkMeters.find("streamarr.scheduler.checks").tag("cause", "local"));
  }

  private double wakeUps() {
    return probeCount(checkMeters.find("streamarr.scheduler.wake_up_send_attempts"));
  }

  private static double probeCount(Search search) {
    var counter = search.tag("scheduler", ServerScheduler.PROBE.schedulerName()).counter();
    return counter == null ? 0 : counter.count();
  }

  private static TaskInstanceId instanceOf(ProbeTaskRequest request) {
    return TaskInstanceId.of(MediaProbeTask.NAME, request.mediaFileId().toString());
  }
}
