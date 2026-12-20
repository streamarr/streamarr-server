package com.streamarr.server.services.scheduler;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.streamarr.scheduler.v1.SchedulerWakeUp;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Prompts this server instance's schedulers to check PostgreSQL for due work, and wakes the other
 * server instances through NATS. Work that this instance stores checks its scheduler at once, each
 * time. db-scheduler turns the prompts that arrive during one query into one more query. For
 * wake-ups from other instances, timers and freed capacity, a first request checks a scheduler at
 * once; while more requests arrive, the scheduler is checked at most once per second. Wake-ups to
 * other instances go out at most once per second for each scheduler.
 */
@Component
public class SchedulerChecks {

  private static final Duration SPACING = Duration.ofSeconds(1);
  private static final String CHECKS_METRIC = "streamarr.scheduler.checks";
  private static final String WAKE_UP_SEND_ATTEMPTS_METRIC =
      "streamarr.scheduler.wake_up_send_attempts";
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

    nats.ifPresent(messaging -> messaging.subscribe(NatsSubject.SCHEDULER_WAKE_UPS, this::receive));
  }

  /**
   * Lets this server instance check the scheduler, in place of the check registered before. The
   * check returns false when the scheduler is not running, so it does not look for work.
   */
  public void register(@NonNull ServerScheduler scheduler, @NonNull BooleanSupplier check) {
    checked.get(scheduler).check.set(check);
  }

  /**
   * Prompts the scheduler to look for due work, and returns false once it is shutting down. A
   * scheduler that is still starting keeps the prompt for the check after its first.
   */
  public static boolean trigger(@NonNull Scheduler scheduler) {
    if (scheduler.getSchedulerState().isShuttingDown()) {
      return false;
    }

    scheduler.triggerCheckForDueExecutions();
    return true;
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
   * Once one of the scheduler's executions has ended and its thread no longer counts as running,
   * checks the scheduler if it claims by worker capacity, or prompts it again for a prompt that no
   * query has answered yet.
   */
  public void executionEnded(@NonNull ServerScheduler scheduler) {
    var state = checked.get(scheduler);
    if (scheduler.usesWorkerCapacity()) {
      state.checks.request(Cause.CAPACITY);
      return;
    }

    state.promptAgain();
  }

  /**
   * Once the caller's transaction commits, checks the scheduler and wakes the other server
   * instances if the stored work is due. Work due later sets a timer that does both when the work
   * comes due.
   */
  public void scheduled(@NonNull ServerScheduler scheduler, @NonNull Instant executionTime) {
    afterCommit(() -> stored(scheduler, executionTime));
  }

  /** Checks the scheduler once the caller's transaction commits, and wakes no other instance. */
  public void checkAfterCommit(@NonNull ServerScheduler scheduler) {
    afterCommit(() -> checked.get(scheduler).check(Cause.LOCAL));
  }

  /**
   * Like {@link #checkAfterCommit}, unless work stored for the execution time is due by the commit:
   * the scheduler's listener checks for that work then.
   */
  public void checkAfterCommitUnlessDue(
      @NonNull ServerScheduler scheduler, @NonNull Instant executionTime) {
    afterCommit(() -> {
      if (executionTime.isAfter(clock.instant())) {
        checked.get(scheduler).check(Cause.LOCAL);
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
    // An execution that ends between a prompt's wake and this query prompts the scheduler again,
    // which can add one query counted as a poll.
    var cause = Optional.ofNullable(checked.get(scheduler).unanswered.getAndSet(null));
    count(scheduler, cause.orElse(Cause.POLL));
  }

  @EventListener
  public void onWorkerCapacityGranted(WorkerCapacityGrantedEvent event) {
    event.kinds().stream()
        .map(SchedulerChecks::claimingBy)
        .forEach(scheduler -> checked.get(scheduler).checks.request(Cause.CAPACITY));
  }

  private static ServerScheduler claimingBy(WorkerCapacityGrantedEvent.Kind kind) {
    return switch (kind) {
      case PROBE -> ServerScheduler.PROBE;
      case KEYFRAME_PACKET_SCAN -> ServerScheduler.KEYFRAME_AND_BITRATE_SCAN;
      case SUBTITLE_EXTRACTION -> ServerScheduler.SUBTITLE_EXTRACTION;
    };
  }

  private static void afterCommit(Runnable action) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      action.run();
      return;
    }

    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            action.run();
          }
        });
  }

  private void stored(ServerScheduler scheduler, Instant executionTime) {
    if (executionTime.isAfter(clock.instant())) {
      runAt(() -> cameDue(scheduler), executionTime);
      return;
    }

    var state = checked.get(scheduler);
    state.check(Cause.LOCAL);
    state.wakeUps.request(scheduler);
  }

  private void cameDue(ServerScheduler scheduler) {
    var state = checked.get(scheduler);
    state.checks.request(Cause.TIMER);
    state.wakeUps.request(scheduler);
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

  // During a NATS outage the client drops the message once its queue is full, without waiting.
  private void wakeOtherInstances(ServerScheduler scheduler) {
    boolean handedToClient =
        nats.map(messaging ->
                messaging.publish(
                    NatsSubject.schedulerWakeUps(scheduler.schedulerName()),
                    SchedulerWakeUp.newBuilder()
                        .setServerInstanceId(serverInstance.id().toString())
                        .setScheduler(scheduler.schedulerName())
                        .build()))
            .orElse(false);
    if (!handedToClient) {
      return;
    }

    Counter.builder(WAKE_UP_SEND_ATTEMPTS_METRIC)
        .description("Wake-ups handed to the NATS client, which can still discard them")
        .tag(SCHEDULER_TAG, scheduler.schedulerName())
        .register(meterRegistry)
        .increment();
  }

  // A closed task scheduler, as when the server stops, refuses the task. The task is dropped rather
  // than run early or fail the caller; the next poll after a restart finds the work.
  private boolean runAt(Runnable task, Instant at) {
    try {
      taskScheduler.schedule(task, at);
      return true;
    } catch (TaskRejectedException _) {
      return false;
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
    LOCAL;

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
    private final AtomicReference<BooleanSupplier> check = new AtomicReference<>(() -> false);

    private void check(Cause cause) {
      unanswered.set(cause);
      prompt(cause);
    }

    // db-scheduler skips a query while every thread is busy, and an ended execution frees one.
    private void promptAgain() {
      Optional.ofNullable(unanswered.get()).ifPresent(this::prompt);
    }

    private void prompt(Cause cause) {
      if (!check.get().getAsBoolean()) {
        unanswered.compareAndSet(cause, null);
      }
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

      if (!at.isAfter(now)) {
        run(value);
        return;
      }

      if (!runAt(() -> run(value), at)) {
        stopWaiting();
      }
    }

    private synchronized void stopWaiting() {
      waiting = false;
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
