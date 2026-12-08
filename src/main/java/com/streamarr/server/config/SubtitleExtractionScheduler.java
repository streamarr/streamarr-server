package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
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
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.subtitle.SubtitleExtractionCompletion;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The db-scheduler that runs subtitle extractions (ADR 0113) on its own table and threads, by
 * priority. Like {@link KeyframePacketScanScheduler} it is no {@link Scheduler} bean. Extractions
 * are scheduled through {@code SubtitleExtractionScheduleRepository}, also while it is stopped.
 */
public final class SubtitleExtractionScheduler extends OnDemandScheduler {

  private SubtitleExtractionScheduler(Supplier<Scheduler> newScheduler, boolean autoStartup) {
    super(newScheduler, autoStartup);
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
            SubtitleExtractionScheduledTasks.TABLE_NAME,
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
    schedulerProperties.setTableName(SubtitleExtractionScheduledTasks.TABLE_NAME);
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
    return new SubtitleExtractionScheduler(newScheduler, autoStartup);
  }
}
