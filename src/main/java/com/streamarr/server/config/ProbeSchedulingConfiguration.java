package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.PollingStrategyConfig;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SystemClock;
import com.github.kagkarlsson.scheduler.TaskRepository;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerOverrides;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SchedulerPollingProperties;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.concurrency.NanoClock;
import com.streamarr.server.services.library.BitrateScanExecution;
import com.streamarr.server.services.library.KeyframePacketScanExecution;
import com.streamarr.server.services.library.MediaProbeTask;
import com.streamarr.server.services.library.ProbeExecution;
import com.streamarr.server.services.library.ProbeTaskCompletion;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.ProbeCapacitySource;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacitySource;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
public class ProbeSchedulingConfiguration {

  @Bean
  public Serializer probeTaskSerializer() {
    return new JacksonTaskDataSerializer();
  }

  /**
   * Reads the probe scheduler's upper limit from the db-scheduler settings that the starter binds,
   * which also hold when the starter is off.
   */
  @Bean
  public ProbeCapacityJdbcCustomization probeCapacityJdbcCustomization(
      ProbeCapacitySource probeCapacitySource,
      PlaybackProbeClaims playbackProbeClaims,
      SubtitleExtractionCapacitySource subtitleExtractionCapacitySource,
      SchedulerChecks schedulerChecks,
      Environment environment) {
    var properties =
        Binder.get(environment)
            .bind("db-scheduler", Bindable.of(DbSchedulerProperties.class))
            .orElseGet(DbSchedulerProperties::new);
    var probeProperties =
        Binder.get(environment).bindOrCreate("probe", ProbeSchedulingProperties.class);
    var extractionProperties =
        Binder.get(environment)
            .bindOrCreate("subtitle-extraction", SubtitleExtractionProperties.class);
    var pollingStrategy =
        new PollingStrategyConfig(
            properties.getPollingStrategy(),
            properties.getPollingStrategyLowerLimitFractionOfThreads(),
            properties.getPollingStrategyUpperLimitFractionOfThreads());
    return ProbeCapacityJdbcCustomization.builder()
        .capacitySource(probeCapacitySource)
        .playbackProbeClaims(playbackProbeClaims)
        .probeSchedulerUpperLimit(pollingStrategy.getUpperLimit(properties.getThreads()))
        .scanSchedulerUpperLimit(
            pollingStrategy.getUpperLimit(probeProperties.keyframePacketScanSchedulerThreads()))
        .extractionCapacitySource(subtitleExtractionCapacitySource)
        .checks(schedulerChecks)
        .extractionSchedulerUpperLimit(
            pollingStrategy.getUpperLimit(extractionProperties.schedulerThreads()))
        .build();
  }

  /**
   * Every db-scheduler built from this factory's overrides shares the JDBC customization. Only the
   * probe, keyframe packet scan and subtitle extraction schedulers' claims follow free units.
   */
  @Bean
  public SchedulerOverridesFactory schedulerOverridesFactory(
      Serializer probeTaskSerializer,
      DataSource dataSource,
      ProbeCapacityJdbcCustomization probeCapacityJdbcCustomization,
      SchedulerChecks schedulerChecks) {
    return SchedulerOverridesFactory.builder()
        .serializer(probeTaskSerializer)
        .dataSource(dataSource)
        .jdbcCustomization(probeCapacityJdbcCustomization)
        .checks(schedulerChecks)
        .build();
  }

  /** The overrides that the probe scheduler builds from, as the db-scheduler starter would. */
  @Bean
  public DbSchedulerOverrides dbSchedulerOverrides(
      SchedulerOverridesFactory schedulerOverridesFactory) {
    return schedulerOverridesFactory.newOverrides(ServerScheduler.PROBE);
  }

  /**
   * The probe scheduler, built as the db-scheduler starter builds it, which then backs off. It
   * releases what a shutdown cuts off, and {@link ProbeSchedulerStop} stops it in the shared
   * shutdown phase instead of when the context destroys it.
   */
  @Bean(destroyMethod = "")
  @ConditionalOnProperty(name = "db-scheduler.enabled", havingValue = "true", matchIfMissing = true)
  @DependsOnDatabaseInitialization
  @SuppressWarnings("java:S107") // Spring injects each collaborator by type.
  public Scheduler probeScheduler(
      DbSchedulerProperties properties,
      StreamingProperties streamingProperties,
      DbSchedulerOverrides dbSchedulerOverrides,
      SchedulerOverridesFactory schedulerOverridesFactory,
      StatsRegistry statsRegistry,
      DataSource dataSource,
      List<Task<?>> tasks,
      List<SchedulerListener> listeners,
      TaskRepository probeTaskRepository) {
    requirePollingWithinProbeWaitLimit(
        properties.getPollingInterval(), streamingProperties.probeWaitLimit());
    var scheduler =
        DbSchedulerConfigurationSupport.buildScheduler(
            properties,
            dbSchedulerOverrides,
            statsRegistry,
            new SystemClock(),
            dataSource,
            tasks,
            schedulerOverridesFactory.listenersWithChecks(ServerScheduler.PROBE, listeners),
            List.of(new ReleaseAtShutdown(probeTaskRepository)));
    schedulerOverridesFactory
        .getChecks()
        .register(ServerScheduler.PROBE, scheduler::triggerCheckForDueExecutions);
    return scheduler;
  }

