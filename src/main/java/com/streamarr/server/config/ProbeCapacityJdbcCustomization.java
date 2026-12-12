package com.streamarr.server.config;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.table;

import com.github.kagkarlsson.scheduler.event.ExecutionChain;
import com.github.kagkarlsson.scheduler.event.ExecutionInterceptor;
import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.github.kagkarlsson.scheduler.jdbc.PostgreSqlJdbcCustomization;
import com.github.kagkarlsson.scheduler.task.CompletionHandler;
import com.github.kagkarlsson.scheduler.task.ExecutionContext;
import com.github.kagkarlsson.scheduler.task.Priority;
import com.github.kagkarlsson.scheduler.task.TaskInstance;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.services.library.FlacMeasurementBackfill;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.streaming.ProbeCapacitySource;
import com.streamarr.server.services.streaming.ProbeExecutionsInProgress;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacitySource;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.Builder;
import lombok.NonNull;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;

/**
 * Claims no more probes, scans and subtitle extractions than the connected workers' free capacities
 * (ADR 0074), leaving the rest pending. db-scheduler asks for its limit minus the executions it
 * runs, so the difference counts those in progress, including any not yet on a worker.
 */
public final class ProbeCapacityJdbcCustomization extends PostgreSqlJdbcCustomization
    implements ExecutionInterceptor {

  private static final String PROBE_TABLE = JdbcTaskRepository.DEFAULT_TABLE_NAME;
  private static final Field<String> TASK_NAME = field(name("task_name"), String.class);
  private static final Condition BACKFILL = TASK_NAME.eq(FlacMeasurementBackfill.NAME);
  private static final Field<String> TASK_INSTANCE = field(name("task_instance"), String.class);
  private static final Field<Integer> PRIORITY = field(name("priority"), Integer.class);
  private static final Field<Boolean> PICKED = field(name("picked"), Boolean.class);
  private static final Field<Instant> EXECUTION_TIME = field(name("execution_time"), Instant.class);
  // Renders the claim condition with its values inline, so db-scheduler's bind parameters keep
  // their positions.
  private static final DSLContext RENDERER =
      DSL.using(SQLDialect.POSTGRES, new Settings().withRenderQuotedNames(RenderQuotedNames.NEVER));

  private final AtomicInteger runningBackfills = new AtomicInteger();
  private final ProbeCapacitySource capacitySource;
  private final PlaybackProbeClaims playbackProbeClaims;
  private final SubtitleExtractionCapacitySource extractionCapacitySource;
  private final int probeSchedulerUpperLimit;
  private final int scanSchedulerUpperLimit;
  private final int extractionSchedulerUpperLimit;

  /**
   * @param probeSchedulerUpperLimit the most executions that the probe scheduler runs at once: its
   *     threads multiplied by its upper limit fraction of threads. The scan and extraction upper
   *     limits are the same for their schedulers.
   */
  @Builder
  private ProbeCapacityJdbcCustomization(
      @NonNull ProbeCapacitySource capacitySource,
      @NonNull PlaybackProbeClaims playbackProbeClaims,
      @NonNull SubtitleExtractionCapacitySource extractionCapacitySource,
      int probeSchedulerUpperLimit,
      int scanSchedulerUpperLimit,
      int extractionSchedulerUpperLimit) {
    super(true, false);
    this.capacitySource = capacitySource;
    this.playbackProbeClaims = playbackProbeClaims;
    this.extractionCapacitySource = extractionCapacitySource;
    this.probeSchedulerUpperLimit = probeSchedulerUpperLimit;
    this.scanSchedulerUpperLimit = scanSchedulerUpperLimit;
    this.extractionSchedulerUpperLimit = extractionSchedulerUpperLimit;
  }

  @Override
  public String createGenericSelectForUpdateQuery(
      String tableName, int limit, String requiredAndCondition, boolean orderByPriority) {
    return switch (tableName) {
      case PROBE_TABLE -> probeClaim(limit, requiredAndCondition, orderByPriority);
      case KeyframeScanScheduledTasks.TABLE_NAME -> {
        var scans =
            capacitySource
                .probeCapacity()
                .keyframePacketScansToClaim(scanSchedulerUpperLimit - limit);
        yield super.createGenericSelectForUpdateQuery(
            tableName, Math.min(limit, scans), requiredAndCondition, orderByPriority);
      }
      case SubtitleExtractionScheduledTasks.TABLE_NAME -> {
        var extractions =
            extractionCapacitySource
                .subtitleExtractionCapacity()
                .extractionsToClaim(extractionSchedulerUpperLimit - limit);
        yield super.createGenericSelectForUpdateQuery(
            tableName, Math.min(limit, extractions), requiredAndCondition, orderByPriority);
      }
      default ->
          super.createGenericSelectForUpdateQuery(
              tableName, limit, requiredAndCondition, orderByPriority);
    };
  }

  // db-scheduler includes every occupied slot in its limit. A backfill occupies a scheduler
  // slot but needs no probe unit. Only discount it while this scheduler runs the page.
  @Override
  public CompletionHandler<?> execute(
      TaskInstance<?> instance, ExecutionContext context, ExecutionChain chain) {
    if (!FlacMeasurementBackfill.NAME.equals(instance.getTaskName())) {
      return chain.proceed(instance, context);
    }

    runningBackfills.incrementAndGet();
    try {
      return chain.proceed(instance, context);
    } finally {
      runningBackfills.decrementAndGet();
    }
  }

  private String probeClaim(int limit, String requiredAndCondition, boolean orderByPriority) {
    var inProgress =
        ProbeExecutionsInProgress.builder()
            .executions(probeSchedulerUpperLimit - limit - runningBackfills.get())
            .playbackExecutions(playbackProbeClaims.inProgress())
            .build();
    var claim = capacitySource.probeCapacity().probesToClaim(inProgress);
    // The low-priority backfill only queues work in the database. With no free probe units,
    // allow only the backfill. Otherwise playback probes still claim their slots first.
    var noProbeUnits = claim.total() == 0;
    var eligible =
        noProbeUnits ? BACKFILL : BACKFILL.or(oldestBackgroundProbesOnly(claim.backgroundProbes()));
    return super.createGenericSelectForUpdateQuery(
        PROBE_TABLE,
        Math.min(limit, noProbeUnits ? 1 : claim.total()),
        requiredAndCondition + " AND " + RENDERER.renderInlined(eligible) + " ",
        orderByPriority);
  }

  // Every probe that no playback request waits for must be among the oldest pending ones that the
  // free background units allow. Rows due later sort after every due row, so the oldest rows
  // include the due ones first.
  private static Condition oldestBackgroundProbesOnly(int backgroundProbes) {
    return PRIORITY
        .ge(Priority.HIGH)
        .or(
            row(TASK_NAME, TASK_INSTANCE)
                .in(
                    select(TASK_NAME, TASK_INSTANCE)
                        .from(table(name(PROBE_TABLE)))
                        .where(PICKED.isFalse().and(PRIORITY.lt(Priority.HIGH)).and(BACKFILL.not()))
                        .orderBy(EXECUTION_TIME.asc(), TASK_INSTANCE.asc())
                        .limit(backgroundProbes)));
  }
}
