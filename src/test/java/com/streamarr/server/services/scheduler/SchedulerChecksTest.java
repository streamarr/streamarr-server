package com.streamarr.server.services.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.fakes.FakeTaskScheduler;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("UnitTest")
@DisplayName("Scheduler Checks Tests")
class SchedulerChecksTest {

  private static final Duration ONE_SECOND = Duration.ofSeconds(1);
  private static final WorkerCapacityGrantedEvent PROBE_CAPACITY =
      new WorkerCapacityGrantedEvent(Set.of(WorkerCapacityGrantedEvent.Kind.PROBE));

  private final MutableClock clock = new MutableClock();
  private final FakeTaskScheduler taskScheduler = new FakeTaskScheduler();
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final Map<ServerScheduler, AtomicInteger> triggers = new EnumMap<>(ServerScheduler.class);
  private SchedulerChecks checks;

  // Each scheduler queries for due work as soon as a check prompts it, unless a test says
  // otherwise.
  @BeforeEach
  void registerEveryScheduler() {
    checks =
        SchedulerChecks.builder()
            .clock(clock)
            .taskScheduler(taskScheduler)
            .meterRegistry(meterRegistry)
            .serverInstance(new ServerInstance())
            .nats(Optional.empty())
            .build();
    for (var scheduler : ServerScheduler.values()) {
      var count = new AtomicInteger();
      triggers.put(scheduler, count);
      checks.register(scheduler, queryingCheck(checks, scheduler, count));
    }
  }

  @Test
  @DisplayName("Should check the scheduler at once when work it stores is due now")
  void shouldCheckTheSchedulerAtOnceWhenWorkItStoresIsDueNow() {
    checks.scheduled(ServerScheduler.PROBE, clock.instant());

    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(1);
    assertThat(checksBy(ServerScheduler.PROBE, "local")).isEqualTo(1);
    assertThat(triggers.get(ServerScheduler.LIBRARY_OPERATION)).hasValue(0);
  }

  // The capacity check starts the once-per-second limit, so a request that waits for it shows.
  @Test
  @DisplayName(
      "Should check the scheduler at once each time when this instance stores work within a"
          + " second of another check")
  void shouldCheckAtOnceEachTimeWhenThisInstanceStoresWorkWithinASecondOfAnotherCheck() {
    checks.onWorkerCapacityGranted(PROBE_CAPACITY);

    checks.scheduled(ServerScheduler.PROBE, clock.instant());
    checks.checkAfterCommit(ServerScheduler.PROBE);
    checks.checkAfterCommitUnlessDue(ServerScheduler.PROBE, clock.instant().plusSeconds(30));

    assertThat(triggers.get(ServerScheduler.PROBE))
        .as("The capacity check, then one check for each piece of stored work")
        .hasValue(4);
    assertThat(checksBy(ServerScheduler.PROBE, "local")).isEqualTo(3);
  }

  @Test
  @DisplayName("Should check a scheduler at most once per second when capacity keeps freeing up")
  void shouldCheckASchedulerAtMostOncePerSecondWhenCapacityKeepsFreeingUp() {
    for (var index = 0; index < 1_600; index++) {
      checks.onWorkerCapacityGranted(PROBE_CAPACITY);
    }

    assertThat(triggers.get(ServerScheduler.PROBE))
        .as("The first request checks at once")
        .hasValue(1);

    taskScheduler.runTasksDueAt(clock.instant().plus(ONE_SECOND).minusNanos(1));
    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(1);

    clock.advance(ONE_SECOND);
    taskScheduler.runTasksDueAt(clock.instant());
    assertThat(triggers.get(ServerScheduler.PROBE))
        .as("The requests after the first prompt one more check a second later")
        .hasValue(2);
    assertThat(taskScheduler.pendingTaskCount()).isZero();
    assertThat(checksBy(ServerScheduler.PROBE, "capacity")).isEqualTo(2);
  }

  @Test
  @DisplayName("Should check each scheduler by its own rule when work for two schedulers arrives")
  void shouldCheckEachSchedulerByItsOwnRuleWhenWorkForTwoSchedulersArrives() {
    checks.scheduled(ServerScheduler.PROBE, clock.instant());
    checks.scheduled(ServerScheduler.SUBTITLE_EXTRACTION, clock.instant());

    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(1);
    assertThat(triggers.get(ServerScheduler.SUBTITLE_EXTRACTION)).hasValue(1);
  }

