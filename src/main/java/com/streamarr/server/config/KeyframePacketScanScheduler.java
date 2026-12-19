package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.streamarr.server.domain.task.BitrateScanPriority;
import com.streamarr.server.domain.task.BitrateScanTaskRequest;
import com.streamarr.server.domain.task.KeyframePacketScanTaskRequest;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.services.library.BitrateScanCompletion;
import com.streamarr.server.services.library.BitrateScanExecution;
import com.streamarr.server.services.library.BitrateScanRequests;
import com.streamarr.server.services.library.BitrateScanTask;
import com.streamarr.server.services.library.KeyframePacketScanCompletion;
import com.streamarr.server.services.library.KeyframePacketScanExecution;
import com.streamarr.server.services.library.KeyframePacketScanRequests;
import com.streamarr.server.services.library.KeyframePacketScanTask;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The db-scheduler for keyframe packet scans and bitrate scans (ADR 0054), so scans never take the
 * threads that run probes. Claims sort by priority, so a waiting keyframe packet scan runs before
 * the next bitrate scan chunk. Not a {@link Scheduler} bean, as ArtworkScheduler explains.
 */
public final class KeyframePacketScanScheduler extends OnDemandScheduler
    implements KeyframePacketScanRequests, BitrateScanRequests {

  private final Task<KeyframePacketScanTaskRequest> task;
  private final Task<BitrateScanTaskRequest> bitrateScanTask;
  private final MediaFileContainerInfoRepository outcomes;
  private final BitrateScanRepository bitrateScans;
  private final SchedulerClient client;
  private final Clock clock;

  private KeyframePacketScanScheduler(
      Tasks tasks,
      Repositories repositories,
      SchedulerClient client,
      Supplier<Scheduler> newScheduler,
      Clock clock,
      boolean autoStartup) {
    super(newScheduler, autoStartup);
    this.task = tasks.keyframePacketScan();
    this.bitrateScanTask = tasks.bitrateScan();
    this.outcomes = repositories.outcomes();
    this.bitrateScans = repositories.bitrateScans();
    this.client = client;
    this.clock = clock;
  }

  /**
   * Builds the scan scheduler from the application's db-scheduler settings, overriding the table
   * and the threads. Executions run on the executor of the factory's overrides.
   */
  @Builder
  @SuppressWarnings("java:S107") // The builder names each argument at the call site.
  public static KeyframePacketScanScheduler create(
      @NonNull DbSchedulerProperties schedulerProperties,
      @NonNull SchedulerOverridesFactory overridesFactory,
      @NonNull DataSource dataSource,
      @NonNull PlatformTransactionManager transactionManager,
      @NonNull KeyframePacketScanExecution execution,
      @NonNull BitrateScanExecution bitrateScanExecution,
      @NonNull MediaFileContainerInfoRepository outcomes,
      @NonNull BitrateScanRepository bitrateScans,
      @NonNull MeterRegistry meterRegistry,
      @NonNull ProbeSchedulingProperties properties,
      @NonNull Clock clock,
      List<SchedulerListener> listeners,
      boolean autoStartup) {
    var transactionalDataSource = new SchedulerTransactionDataSource(dataSource);
    var serializer = overridesFactory.getSerializer();
    var scanTasks =
        overridesFactory.taskRepository(
            KeyframeScanScheduledTasks.TABLE_NAME, "keyframe-scan-completion", clock);
    var completion =
        KeyframePacketScanCompletion.builder()
            .outcomes(outcomes)
            .transactionManager(transactionManager)
            .clock(clock)
            .properties(properties)
            .scanTasks(scanTasks)
            .build();
    var task = KeyframePacketScanTask.create(execution, completion, clock);
    var bitrateScanCompletion =
        BitrateScanCompletion.builder()
            .scans(bitrateScans)
            .transactionManager(transactionManager)
            .clock(clock)
            .properties(properties)
            .scanTasks(scanTasks)
            .meterRegistry(meterRegistry)
            .build();
    var bitrateScanTask =
        BitrateScanTask.create(bitrateScanExecution, bitrateScanCompletion, clock);
    var client =
        SchedulerClient.Builder.create(transactionalDataSource, task, bitrateScanTask)
            .tableName(KeyframeScanScheduledTasks.TABLE_NAME)
            .serializer(serializer)
            .enablePriority()
            .build();
    schedulerProperties.setTableName(KeyframeScanScheduledTasks.TABLE_NAME);
    schedulerProperties.setThreads(properties.keyframePacketScanSchedulerThreads());
    var schedulerListeners = listenersOrNone(listeners);
    Supplier<Scheduler> newScheduler =
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                overridesFactory.newOverrides(),
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(task, bitrateScanTask),
                schedulerListeners,
                List.of(new ReleaseAtShutdown(scanTasks)));
    return new KeyframePacketScanScheduler(
        new Tasks(task, bitrateScanTask),
        new Repositories(outcomes, bitrateScans),
        client,
        newScheduler,
        clock,
        autoStartup);
  }

  private static List<SchedulerListener> listenersOrNone(List<SchedulerListener> listeners) {
    if (listeners == null) {
      return List.of();
    }

    return List.copyOf(listeners);
  }

  @Override
  public void request(@NonNull KeyframePacketScanTaskRequest request) {
    outcomes.savePacketScanRequest(request.mediaFileId());
    client.scheduleIfNotExists(
        task.instance(request.mediaFileId().toString(), request), clock.instant());
  }

  @Override
  public void request(
      @NonNull BitrateScanTaskRequest request, @NonNull BitrateScanPriority priority) {
    bitrateScans.saveScanRequest(request.mediaFileId());
    client.scheduleIfNotExists(
        bitrateScanTask
            .instanceBuilder(request.mediaFileId().toString())
            .data(request)
            .priority(priority.value())
            .build(),
        clock.instant());
  }

  private record Tasks(
      Task<KeyframePacketScanTaskRequest> keyframePacketScan,
      Task<BitrateScanTaskRequest> bitrateScan) {}

  // The repositories that store each scan's request beside its scheduled execution.
  private record Repositories(
      MediaFileContainerInfoRepository outcomes, BitrateScanRepository bitrateScans) {}
}
