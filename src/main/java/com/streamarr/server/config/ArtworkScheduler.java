package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.exceptions.ExecutionException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceNotFoundException;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.media.ArtworkTarget;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.services.artwork.ArtworkStepsRunner;
import com.streamarr.server.services.artwork.ArtworkStepsTask;
import com.streamarr.server.services.artwork.ArtworkStepsTaskCompletion;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Not a {@link Scheduler} bean: the db-scheduler starter would back off from its probe scheduler.
 * Each start builds a new scheduler, because a stopped one cannot start again; requests go through
 * a client that works while it is stopped.
 */
public final class ArtworkScheduler {

  private final Task<ArtworkTarget> task;
  private final SchedulerClient client;
  private final Supplier<Scheduler> newScheduler;
  private final ServerScheduler scheduler;
  private final SchedulerChecks checks;
  private final Clock clock;
  // Written under this monitor; read without it, so a check never waits for a stop to end.
  private final AtomicReference<Scheduler> running = new AtomicReference<>();

  private ArtworkScheduler(
      Task<ArtworkTarget> task,
      SchedulerClient client,
      Supplier<Scheduler> newScheduler,
      ServerScheduler scheduler,
      SchedulerChecks checks,
      Clock clock) {
    this.task = task;
    this.client = client;
    this.newScheduler = newScheduler;
    this.scheduler = scheduler;
    this.checks = checks;
    this.clock = clock;
  }

  /**
   * Builds an artwork scheduler from the application's db-scheduler settings, overriding the table
   * and the thread cap. Executions run on the executor of the factory's overrides, which runs them
   * as the System actor.
   */
  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  public static ArtworkScheduler create(
      @NonNull DbSchedulerProperties schedulerProperties,
      @NonNull SchedulerOverridesFactory overridesFactory,
      @NonNull DataSource dataSource,
      @NonNull PlatformTransactionManager transactionManager,
      @NonNull ArtworkStepsRunner stepsRunner,
      @NonNull ArtworkRequestRepository requests,
      @NonNull String tableName,
      @NonNull String taskName,
      int threads,
      @NonNull Clock clock,
      @NonNull List<SchedulerListener> listeners) {
    var transactionalDataSource = new SchedulerTransactionDataSource(dataSource);
    var serializer = overridesFactory.getSerializer();
    var artworkTasks = overridesFactory.taskRepository(tableName, taskName + "-completion", clock);
    var completion =
        ArtworkStepsTaskCompletion.builder()
            .requests(requests)
            .transactionManager(transactionManager)
            .artworkTasks(artworkTasks)
            .clock(clock)
            .build();
    var task = ArtworkStepsTask.create(taskName, stepsRunner, completion);
    var client =
        SchedulerClient.Builder.create(transactionalDataSource, task)
            .tableName(tableName)
            .serializer(serializer)
            .build();
    schedulerProperties.setTableName(tableName);
    schedulerProperties.setThreads(threads);
    var scheduler =
        SchedulerTables.schedulerOf(tableName)
            .orElseThrow(
                () -> new IllegalArgumentException("No artwork scheduler uses " + tableName));
    var schedulerListeners = overridesFactory.listenersWithChecks(scheduler, listeners);
    Supplier<Scheduler> newScheduler =
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                overridesFactory.newOverrides(scheduler),
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(task),
                schedulerListeners,
                List.of(new ReleaseAtShutdown(artworkTasks)));
    var checks = overridesFactory.getChecks();
    var artworkScheduler =
        new ArtworkScheduler(task, client, newScheduler, scheduler, checks, clock);
    checks.register(scheduler, artworkScheduler::triggerCheckForDueExecutions);
    return artworkScheduler;
  }

  /**
   * Schedules the target's artwork steps to run now in the caller's transaction. A running
   * execution is left alone, because it checks the target's request again when it completes.
   */
  public void scheduleSteps(ArtworkTarget target) {
    var instance = task.instance(ArtworkStepsTask.instanceId(target), target);
    var now = clock.instant();
    store(instance, now);
    checks.scheduled(scheduler, now);
  }

  private void store(TaskInstance<ArtworkTarget> instance, Instant now) {
    if (client.scheduleIfNotExists(instance, now)) {
      return;
    }

    try {
      client.reschedule(instance, now);
    } catch (TaskInstanceCurrentlyExecutingException _) {
      // The running execution's completion reads the request again.
    } catch (TaskInstanceNotFoundException | ExecutionException _) {
      // The execution was removed, or a scheduler picked it after it was read and the
      // version-guarded update matched no row. A picked execution still exists, so this schedules
      // nothing and its completion reads the request again.
      client.scheduleIfNotExists(instance, now);
    }
  }

  private boolean triggerCheckForDueExecutions() {
    var started = running.get();
    if (started == null) {
      return false;
    }

    return SchedulerChecks.trigger(started);
  }

  public synchronized void start() {
    if (running.get() != null) {
      return;
    }

    running.set(newScheduler.get());
    running.get().start();
  }

  public synchronized void stop() {
    if (running.get() == null) {
      return;
    }

    running.get().stop();
    running.set(null);
  }

  public synchronized boolean isRunning() {
    return running.get() != null;
  }
}