  @Test
  @DisplayName("Should check again at once when the second request comes a second after the first")
  void shouldCheckAgainAtOnceWhenTheSecondRequestComesASecondAfterTheFirst() {
    checks.scheduled(ServerScheduler.LIBRARY_OPERATION, clock.instant());
    clock.advance(ONE_SECOND);

    checks.scheduled(ServerScheduler.LIBRARY_OPERATION, clock.instant());

    assertThat(triggers.get(ServerScheduler.LIBRARY_OPERATION)).hasValue(2);
    assertThat(taskScheduler.pendingTaskCount()).isZero();
  }

  @Test
  @DisplayName("Should check the scheduler when work stored for later comes due")
  void shouldCheckTheSchedulerWhenWorkStoredForLaterComesDue() {
    var due = clock.instant().plusSeconds(30);

    checks.scheduled(ServerScheduler.ARTWORK_PRIMARY, due);

    assertThat(triggers.get(ServerScheduler.ARTWORK_PRIMARY)).hasValue(0);
    assertThat(taskScheduler.pendingStartTimes()).containsExactly(due);

    clock.advance(Duration.ofSeconds(30));
    taskScheduler.runTasksDueAt(clock.instant());

    assertThat(triggers.get(ServerScheduler.ARTWORK_PRIMARY)).hasValue(1);
    assertThat(checksBy(ServerScheduler.ARTWORK_PRIMARY, "timer")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should check the scheduler only after the commit when a transaction stores its work")
  void shouldCheckTheSchedulerOnlyAfterTheCommitWhenATransactionStoresItsWork() {
    var triggersInsideTransaction = new AtomicInteger(-1);

    new TransactionTemplate(new FakeTransactionManager())
        .executeWithoutResult(_ -> {
          checks.scheduled(ServerScheduler.PROBE, clock.instant());
          triggersInsideTransaction.set(triggers.get(ServerScheduler.PROBE).get());
        });

    assertThat(triggersInsideTransaction).hasValue(0);
    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(1);
  }

  @Test
  @DisplayName("Should check the scheduler when its listener hears of stored work")
  void shouldCheckTheSchedulerWhenItsListenerHearsOfStoredWork() {
    var listener = checks.listener(ServerScheduler.KEYFRAME_AND_BITRATE_SCAN);

    listener.onExecutionScheduled(instance("keyframe-packet-scan"), clock.instant());

    assertThat(triggers.get(ServerScheduler.KEYFRAME_AND_BITRATE_SCAN)).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should check only a scheduler that claims by worker capacity when one of its executions"
          + " ends")
  void shouldCheckOnlyASchedulerThatClaimsByWorkerCapacityWhenOneOfItsExecutionsEnds() {
    checks.executionEnded(ServerScheduler.PROBE);
    checks.executionEnded(ServerScheduler.ARTWORK_BACKGROUND);

    assertThat(checksBy(ServerScheduler.PROBE, "capacity")).isEqualTo(1);
    assertThat(triggers.get(ServerScheduler.ARTWORK_BACKGROUND))
        .as("Artwork uses no worker capacity")
        .hasValue(0);
  }

  @Test
  @DisplayName(
      "Should check only the scheduler that claims by a kind of capacity when a worker grants that"
          + " kind alone")
  void shouldCheckOnlyTheSchedulerThatClaimsByAKindOfCapacityWhenAWorkerGrantsThatKindAlone() {
    checks.onWorkerCapacityGranted(
        new WorkerCapacityGrantedEvent(
            Set.of(WorkerCapacityGrantedEvent.Kind.SUBTITLE_EXTRACTION)));

    assertThat(triggers)
        .allSatisfy((scheduler, count) ->
            assertThat(count)
                .as(scheduler.schedulerName())
                .hasValue(scheduler == ServerScheduler.SUBTITLE_EXTRACTION ? 1 : 0));
  }

  @Test
  @DisplayName(
      "Should check the probe, scan and subtitle extraction schedulers when a worker grants every"
          + " kind of capacity")
  void shouldCheckTheProbeScanAndSubtitleSchedulersWhenAWorkerGrantsEveryKindOfCapacity() {
    checks.onWorkerCapacityGranted(
        new WorkerCapacityGrantedEvent(EnumSet.allOf(WorkerCapacityGrantedEvent.Kind.class)));

    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(1);
    assertThat(triggers.get(ServerScheduler.KEYFRAME_AND_BITRATE_SCAN)).hasValue(1);
    assertThat(triggers.get(ServerScheduler.SUBTITLE_EXTRACTION)).hasValue(1);
    assertThat(triggers.get(ServerScheduler.LIBRARY_OPERATION)).hasValue(0);
    assertThat(triggers.get(ServerScheduler.ARTWORK_PRIMARY)).hasValue(0);
    assertThat(triggers.get(ServerScheduler.ARTWORK_BACKGROUND)).hasValue(0);
  }

  @Test
  @DisplayName("Should count a check as a poll when no request prompted it")
  void shouldCountACheckAsAPollWhenNoRequestPromptedIt() {
    checks.scheduled(ServerScheduler.PROBE, clock.instant());

    checks.countCheck(ServerScheduler.PROBE);

    assertThat(checksBy(ServerScheduler.PROBE, "local"))
        .as("The query that the request prompted")
        .isEqualTo(1);
    assertThat(checksBy(ServerScheduler.PROBE, "poll"))
        .as("The query that nothing prompted")
        .isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should count the next query as a poll when the scheduler was stopped at the prompt before")
  void shouldCountTheNextQueryAsAPollWhenTheSchedulerWasStoppedAtThePromptBefore() {
    checks.register(ServerScheduler.PROBE, () -> false);
    checks.scheduled(ServerScheduler.PROBE, clock.instant());

    checks.countCheck(ServerScheduler.PROBE);

    assertThat(checksBy(ServerScheduler.PROBE, "local")).isZero();
    assertThat(checksBy(ServerScheduler.PROBE, "poll")).isEqualTo(1);
  }

  // db-scheduler skips the query while every thread is busy, and an ended execution frees one.
  @Test
  @DisplayName(
      "Should prompt the scheduler again and count its next query by the prompt's cause when an"
          + " execution ends before that query")
  void shouldPromptAgainAndCountTheNextQueryByThePromptsCauseWhenAnExecutionEndsBeforeIt() {
    var prompts = triggers.get(ServerScheduler.ARTWORK_BACKGROUND);
    checks.register(ServerScheduler.ARTWORK_BACKGROUND, () -> prompts.incrementAndGet() > 0);
    checks.scheduled(ServerScheduler.ARTWORK_BACKGROUND, clock.instant());

    checks.executionEnded(ServerScheduler.ARTWORK_BACKGROUND);
    checks.countCheck(ServerScheduler.ARTWORK_BACKGROUND);
    checks.executionEnded(ServerScheduler.ARTWORK_BACKGROUND);

    assertThat(prompts).as("The prompt, then once more before its query").hasValue(2);
    assertThat(checksBy(ServerScheduler.ARTWORK_BACKGROUND, "local")).isEqualTo(1);
    assertThat(checksBy(ServerScheduler.ARTWORK_BACKGROUND, "poll")).isZero();
  }

  @Test
  @DisplayName(
      "Should count the next query as a poll when the scheduler has stopped by the time an"
          + " execution ends after a prompt")
  void shouldCountTheNextQueryAsAPollWhenTheSchedulerHasStoppedByTheTimeAnExecutionEnds() {
    var running = new AtomicBoolean(true);
    checks.register(ServerScheduler.ARTWORK_BACKGROUND, running::get);
    checks.scheduled(ServerScheduler.ARTWORK_BACKGROUND, clock.instant());
    running.set(false);

    checks.executionEnded(ServerScheduler.ARTWORK_BACKGROUND);
    checks.countCheck(ServerScheduler.ARTWORK_BACKGROUND);

    assertThat(checksBy(ServerScheduler.ARTWORK_BACKGROUND, "local")).isZero();
    assertThat(checksBy(ServerScheduler.ARTWORK_BACKGROUND, "poll")).isEqualTo(1);
  }

  // The scheduler's due thread was busy with a query, so both prompts lead to one more query.
  @Test
  @DisplayName(
      "Should count one check by the latest cause when two prompts arrive before the scheduler"
          + " queries")
  void shouldCountOneCheckByTheLatestCauseWhenTwoPromptsArriveBeforeTheSchedulerQueries() {
    checks.register(
        ServerScheduler.PROBE, () -> triggers.get(ServerScheduler.PROBE).incrementAndGet() > 0);
    checks.scheduled(ServerScheduler.PROBE, clock.instant());
    clock.advance(ONE_SECOND);
    checks.onWorkerCapacityGranted(
        new WorkerCapacityGrantedEvent(Set.of(WorkerCapacityGrantedEvent.Kind.PROBE)));

    checks.countCheck(ServerScheduler.PROBE);

    assertThat(triggers.get(ServerScheduler.PROBE)).as("Prompts").hasValue(2);
    assertThat(checksBy(ServerScheduler.PROBE, "capacity")).isEqualTo(1);
    assertThat(allChecks(ServerScheduler.PROBE)).as("Queries").isEqualTo(1);
  }

  // Spring's task scheduler refuses timers once the server stops. The next poll finds the work.
  @Test
  @DisplayName(
      "Should drop a later check and check again at once a second later when the timer for the"
          + " later check can no longer start")
  void shouldDropALaterCheckAndCheckAgainASecondLaterWhenItsTimerCanNoLongerStart() {
    checks.onWorkerCapacityGranted(PROBE_CAPACITY);
    taskScheduler.stop();

    checks.onWorkerCapacityGranted(PROBE_CAPACITY);

    assertThat(triggers.get(ServerScheduler.PROBE)).as("The dropped check").hasValue(1);
    clock.advance(ONE_SECOND);
    checks.onWorkerCapacityGranted(PROBE_CAPACITY);
    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(2);
  }

  @Test
  @DisplayName("Should not check for later work when its timer can no longer start")
  void shouldNotCheckForLaterWorkWhenItsTimerCanNoLongerStart() {
    taskScheduler.stop();

    checks.scheduled(ServerScheduler.PROBE, clock.instant().plus(Duration.ofMinutes(5)));

    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(0);
  }

  @Test
  @DisplayName(
      "Should check a scheduler once more a second later when capacity and a timer prompt it"
          + " within one second")
  void shouldCheckASchedulerOnceMoreASecondLaterWhenCapacityAndATimerPromptItWithinOneSecond() {
    checks.scheduled(ServerScheduler.PROBE, clock.instant().plusMillis(400));

    checks.onWorkerCapacityGranted(PROBE_CAPACITY);
    clock.advance(Duration.ofMillis(200));
    checks.onWorkerCapacityGranted(PROBE_CAPACITY);
    clock.advance(Duration.ofMillis(200));
    taskScheduler.runTasksDueAt(clock.instant());

    assertThat(triggers.get(ServerScheduler.PROBE)).as("The first capacity check").hasValue(1);

    clock.advance(Duration.ofMillis(600));
    taskScheduler.runTasksDueAt(clock.instant());
    assertThat(triggers.get(ServerScheduler.PROBE))
        .as("One check for the second capacity prompt and the timer")
        .hasValue(2);

    clock.advance(ONE_SECOND);
    taskScheduler.runTasksDueAt(clock.instant());
    assertThat(triggers.get(ServerScheduler.PROBE)).hasValue(2);
  }

  // The NATS client has no connection to take the wake-up, as before its first connection.
  @Test
  @DisplayName(
      "Should check the scheduler and count no wake-up send attempt when NATS messaging has not"
          + " connected")
  void shouldCheckTheSchedulerAndCountNoWakeUpSendAttemptWhenNatsMessagingHasNotConnected() {
    var unconnected =
        SchedulerChecks.builder()
            .clock(clock)
            .taskScheduler(taskScheduler)
            .meterRegistry(meterRegistry)
            .serverInstance(new ServerInstance())
            .nats(Optional.of(new NatsMessaging(new NatsProperties("nats://localhost:4222"))))
            .build();
    var probeChecks = triggers.get(ServerScheduler.PROBE);
    unconnected.register(
        ServerScheduler.PROBE, queryingCheck(unconnected, ServerScheduler.PROBE, probeChecks));

    unconnected.scheduled(ServerScheduler.PROBE, clock.instant());

    assertThat(probeChecks).hasValue(1);
    assertThat(meterRegistry.find("streamarr.scheduler.wake_up_send_attempts").counter()).isNull();
  }

  private static BooleanSupplier queryingCheck(
      SchedulerChecks checks, ServerScheduler scheduler, AtomicInteger triggers) {
    return () -> {
      triggers.incrementAndGet();
      checks.countCheck(scheduler);
      return true;
    };
  }

  private double allChecks(ServerScheduler scheduler) {
    return meterRegistry
        .find("streamarr.scheduler.checks")
        .tag("scheduler", scheduler.schedulerName())
        .counters()
        .stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private double checksBy(ServerScheduler scheduler, String cause) {
    var counter =
        meterRegistry
            .find("streamarr.scheduler.checks")
            .tag("scheduler", scheduler.schedulerName())
            .tag("cause", cause)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  private static TaskInstance<Void> instance(String taskName) {
    return new TaskInstance<>(taskName, "1", (Void) null);
  }
}
