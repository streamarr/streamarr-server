package com.streamarr.server.services.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fakes.CountingSleeper;
import com.streamarr.server.fakes.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Result wait")
class ResultWaitTest {

  private static final Duration CHECK_INTERVAL = Duration.ofSeconds(2);
  private static final Duration FULL_CHECK_INTERVAL = Duration.ofSeconds(30);

  private final MutableClock clock = new MutableClock();
  private final CountingSleeper sleeper = new CountingSleeper(clock);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final ResultEvents<String> events = new ResultEvents<>(meterRegistry, "test");
  private final Set<String> stored = ConcurrentHashMap.newKeySet();
  private final List<Set<String>> namedReads = new CopyOnWriteArrayList<>();
  private volatile Consumer<Set<String>> duringNamedRead = _ -> {};
  private volatile Runnable duringFirstFullRead = () -> {};

  @Test
  @DisplayName("Should read only the named result at once when an event names a pending result")
  void shouldReadOnlyTheNamedResultAtOnceWhenAnEventNamesAPendingResult() throws Exception {
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        stored.add("second");
        storeAndSignal("first");
      }
    });

    var stillPending = waitFor("first", "second").await();

    assertThat(namedReads).containsExactly(Set.of("first"));
    assertThat(stillPending).isEmpty();
    assertThat(reads("event")).isOne();
    assertThat(reads("full")).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should read the results that further events name together one check interval later when"
          + " events keep arriving")
  void
      shouldReadTheResultsThatFurtherEventsNameTogetherOneCheckIntervalLaterWhenEventsKeepArriving()
          throws Exception {
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        storeAndSignal("first");
      }
    });
    duringNamedRead =
        read -> {
          if (read.contains("first")) {
            storeAndSignal("second");
            storeAndSignal("third");
          }
        };

    waitFor("first", "second", "third").await();

    assertThat(namedReads).containsExactly(Set.of("first"), Set.of("second", "third"));
    assertThat(sleeper.sleeps()).containsExactly(CHECK_INTERVAL, CHECK_INTERVAL);
  }

  @Test
  @DisplayName(
      "Should read all pending results once more when a named read leaves no key pending and keys"
          + " can join the wait")
  void shouldReadAllPendingResultsOnceMoreWhenANamedReadLeavesNoKeyPendingAndKeysCanJoinTheWait()
      throws Exception {
    var joined = ConcurrentHashMap.<String>newKeySet();
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        joined.add("second");
        storeAndSignal("first");
      }

      if (sleeps == 2) {
        storeAndSignal("second");
      }
    });
    var wait =
        builderFor("first")
            .readAll(pending -> {
              var all = new HashSet<>(pending);
              all.addAll(joined);
              return stillPending(all);
            })
            .keysCanJoin(true)
            .build();

    var stillPending = wait.await();

    assertThat(stillPending).isEmpty();
    assertThat(namedReads).containsExactly(Set.of("first"), Set.of("second"));
    assertThat(reads("full")).isEqualTo(3);
  }

  @Test
  @DisplayName("Should keep waiting for a result when the event names a result still pending")
  void shouldKeepWaitingForAResultWhenTheEventNamesAResultStillPending() throws Exception {
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        events.signal("first");
      }

      if (sleeps == 2) {
        storeAndSignal("first");
      }
    });

    waitFor("first").await();

    assertThat(namedReads).containsExactly(Set.of("first"), Set.of("first"));
    assertThat(sleeper.sleeps()).hasSize(2);
  }

  @Test
  @DisplayName("Should find the result at the next check of all results when no event names it")
  void shouldFindTheResultAtTheNextCheckOfAllResultsWhenNoEventNamesIt() throws Exception {
    sleeper.onSleep(_ -> stored.add("first"));

    waitFor("first").await();

    assertThat(totalSlept()).isEqualTo(FULL_CHECK_INTERVAL);
    assertThat(reads("full")).isEqualTo(2);
    assertThat(reads("event")).isZero();
  }

  @Test
  @DisplayName(
      "Should not read a named result again when the check of all pending results that follows the"
          + " event read it")
  void shouldNotReadANamedResultAgainWhenTheCheckOfAllPendingResultsThatFollowsTheEventReadIt()
      throws Exception {
    sleeper.onSleep(_ -> {
      if (totalSlept().equals(FULL_CHECK_INTERVAL)) {
        events.signal("first");
      }

      if (totalSlept().equals(FULL_CHECK_INTERVAL.plus(CHECK_INTERVAL))) {
        storeAndSignal("first");
      }
    });

    waitFor("first").await();

    assertThat(namedReads).containsExactly(Set.of("first"));
    assertThat(reads("full")).isEqualTo(2);
  }

  @Test
  @DisplayName("Should read all pending results at once when the wait is woken")
  void shouldReadAllPendingResultsAtOnceWhenTheWaitIsWoken() throws Exception {
    sleeper.onSleep(_ -> {
      stored.add("first");
      events.wakeAll();
    });

    waitFor("first").await();

    assertThat(sleeper.sleeps()).containsExactly(CHECK_INTERVAL);
    assertThat(reads("full")).isEqualTo(2);
  }

  @Test
  @DisplayName(
      "Should end the wait at once with an interrupt when the shutdown begins and the wait ends at"
          + " the shutdown")
  void shouldEndTheWaitAtOnceWithAnInterruptWhenTheShutdownBeginsAndTheWaitEndsAtTheShutdown() {
    sleeper.onSleep(sleeps -> {
      assertThat(sleeps).as("sleeps after the shutdown began").isOne();
      events.beginShutdown();
    });
    var wait = builderFor("first").endsAtShutdown(true).build();

    assertThatThrownBy(wait::await).isInstanceOf(InterruptedException.class);
    assertThat(sleeper.sleeps()).containsExactly(CHECK_INTERVAL);
  }

  @Test
  @DisplayName(
      "Should end the wait with an interrupt without reading when the shutdown begins and the next"
          + " read would fail")
  void shouldEndTheWaitWithAnInterruptWithoutReadingWhenTheShutdownBeginsAndTheNextReadWouldFail() {
    sleeper.onSleep(_ -> events.beginShutdown());
    var wait =
        builderFor("first")
            .readAll(pending -> {
              if (events.isShuttingDown()) {
                throw new IllegalStateException("The database is closed");
              }

              return pending;
            })
            .endsAtShutdown(true)
            .build();

    assertThatThrownBy(wait::await).isInstanceOf(InterruptedException.class);
    assertThat(reads("full")).isOne();
  }

  @Test
  @DisplayName(
      "Should end the wait with an interrupt without looking up its end when the shutdown begins"
          + " during a read that leaves a result pending")
  void
      shouldEndTheWaitWithAnInterruptWithoutLookingUpItsEndWhenTheShutdownBeginsDuringAReadThatLeavesAResultPending() {
    var endLookups = new AtomicInteger();
    duringFirstFullRead = events::beginShutdown;
    var wait =
        builderFor("first")
            .ended(() -> {
              endLookups.incrementAndGet();
              return false;
            })
            .endsAtShutdown(true)
            .build();

    assertThatThrownBy(wait::await).isInstanceOf(InterruptedException.class);
    assertThat(endLookups).hasValue(0);
  }

  @Test
  @DisplayName(
      "Should end the wait with an interrupt instead of its result when the shutdown begins during"
          + " the read that leaves no result pending")
  void
      shouldEndTheWaitWithAnInterruptInsteadOfItsResultWhenTheShutdownBeginsDuringTheReadThatLeavesNoResultPending() {
    stored.add("first");
    duringFirstFullRead = events::beginShutdown;
    var wait = builderFor("first").endsAtShutdown(true).build();

    assertThatThrownBy(wait::await).isInstanceOf(InterruptedException.class);
    assertThat(reads("full")).isOne();
  }

  @Test
  @DisplayName(
      "Should end the wait with an interrupt without reading when the wait listens after the"
          + " shutdown began")
  void shouldEndTheWaitWithAnInterruptWithoutReadingWhenTheWaitListensAfterTheShutdownBegan() {
    events.beginShutdown();
    var wait = builderFor("first").endsAtShutdown(true).build();

    assertThatThrownBy(wait::await).isInstanceOf(InterruptedException.class);
    assertThat(sleeper.sleeps()).isEmpty();
    assertThat(reads("full")).isZero();
  }

  @Test
  @DisplayName(
      "Should read all pending results at once and then at every check when the wait does not end"
          + " at the shutdown")
  void shouldReadAllPendingResultsAtOnceAndThenAtEveryCheckWhenTheWaitDoesNotEndAtTheShutdown()
      throws Exception {
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        events.beginShutdown();
      }

      if (sleeps == 2) {
        stored.add("first");
      }
    });

    waitFor("first").await();

    assertThat(sleeper.sleeps()).containsExactly(CHECK_INTERVAL, CHECK_INTERVAL);
    assertThat(reads("full")).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "Should read the end only with all pending results and return the results still pending when"
          + " the end is reached")
  void shouldReadTheEndOnlyWithAllPendingResultsAndReturnTheResultsStillPendingWhenTheEndIsReached()
      throws Exception {
    var endReads = new AtomicInteger();
    var reached = new AtomicBoolean();
    sleeper.onSleep(sleeps -> {
      if (sleeps == 1) {
        reached.set(true);
        events.signal("first");
      }

      if (sleeps == 2) {
        events.wakeAll();
      }
    });

    var stillPending =
        builderFor("first")
            .ended(() -> {
              endReads.incrementAndGet();
              return reached.get();
            })
            .build()
            .await();

    assertThat(stillPending).containsExactly("first");
    assertThat(endReads).hasValue(2);
    assertThat(namedReads).containsExactly(Set.of("first"));
  }

  @Test
  @DisplayName(
      "Should end the wait without sleeping when a result is stored and named after the wait"
          + " listens and during its first read")
  void
      shouldEndTheWaitWithoutSleepingWhenAResultIsStoredAndNamedAfterTheWaitListensAndDuringItsFirstRead()
          throws Exception {
    duringFirstFullRead = () -> storeAndSignal("first");

    waitFor("first").await();

    assertThat(sleeper.sleeps()).isEmpty();
    assertThat(namedReads).containsExactly(Set.of("first"));
  }

  @Test
  @DisplayName("Should end a parked wait at once when another thread names the stored result")
  void shouldEndAParkedWaitAtOnceWhenAnotherThreadNamesTheStoredResult() throws Exception {
    var firstRead = new CountDownLatch(1);
    duringFirstFullRead = firstRead::countDown;
    var wait =
        builderFor("first")
            .clock(Clock.systemUTC())
            .sleeper(Sleeper.parking())
            .checkInterval(Duration.ofHours(1))
            .build();

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var waiting =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return wait.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  throw new IllegalStateException(e);
                }
              },
              executor);
      assertThat(firstRead.await(10, TimeUnit.SECONDS)).isTrue();
      storeAndSignal("first");

      assertThat(waiting.get(10, TimeUnit.SECONDS)).isEmpty();
    }
  }

  private ResultWait<String> waitFor(String... keys) {
    return builderFor(keys).build();
  }

  private ResultWait.ResultWaitBuilder<String> builderFor(String... keys) {
    var firstFullRead = new AtomicBoolean(true);
    return ResultWait.<String>builder()
        .events(events)
        .clock(clock)
        .sleeper(sleeper)
        .checkInterval(CHECK_INTERVAL)
        .pending(Set.of(keys))
        .readAll(pending -> {
          var stillPending = stillPending(pending);
          if (firstFullRead.getAndSet(false)) {
            duringFirstFullRead.run();
          }

          return stillPending;
        })
        .readNamed(named -> {
          namedReads.add(named);
          var stillPending = stillPending(named);
          duringNamedRead.accept(named);
          return stillPending;
        });
  }

  private Set<String> stillPending(Set<String> keys) {
    return keys.stream().filter(key -> !stored.contains(key)).collect(Collectors.toSet());
  }

  private void storeAndSignal(String key) {
    stored.add(key);
    events.signal(key);
  }

  private Duration totalSlept() {
    return sleeper.sleeps().stream().reduce(Duration.ZERO, Duration::plus);
  }

  private double reads(String cause) {
    return meterRegistry
        .get(ResultEvents.READS_METRIC)
        .tag("waiter", "test")
        .tag("cause", cause)
        .counter()
        .count();
  }
}