  // A playback probe whose wake-up is lost waits for the next poll, which must leave the probe
  // time.
  private static void requirePollingWithinProbeWaitLimit(
      Duration pollingInterval, Duration probeWaitLimit) {
    if (pollingInterval.multipliedBy(3).compareTo(probeWaitLimit) <= 0) {
      return;
    }

    throw new IllegalArgumentException(
        "db-scheduler.polling-interval (PROBE_POLLING_INTERVAL) must be at most a third of"
            + " streaming.probe-wait-limit (STREAMING_PROBE_WAIT_LIMIT), got "
            + pollingInterval
            + " and "
            + probeWaitLimit);
  }

  @Bean
  @ConditionalOnProperty(name = "db-scheduler.enabled", havingValue = "true", matchIfMissing = true)
  public ProbeSchedulerStop probeSchedulerStop(Scheduler probeScheduler) {
    return new ProbeSchedulerStop(probeScheduler);
  }

  @Bean
  public Task<ProbeTaskRequest> mediaProbeTask(
      ProbeExecution execution, ProbeTaskCompletion completion, Clock clock) {
    return MediaProbeTask.create(execution, completion, clock);
  }

  /**
   * Runs keyframe packet scans on their own scheduler, which starts with the application only while
   * db-scheduler is enabled.
   */
  @Bean
  @SuppressWarnings("java:S107") // Spring injects each collaborator by type.
  public KeyframePacketScanScheduler keyframePacketScanScheduler(
      SchedulerOverridesFactory schedulerOverridesFactory,
      DataSource dataSource,
      PlatformTransactionManager transactionManager,
      KeyframePacketScanExecution execution,
      BitrateScanExecution bitrateScanExecution,
      MediaFileContainerInfoRepository outcomes,
      BitrateScanRepository bitrateScans,
      MeterRegistry meterRegistry,
      ProbeSchedulingProperties properties,
      SchedulerPollingProperties pollingProperties,
      Clock clock,
      Environment environment) {
    var schedulerProperties =
        Binder.get(environment)
            .bind("db-scheduler", Bindable.of(DbSchedulerProperties.class))
            .orElseGet(DbSchedulerProperties::new);
    schedulerProperties.setPollingInterval(pollingProperties.pollingInterval());
    return KeyframePacketScanScheduler.builder()
        .schedulerProperties(schedulerProperties)
        .overridesFactory(schedulerOverridesFactory)
        .dataSource(dataSource)
        .transactionManager(transactionManager)
        .execution(execution)
        .bitrateScanExecution(bitrateScanExecution)
        .outcomes(outcomes)
        .bitrateScans(bitrateScans)
        .meterRegistry(meterRegistry)
        .properties(properties)
        .clock(clock)
        .autoStartup(schedulerProperties.isEnabled())
        .build();
  }

  /** Reports how many bitrate scans wait in the keyframe packet scan table (ADR 0054). */
  @Bean
  public BitrateScansWaiting bitrateScansWaiting(
      DSLContext dsl,
      @Value("${management.otlp.metrics.export.step:1m}") Duration refreshInterval,
      NanoClock nanoClock) {
    return BitrateScansWaiting.builder()
        .count(() ->
            dsl.fetchCount(
                DSL.table(DSL.name(KeyframeScanScheduledTasks.TABLE_NAME)),
                DSL.field(DSL.name("task_name"), String.class)
                    .eq(KeyframeScanScheduledTasks.BITRATE_SCAN_TASK_NAME)
                    .and(DSL.field(DSL.name("picked"), Boolean.class).isFalse())))
        .refreshInterval(refreshInterval)
        .nanoClock(nanoClock)
        .build();
  }

  /**
   * Completes probe executions through the scheduler's own table and transaction. Unlike {@code
   * ExecutionOperations}, its selective reschedule can leave the failure history untouched.
   */
  @Bean
  public TaskRepository probeTaskRepository(SchedulerOverridesFactory schedulerOverridesFactory) {
    return schedulerOverridesFactory.taskRepository(
        JdbcTaskRepository.DEFAULT_TABLE_NAME, "probe-task-completion", Clock.systemUTC());
  }
}
