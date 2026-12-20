package com.streamarr.server.services.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent.Kind;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Scheduler Checks Integration Tests")
class SchedulerChecksIT {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String WAKE_UPS = "streamarr.scheduler.wake.*";
  private static final TaskInstanceId STORED_PROBE =
      TaskInstanceId.of("media-probe", "stored-media-file");

  private final MutableClock clock = new MutableClock();
  private final FakeTaskScheduler taskScheduler = new FakeTaskScheduler();
  private final ServerInstance serverInstance = new ServerInstance();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final NatsServerContainer server = NatsServerContainer.shared();
  private long subscriptionsBefore;
  private NatsMessaging nats;
  private SchedulerChecks checks;
  private Connection otherProcess;
  private Subscription wakeUps;

  @BeforeEach
  void connect() throws InterruptedException, TimeoutException {
    subscriptionsBefore = server.subscriptionsOn(WAKE_UPS);
    nats = new NatsMessaging(new NatsProperties(server.url()));
    checks =
        SchedulerChecks.builder()
            .clock(clock)
            .taskScheduler(taskScheduler)
            .meterRegistry(meters)
            .serverInstance(serverInstance)
            .nats(Optional.of(nats))
            .build();
    nats.start();
    // NATS messaging subscribes to wake-ups once it has connected.
    await().atMost(BOUND).until(() -> server.subscriptionsOn(WAKE_UPS) > subscriptionsBefore);
    otherProcess = server.connect();
    wakeUps = otherProcess.subscribe("streamarr.scheduler.wake.>");
    otherProcess.flush(BOUND);
  }

  @AfterEach
  void disconnect() throws InterruptedException {
    nats.stop();
    otherProcess.close();
  }

