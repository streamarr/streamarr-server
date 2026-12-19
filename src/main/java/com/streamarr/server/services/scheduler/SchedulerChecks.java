package com.streamarr.server.services.scheduler;

import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Prompts this server instance's schedulers to check PostgreSQL for due work, and wakes the other
 * server instances through NATS. A first request checks a scheduler at once; while more requests
 * arrive, the scheduler is checked at most once per second. Wake-ups follow the same rule.
 */
@Component
public class SchedulerChecks {

  private static final Duration SPACING = Duration.ofSeconds(1);
  private static final String CHECKS_METRIC = "streamarr.scheduler.checks";
  private static final String WAKE_UPS_SENT_METRIC = "streamarr.scheduler.wake_ups_sent";
  private static final String WAKE_UPS_RECEIVED_METRIC = "streamarr.scheduler.wake_ups_received";
  private static final String SCHEDULER_TAG = "scheduler";

  private final Clock clock;
  private final TaskScheduler taskScheduler;
  private final MeterRegistry meterRegistry;
  private final ServerInstance serverInstance;
  private final Optional<NatsMessaging> nats;
  private final Map<ServerScheduler, Checked> checked = new EnumMap<>(ServerScheduler.class);

  @Builder
  public SchedulerChecks(
      @NonNull Clock clock,
      @NonNull TaskScheduler taskScheduler,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ServerInstance serverInstance,
      @NonNull Optional<NatsMessaging> nats) {
    this.clock = clock;
    this.taskScheduler = taskScheduler;
    this.meterRegistry = meterRegistry;
    this.serverInstance = serverInstance;
    this.nats = nats;
    for (var scheduler : ServerScheduler.values()) {
      checked.put(scheduler, new Checked());
    }

    nats.ifPresent(messaging -> {
      messaging.subscribe(NatsSubject.SCHEDULER_WAKE_UPS, this::receive);
      messaging.whenReconnected(() -> checkEveryScheduler(Cause.OUTAGE));
    });
  }

  /** Lets this server instance check the scheduler, in place of the check registered before. */
  public void register(@NonNull ServerScheduler scheduler, @NonNull Runnable check) {
    checked.get(scheduler).check = check;
  }

  /** The listener through which a scheduler reports the work it stores. */
  public SchedulerListener listener(@NonNull ServerScheduler scheduler) {
    return new AbstractSchedulerListener() {
      @Override
      public void onExecutionScheduled(TaskInstanceId taskInstanceId, Instant executionTime) {
        scheduled(scheduler, executionTime);
      }
    };
  }

  /**
   * Checks the scheduler, if it claims by worker capacity, once one of its executions has ended and
   * its thread no longer counts as running.
   */
  public void executionEnded(@NonNull ServerScheduler scheduler) {
    if (scheduler.usesWorkerCapacity()) {
      checked.get(scheduler).checks.request(Cause.CAPACITY);
    }
  }

