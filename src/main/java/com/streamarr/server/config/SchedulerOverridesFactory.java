package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.SchedulerName;
import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.TaskResolver;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerOverrides;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListeners;
import com.github.kagkarlsson.scheduler.jdbc.AutodetectJdbcCustomization;
import com.github.kagkarlsson.scheduler.jdbc.JdbcCustomization;
import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.Execution;
import com.github.kagkarlsson.scheduler.task.RescheduleUpdate;
import com.streamarr.server.services.audit.SystemWork;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;

/** Makes the db-scheduler overrides that every scheduler shares, with new executors each time. */
@Builder
public final class SchedulerOverridesFactory {

  // As many threads as db-scheduler's own housekeeper, which runs the heartbeats and the check for
  // dead executions.
  private static final int HOUSEKEEPER_THREADS = 3;

  /** The task data serializer of every scheduler and of the clients on its table. */
  @Getter @NonNull private final Serializer serializer;

  @NonNull private final DataSource dataSource;

  // The library's PostgreSQL claim nests its LIMIT in the UPDATE's IN subquery, and a per-row
  // rescan of that subquery can claim every due execution. The generic claim that
  // ProbeCapacityJdbcCustomization extends selects the limited rows first.
  @NonNull private final JdbcCustomization jdbcCustomization;

  /** The checks of every scheduler built from these overrides. */
  @Getter @NonNull private final SchedulerChecks checks;

  /**
   * Returns the overrides for one new scheduler. Its executor runs each execution, with its
   * completion and failure handlers, as the System actor; a stopping scheduler shuts it down.
   */
  public DbSchedulerOverrides newOverrides(@NonNull ServerScheduler scheduler) {
    var executionThreads = SystemWork.newThreadFactoryRunningAsSystemActor("scheduled-task-");
    return DbSchedulerOverrides.builder()
        .dataSource(new SchedulerTransactionDataSource(dataSource))
        // db-scheduler counts an execution as running until the command it submits returns.
        .executorService(
            Executors.newThreadPerTaskExecutor(command ->
                executionThreads.newThread(() -> {
                  try {
                    command.run();
                  } finally {
                    checks.executionEnded(scheduler);
                  }
                })))
        // A scheduler's stop waits up to 5 s for its poll and its heartbeats to end after their
        // interrupt. A virtual thread that waits for the database ends at the interrupt, where a
        // platform thread in a socket read waits for the database to answer.
        .dueExecutor(
            Executors.newSingleThreadExecutor(
                SystemWork.newThreadFactoryRunningAsSystemActor("scheduler-poll-")))
        .housekeeperExecutor(
            Executors.newScheduledThreadPool(
                HOUSEKEEPER_THREADS,
                SystemWork.newThreadFactoryRunningAsSystemActor("scheduler-housekeeper-")))
        .jdbcCustomization(jdbcCustomization)
        .serializer(serializer)
        .build();
  }

  /** The listeners of one scheduler, which may be absent, with the listener of its checks. */
  List<SchedulerListener> listenersWithChecks(
      ServerScheduler scheduler, List<SchedulerListener> listeners) {
    return Stream.concat(
            Optional.ofNullable(listeners).orElse(List.of()).stream(),
            Stream.of(checks.listener(scheduler)))
        .toList();
  }

  /**
   * Reads and writes the executions of one scheduler's table in the scheduler's own transaction,
   * outside the scheduler that runs them. Each reschedule prompts the scheduler's check, and each
   * release at shutdown wakes the other server instances.
   */
  public TaskRepository taskRepository(String tableName, String name, Clock clock) {
    var scheduler = SchedulerTables.schedulerOf(tableName);
    return new JdbcTaskRepository(
        new SchedulerTransactionDataSource(dataSource),
        false,
        new AutodetectJdbcCustomization(dataSource),
        tableName,
        new TaskResolver(SchedulerListeners.NOOP, clock::instant, List.of()),
        new SchedulerName.Fixed(name),
        serializer,
        false,
        clock::instant) {
      @Override
      public boolean reschedule(Execution execution, RescheduleUpdate rescheduleUpdate) {
        var rescheduled = super.reschedule(execution, rescheduleUpdate);
        scheduler.ifPresent(it -> checks.scheduled(it, rescheduleUpdate.executionTime()));
        return rescheduled;
      }

      @Override
      public void unpickPickedBatch(List<Execution> pickedExecutions) {
        super.unpickPickedBatch(pickedExecutions);
        scheduler.ifPresent(checks::released);
      }
    };
  }
}