  @Test
  @DisplayName("Should send one wake-up when a shutdown releases two executions within one second")
  void shouldSendOneWakeUpWhenAShutdownReleasesTwoExecutionsWithinOneSecond() throws Exception {
    checks.released(ServerScheduler.PROBE);
    checks.released(ServerScheduler.PROBE);

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
    assertThat(taskScheduler.pendingTaskCount()).isZero();
    assertThat(
            meters
                .get("streamarr.scheduler.wake_up_send_attempts")
                .tag("scheduler", ServerScheduler.PROBE.schedulerName())
                .counter()
                .count())
        .as("Wake-ups handed to the NATS client")
        .isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should send no wake-up and set no timer when a shutdown releases an execution within a"
          + " second of the scheduler's last wake-up")
  void shouldSendNoWakeUpAndSetNoTimerWhenAShutdownReleasesWithinASecondOfTheLastWakeUp()
      throws Exception {
    checks.scheduled(ServerScheduler.PROBE, clock.instant());
    clock.advance(Duration.ofMillis(500));

    checks.released(ServerScheduler.PROBE);

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  // Spring's task scheduler refuses timers once the server stops. The next poll finds the work.
  @Test
  @DisplayName(
      "Should send one wake-up when a shutdown releases an execution and work comes due in the same"
          + " second after timers stop")
  void shouldSendOneWakeUpWhenAReleaseAndDueWorkShareASecondAfterTimersStop() throws Exception {
    taskScheduler.stop();

    checks.released(ServerScheduler.PROBE);
    checks.scheduled(ServerScheduler.PROBE, clock.instant());

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
  }

  @Test
  @DisplayName("Should send no wake-up for work stored for later when timers have stopped")
  void shouldSendNoWakeUpForWorkStoredForLaterWhenTimersHaveStopped() throws Exception {
    taskScheduler.stop();

    checks.scheduled(ServerScheduler.PROBE, clock.instant().plus(Duration.ofMinutes(5)));

    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should wake the other server instances after the commit when a transaction stores work due"
          + " now")
  void shouldWakeTheOtherServerInstancesAfterTheCommitWhenATransactionStoresWorkDueNow()
      throws Exception {
    var listener = checks.listener(ServerScheduler.PROBE);

    new TransactionTemplate(new FakeTransactionManager())
        .executeWithoutResult(_ -> {
          listener.onExecutionScheduled(STORED_PROBE, clock.instant());
          checks.released(ServerScheduler.ARTWORK_PRIMARY);
        });

    assertThat(wakeUpsBefore(ServerScheduler.ARTWORK_BACKGROUND))
        .as("The wake-up goes out after the one sent inside the transaction")
        .containsExactly(
            ServerScheduler.ARTWORK_PRIMARY.schedulerName(), ServerScheduler.PROBE.schedulerName());
  }

  @Test
  @DisplayName(
      "Should send no wake-up when the transaction that stores or reschedules work rolls back")
  void shouldSendNoWakeUpWhenTheTransactionThatStoresOrReschedulesWorkRollsBack() throws Exception {
    var listener = checks.listener(ServerScheduler.PROBE);

    new TransactionTemplate(new FakeTransactionManager())
        .executeWithoutResult(status -> {
          listener.onExecutionScheduled(STORED_PROBE, clock.instant());
          checks.scheduled(ServerScheduler.LIBRARY_OPERATION, clock.instant());
          status.setRollbackOnly();
        });

    assertThat(wakeUpsBefore(ServerScheduler.ARTWORK_BACKGROUND)).isEmpty();
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName("Should send no wake-up when the commit of the transaction that stores work fails")
  void shouldSendNoWakeUpWhenTheCommitOfTheTransactionThatStoresWorkFails() throws Exception {
    var listener = checks.listener(ServerScheduler.PROBE);
    var transactions = new FakeTransactionManager();
    transactions.failNextCommitWith(new TransactionSystemException("The database refused"));
    var transaction = new TransactionTemplate(transactions);

    assertThatThrownBy(() ->
            transaction.executeWithoutResult(_ -> {
              listener.onExecutionScheduled(STORED_PROBE, clock.instant());
              checks.scheduled(ServerScheduler.LIBRARY_OPERATION, clock.instant());
            }))
        .isInstanceOf(TransactionSystemException.class);

    assertThat(wakeUpsBefore(ServerScheduler.ARTWORK_BACKGROUND)).isEmpty();
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should wake the other server instances when work stored for later comes due, and not when"
          + " its transaction commits")
  void shouldWakeTheOtherServerInstancesWhenWorkStoredForLaterComesDueAndNotAtItsCommit()
      throws Exception {
    var dueIn = Duration.ofSeconds(30);
    new TransactionTemplate(new FakeTransactionManager())
        .executeWithoutResult(
            _ -> checks.scheduled(ServerScheduler.PROBE, clock.instant().plus(dueIn)));

    clock.advance(dueIn.minusMillis(1));
    taskScheduler.runTasksDueAt(clock.instant());
    checks.released(ServerScheduler.ARTWORK_PRIMARY);
    clock.advance(Duration.ofMillis(1));
    taskScheduler.runTasksDueAt(clock.instant());

    assertThat(wakeUpsBefore(ServerScheduler.ARTWORK_BACKGROUND))
        .as("Nothing goes out before the work is due")
        .containsExactly(
            ServerScheduler.ARTWORK_PRIMARY.schedulerName(), ServerScheduler.PROBE.schedulerName());
  }

  @Test
  @DisplayName(
      "Should check the scheduler and wake the other server instances at once when work arrives"
          + " within a second of a worker capacity check")
  void shouldCheckAndWakeAtOnceWhenWorkArrivesWithinASecondOfACapacityCheck() throws Exception {
    var prompted = recordPrompts();
    checks.onWorkerCapacityGranted(new WorkerCapacityGrantedEvent(Set.of(Kind.PROBE)));
    clock.advance(Duration.ofMillis(500));

    checks.scheduled(ServerScheduler.PROBE, clock.instant());

    assertThat(prompted)
        .as("The capacity check, then the check for the stored work")
        .containsExactly(ServerScheduler.PROBE, ServerScheduler.PROBE);
    assertThat(wakeUpsBefore(ServerScheduler.LIBRARY_OPERATION))
        .containsExactly(ServerScheduler.PROBE.schedulerName());
    assertThat(taskScheduler.pendingStartTimes())
        .as("Checks and wake-ups that wait for the next second")
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Should check each named scheduler when wake-ups from another server instance name the six"
          + " schedulers")
  void shouldCheckEachNamedSchedulerWhenWakeUpsFromAnotherServerInstanceNameTheSixSchedulers()
      throws Exception {
    var prompted = recordPrompts();

    List.of(
            "probe",
            "artwork-primary",
            "artwork-background",
            "library-operation",
            "keyframe-and-bitrate-scan",
            "subtitle-extraction")
        .forEach(name -> publishWakeUp(UUID.randomUUID().toString(), name));

    assertThat(nextPrompts(prompted, ServerScheduler.values().length))
        .containsExactly(
            ServerScheduler.PROBE,
            ServerScheduler.ARTWORK_PRIMARY,
            ServerScheduler.ARTWORK_BACKGROUND,
            ServerScheduler.LIBRARY_OPERATION,
            ServerScheduler.KEYFRAME_AND_BITRATE_SCAN,
            ServerScheduler.SUBTITLE_EXTRACTION);
  }

  @Test
  @DisplayName(
      "Should check no scheduler when a wake-up comes from this server instance or names an"
          + " unknown scheduler")
  void shouldCheckNoSchedulerWhenAWakeUpComesFromThisServerInstanceOrNamesAnUnknownScheduler()
      throws Exception {
    var prompted = recordPrompts();

    publishWakeUp(serverInstance.id().toString(), "library-operation");
    publishWakeUp(UUID.randomUUID().toString(), "transcode");
    publishWakeUp(UUID.randomUUID().toString(), "artwork-background");

    assertThat(nextPrompts(prompted, 1))
        .as("NATS delivers the wake-ups in order, so the first two were ignored")
        .containsExactly(ServerScheduler.ARTWORK_BACKGROUND);
    assertThat(prompted).isEmpty();
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  // Records each prompt. The clock stands still, so a limited cause prompts each scheduler once.
  private BlockingQueue<ServerScheduler> recordPrompts() {
    var prompted = new LinkedBlockingQueue<ServerScheduler>();
    for (var scheduler : ServerScheduler.values()) {
      checks.register(scheduler, () -> prompted.add(scheduler));
    }

    return prompted;
  }

  private static List<ServerScheduler> nextPrompts(
      BlockingQueue<ServerScheduler> prompted, int count) throws InterruptedException {
    var next = new ArrayList<ServerScheduler>();
    for (var i = 0; i < count; i++) {
      var scheduler = prompted.poll(BOUND.toSeconds(), TimeUnit.SECONDS);
      assertThat(scheduler).as("A prompt within %s", BOUND).isNotNull();
      next.add(scheduler);
    }

    return next;
  }

  private void publishWakeUp(String serverInstanceId, String scheduler) {
    otherProcess.publish(
        "streamarr.scheduler.wake." + scheduler,
        SchedulerWakeUp.newBuilder()
            .setServerInstanceId(serverInstanceId)
            .setScheduler(scheduler)
            .build()
            .toByteArray());
  }

  // The same connection sends the marker last, and NATS keeps one connection's order.
  private List<String> wakeUpsBefore(ServerScheduler marker)
      throws InterruptedException, InvalidProtocolBufferException {
    checks.released(marker);
    var schedulers = new ArrayList<String>();
    while (true) {
      var message = wakeUps.nextMessage(BOUND);
      assertThat(message).as("A wake-up within %s", BOUND).isNotNull();
      var wakeUp = SchedulerWakeUp.parseFrom(message.getData());
      if (!wakeUp.getServerInstanceId().equals(serverInstance.id().toString())) {
        continue;
      }

      if (wakeUp.getScheduler().equals(marker.schedulerName())) {
        return schedulers;
      }

      schedulers.add(wakeUp.getScheduler());
    }
  }
}