  /**
   * Once the caller's transaction commits, checks the scheduler and wakes the other server
   * instances if the stored work is due. Work due later sets a timer that does both when the work
   * comes due.
   */
  public void scheduled(@NonNull ServerScheduler scheduler, @NonNull Instant executionTime) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      stored(scheduler, executionTime);
      return;
    }

    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            stored(scheduler, executionTime);
          }
        });
  }

  /**
   * Wakes the other server instances for an execution that a shutdown released, unless a wake-up
   * for the scheduler went out within the last second. It sets no timer: the peers poll for it.
   */
  public void released(@NonNull ServerScheduler scheduler) {
    checked.get(scheduler).wakeUps.runIfDue(scheduler);
  }

  /**
   * Counts a query of the scheduler for due work: by the cause of the latest prompt that no query
   * answered yet, or as a poll.
   */
  public void countCheck(@NonNull ServerScheduler scheduler) {
    var cause = Optional.ofNullable(checked.get(scheduler).unanswered.getAndSet(null));
    count(scheduler, cause.orElse(Cause.POLL));
  }

  @EventListener
  public void onWorkerCapacityGranted(WorkerCapacityGrantedEvent event) {
    event.kinds().stream()
        .map(SchedulerChecks::claimingBy)
        .forEach(scheduler -> checked.get(scheduler).checks.request(Cause.CAPACITY));
  }

  // A server instance without NATS receives no wake-ups at any time, so it checks only as usual.
  @Scheduled(fixedRate = 1, timeUnit = TimeUnit.SECONDS)
  public void checkEverySchedulerWhileNatsIsDisconnected() {
    if (nats.map(NatsMessaging::isConnected).orElse(true)) {
      return;
    }

    checkEveryScheduler(Cause.OUTAGE);
  }

  private static ServerScheduler claimingBy(WorkerCapacityGrantedEvent.Kind kind) {
    return switch (kind) {
      case PROBE -> ServerScheduler.PROBE;
      case KEYFRAME_PACKET_SCAN -> ServerScheduler.KEYFRAME_AND_BITRATE_SCAN;
      case SUBTITLE_EXTRACTION -> ServerScheduler.SUBTITLE_EXTRACTION;
    };
  }

  private void stored(ServerScheduler scheduler, Instant executionTime) {
    if (executionTime.isAfter(clock.instant())) {
      runAt(() -> due(scheduler, Cause.TIMER), executionTime);
      return;
    }

    due(scheduler, Cause.LOCAL);
  }

  private void due(ServerScheduler scheduler, Cause cause) {
    var state = checked.get(scheduler);
    state.checks.request(cause);
    state.wakeUps.request(scheduler);
  }

  private void checkEveryScheduler(Cause cause) {
    checked.values().forEach(state -> state.checks.request(cause));
  }

  private void receive(SchedulerWakeUp wakeUp) {
    if (serverInstance.isSelf(wakeUp.getServerInstanceId())) {
      return;
    }

    ServerScheduler.named(wakeUp.getScheduler())
        .ifPresent(scheduler -> {
          meterRegistry
              .counter(WAKE_UPS_RECEIVED_METRIC, SCHEDULER_TAG, scheduler.schedulerName())
              .increment();
          checked.get(scheduler).checks.request(Cause.WAKE);
        });
  }

  private void wakeOtherInstances(ServerScheduler scheduler) {
    var connected = nats.filter(NatsMessaging::isConnected);
    if (connected.isEmpty()) {
      return;
    }

    var published =
        connected
            .get()
            .publish(
                NatsSubject.schedulerWakeUps(scheduler.schedulerName()),
                SchedulerWakeUp.newBuilder()
                    .setServerInstanceId(serverInstance.id().toString())
                    .setScheduler(scheduler.schedulerName())
                    .build());
    if (!published) {
      return;
    }

    meterRegistry
        .counter(WAKE_UPS_SENT_METRIC, SCHEDULER_TAG, scheduler.schedulerName())
        .increment();
  }

  // A closed task scheduler rejects the task, which then runs at once instead of failing the
  // caller,
  // such as an execution's completion.
  private void runAt(Runnable task, Instant at) {
    try {
      taskScheduler.schedule(task, at);
    } catch (TaskRejectedException _) {
      task.run();
    }
  }

  private void count(ServerScheduler scheduler, Cause cause) {
    meterRegistry
        .counter(CHECKS_METRIC, SCHEDULER_TAG, scheduler.schedulerName(), "cause", cause.tag())
        .increment();
  }

  private enum Cause {
    POLL,
    WAKE,
    TIMER,
    CAPACITY,
    LOCAL,
    OUTAGE;

    private String tag() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private final class Checked {

    // Prompts that reach the scheduler during a query lead to one more query, counted once.
    private final AtomicReference<Cause> unanswered = new AtomicReference<>();
    private final OncePerSecond<Cause> checks = new OncePerSecond<>(this::check);
    private final OncePerSecond<ServerScheduler> wakeUps =
        new OncePerSecond<>(SchedulerChecks.this::wakeOtherInstances);
    private volatile Runnable check = () -> {};

    private void check(Cause cause) {
      unanswered.set(cause);
      check.run();
    }
  }

  /**
   * Runs the action at once for a first request. A request within a second of the last run waits
   * for the second to end, and the requests that arrive while one waits join it.
   */
  private final class OncePerSecond<T> {

    private final Consumer<T> action;
    // Both guarded by this monitor.
    private Instant lastRun = Instant.MIN;
    private boolean waiting;

    private OncePerSecond(Consumer<T> action) {
      this.action = action;
    }

    private void request(T value) {
      Instant now;
      Instant at;
      synchronized (this) {
        if (waiting) {
          return;
        }

        waiting = true;
        now = clock.instant();
        at = earliestRun(now);
      }

      if (at.isAfter(now)) {
        runAt(() -> run(value), at);
        return;
      }

      run(value);
    }

    // A run waiting for its second will go out within that second, so it covers this request.
    private void runIfDue(T value) {
      synchronized (this) {
        var now = clock.instant();
        if (waiting || earliestRun(now).isAfter(now)) {
          return;
        }

        lastRun = now;
      }

      action.accept(value);
    }

    // A clock set back waits no longer than one second.
    private Instant earliestRun(Instant now) {
      var earliest = lastRun.plus(SPACING);
      if (!earliest.isAfter(now)) {
        return now;
      }

      var latest = now.plus(SPACING);
      return earliest.isBefore(latest) ? earliest : latest;
    }

    private void run(T value) {
      synchronized (this) {
        waiting = false;
        lastRun = clock.instant();
      }

      action.accept(value);
    }
  }
}
