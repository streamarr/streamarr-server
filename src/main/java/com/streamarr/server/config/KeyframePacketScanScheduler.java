package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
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
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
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

  private static final ServerScheduler SCHEDULER = ServerScheduler.KEYFRAME_AND_BITRATE_SCAN;

  private final Task<KeyframePacketScanTaskRequest> task;
  private final Task<BitrateScanTaskRequest> bitrateScanTask;
  private final SchedulerClient client;
  private final SchedulerChecks checks;
  private final Clock clock;

  private KeyframePacketScanScheduler(
      Tasks tasks,
      SchedulerClient client,
      Supplier<Scheduler> newScheduler,
      SchedulerChecks checks,
      Clock clock,
      boolean autoStartup) {
    super(newScheduler, autoStartup);
    this.task = tasks.keyframePacketScan();
    this.bitrateScanTask = tasks.bitrateScan();
    this.client = client;
    this.checks = checks;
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
    var schedulerListeners = overridesFactory.listenersWithChecks(SCHEDULER, listeners);
    Supplier<Scheduler> newScheduler =
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                overridesFactory.newOverrides(SCHEDULER),
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(task, bitrateScanTask),
                schedulerListeners,
                List.of(new ReleaseAtShutdown(scanTasks)));
    var checks = overridesFactory.getChecks();
    var scheduler =
        new KeyframePacketScanScheduler(
            new Tasks(task, bitrateScanTask), client, newScheduler, checks, clock, autoStartup);
    checks.register(SCHEDULER, scheduler::triggerCheckForDueExecutions);
    return scheduler;
  }

  @Override
  public void request(@NonNull KeyframePacketScanTaskRequest request) {
    schedule(task.instance(request.mediaFileId().toString(), request));
  }

  @Override
  public void request(
      @NonNull BitrateScanTaskRequest request, @NonNull BitrateScanPriority priority) {
    schedule(
        bitrateScanTask
            .instanceBuilder(request.mediaFileId().toString())
            .data(request)
            .priority(priority.value())
            .build());
  }

  private void schedule(TaskInstance<?> instance) {
    var now = clock.instant();
    if (client.scheduleIfNotExists(instance, now)) {
      checks.scheduled(SCHEDULER, now);
    }
  }

  private record Tasks(
      Task<KeyframePacketScanTaskRequest> keyframePacketScan,
      Task<BitrateScanTaskRequest> bitrateScan) {}
}
