package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.SchedulerName;
import com.github.kagkarlsson.scheduler.TaskResolver;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerCustomizer;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListeners;
import com.github.kagkarlsson.scheduler.jdbc.AutodetectJdbcCustomization;
import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.subtitle.SubtitleExtractionCompletion;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import com.streamarr.server.services.subtitle.SubtitleExtractionRequests;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The db-scheduler that runs subtitle extractions (ADR 0113) on its own table and threads, by
 * priority. Like {@link KeyframePacketScanScheduler} it is no {@link Scheduler} bean, and its
 * client takes requests while the scheduler is stopped.
 */
public final class SubtitleExtractionScheduler
    implements SubtitleExtractionRequests, SmartLifecycle {

  public static final String TABLE_NAME = "subtitle_extraction_scheduled_tasks";

  private final Task<SubtitleExtractionTaskRequest> task;
  private final SchedulerClient client;
  private final Supplier<Scheduler> newScheduler;
  private final Clock clock;
  private final boolean autoStartup;
  private Scheduler running;

  private SubtitleExtractionScheduler(
      Task<SubtitleExtractionTaskRequest> task,
      SchedulerClient client,
      Supplier<Scheduler> newScheduler,
      Clock clock,
      boolean autoStartup) {
    this.task = task;
    this.client = client;
    this.newScheduler = newScheduler;
    this.clock = clock;
    this.autoStartup = autoStartup;
  }

  /**
   * Builds the extraction scheduler from the application's db-scheduler settings, overriding the
   * table and the threads. Executions run on the customizer's executor.
   */
  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  public static SubtitleExtractionScheduler create(
      @NonNull DbSchedulerProperties schedulerProperties,
      @NonNull DbSchedulerCustomizer customizer,
      @NonNull DataSource dataSource,
      @NonNull PlatformTransactionManager transactionManager,
      @NonNull SubtitleExtractionExecution execution,
      @NonNull SubtitleExtractionRepository extractions,
      @NonNull ProbeSchedulingProperties probeProperties,
      @NonNull SubtitleExtractionProperties properties,
      @NonNull Clock clock,
      List<SchedulerListener> listeners,
      boolean autoStartup) {
    var transactionalDataSource = new SchedulerTransactionDataSource(dataSource);
    var serializer = customizer.serializer().orElseThrow();
    var extractionTasks =
        new JdbcTaskRepository(
            transactionalDataSource,
            false,
            new AutodetectJdbcCustomization(dataSource),
            TABLE_NAME,
            new TaskResolver(SchedulerListeners.NOOP, clock::instant, List.of()),
            new SchedulerName.Fixed("subtitle-extraction-completion"),
            serializer,
            false,
            clock::instant);
    var completion =
        SubtitleExtractionCompletion.builder()
            .repository(extractions)
            .transactionManager(transactionManager)
            .clock(clock)
            .properties(probeProperties)
            .extractionTasks(extractionTasks)
            .build();
    var task = SubtitleExtractionTask.create(execution, completion, clock);
    var client =
        SchedulerClient.Builder.create(transactionalDataSource, task)
            .tableName(TABLE_NAME)
            .serializer(serializer)
            .enablePriority()
            .build();
    schedulerProperties.setTableName(TABLE_NAME);
    schedulerProperties.setThreads(properties.schedulerThreads());
    var schedulerListeners =
        listeners == null ? List.<SchedulerListener>of() : List.copyOf(listeners);
    Supplier<Scheduler> newScheduler =
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                customizer,
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(task),
                schedulerListeners,
                List.of());
    return new SubtitleExtractionScheduler(task, client, newScheduler, clock, autoStartup);
  }

  @Override
  public void request(
      @NonNull SubtitleExtractionTaskRequest request,
      @NonNull SubtitleExtractionPriority priority) {
    client.scheduleIfNotExists(
        task.instanceBuilder(request.mediaFileId().toString())
            .data(request)
            .priority(priority.value())
            .build(),
        clock.instant());
  }

  @Override
  public synchronized void start() {
    if (running != null) {
      return;
    }

    running = newScheduler.get();
    running.start();
  }

  @Override
  public synchronized void stop() {
    if (running == null) {
      return;
    }

    running.stop();
    running = null;
  }

  @Override
  public synchronized boolean isRunning() {
    return running != null;
  }

  @Override
  public boolean isAutoStartup() {
    return autoStartup;
  }
}
