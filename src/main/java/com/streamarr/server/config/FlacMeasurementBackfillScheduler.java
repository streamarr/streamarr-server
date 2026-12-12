package com.streamarr.server.config;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerCustomizer;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.streamarr.server.services.library.FlacMeasurementBackfill;
import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.Builder;
import lombok.NonNull;
import lombok.Singular;

/**
 * A backfill page can wait for a database lock while enqueueing scans or saving its cursor. Its
 * scheduler keeps the probe and scan threads available throughout that wait.
 */
public final class FlacMeasurementBackfillScheduler extends OnDemandScheduler {

  public static final String TABLE_NAME = "flac_backfill_scheduled_tasks";

  private FlacMeasurementBackfillScheduler(Supplier<Scheduler> newScheduler, boolean autoStartup) {
    super(newScheduler, autoStartup);
  }

  @Builder
  public static FlacMeasurementBackfillScheduler create(
      @NonNull DbSchedulerProperties schedulerProperties,
      @NonNull DbSchedulerCustomizer customizer,
      @NonNull DataSource dataSource,
      @NonNull FlacMeasurementBackfill backfill,
      @NonNull Clock clock,
      @Singular List<SchedulerListener> listeners) {
    schedulerProperties.setTableName(TABLE_NAME);
    schedulerProperties.setThreads(1);
    return new FlacMeasurementBackfillScheduler(
        () ->
            DbSchedulerConfigurationSupport.buildScheduler(
                schedulerProperties,
                customizer,
                StatsRegistry.NOOP,
                clock::instant,
                dataSource,
                List.of(backfill.task(clock)),
                listeners,
                List.of()),
        schedulerProperties.isEnabled());
  }
}
