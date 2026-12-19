package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.streamarr.server.exceptions.LibraryOperationNotScheduledException;
import com.streamarr.server.services.library.LibraryOperationExecution;
import com.streamarr.server.services.library.LibraryOperationScheduling;
import com.streamarr.server.services.library.LibraryOperationTaskDefinition;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;

/**
 * The db-scheduler dedicated to library operations (ADR 0027). Not a {@link Scheduler} bean, and a
 * new scheduler on each start, for the reasons in ArtworkScheduler.
 */
public final class LibraryOperationScheduler extends OnDemandScheduler
    implements LibraryOperationScheduling {

  public static final String TABLE_NAME = "library_operation_scheduled_tasks";

  private static final ServerScheduler SCHEDULER = ServerScheduler.LIBRARY_OPERATION;

  private final Task<UUID> task;
  private final SchedulerClient client;
  private final SchedulerChecks checks;
  private final Clock clock;

  private LibraryOperationScheduler(
      Task<UUID> task,
      SchedulerClient client,
      Supplier<Scheduler> newScheduler,
      SchedulerChecks checks,
      Clock clock,
      boolean autoStartup) {
    super(newScheduler, autoStartup);
    this.task = task;
    this.client = client;
    this.checks = checks;
    this.clock = clock;
  }

  /**
   * Builds the scheduler from the application's db-scheduler settings, overriding the table and the
   * thread cap. Executions run on the executor of the factory's overrides, which runs them as the
   * System actor.
   */
  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  public static LibraryOperationScheduler create(
      @NonNull DbSchedulerProperties schedulerProperties,
      @NonNull SchedulerOverridesFactory overridesFactory,
      @NonNull DataSource dataSource,
      @NonNull LibraryOperationExecution execution,
      int threads,
      @NonNull Clock clock,
      List<SchedulerListener> listeners,
      boolean autoStartup) {
    var task = LibraryOperationTaskDefinition.create(execution, clock);
    var client =
        SchedulerClient.Builder.create(new SchedulerTransactionDataSource(dataSource), task)
            .tableName(TABLE_NAME)
            .serializer(overridesFactory.getSerializer())
            .build();
    var operationTasks =
        overridesFactory.taskRepository(TABLE_NAME, "library-operation-release", clock);
    schedulerProperties.setTableName(TABLE_NAME);
    schedulerProperties.setThreads(threads);
    var schedulerListeners = overridesFactory.listenersWithChecks(SCHEDULER, listeners);
    Supplier<Scheduler> newScheduler =
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                overridesFactory.newOverrides(SCHEDULER),
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(task),
                schedulerListeners,
                List.of(new ReleaseAtShutdown(operationTasks)));
    var checks = overridesFactory.getChecks();
    var scheduler =
        new LibraryOperationScheduler(task, client, newScheduler, checks, clock, autoStartup);
    checks.register(SCHEDULER, scheduler::triggerCheckForDueExecutions);
    return scheduler;
  }

  /**
   * Schedules the execution in the caller's transaction. Once the transaction commits, the
   * scheduler checks for due executions, and the other server instances are woken.
   */
  @Override
  public void scheduleExecution(@NonNull UUID libraryOperationId) {
    var now = clock.instant();
    try {
      client.scheduleIfNotExists(
          LibraryOperationTaskDefinition.instance(task, libraryOperationId), now);
    } catch (RuntimeException e) {
      // The client reports a failed insert with its own unchecked types, including shaded JDBC
      // exceptions that Spring cannot translate.
      throw new LibraryOperationNotScheduledException(libraryOperationId, e);
    }

    checks.scheduled(SCHEDULER, now);
  }
}
