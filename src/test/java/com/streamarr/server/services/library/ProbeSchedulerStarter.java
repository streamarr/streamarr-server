package com.streamarr.server.services.library;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerConfigurationSupport;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerOverrides;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.event.SchedulerListener;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.streamarr.server.config.ProbeCapacityJdbcCustomization;
import com.streamarr.server.config.ProbeSchedulingConfiguration;
import com.streamarr.server.config.SchedulerOverridesFactory;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.streaming.probe.ProbeCapacitySource;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import com.streamarr.server.support.UnstartedSchedulerConfiguration;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;
import lombok.Builder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;

// Starts a probe scheduler as the db-scheduler starter would, which the test profile turns off.
// It claims up to the probe capacity it reads: FAKE_WORKERS' for a fake producer, or the
// context's ProbeCapacitySource for a real worker session.
@Builder(toBuilder = true)
record ProbeSchedulerStarter(
    SchedulerOverridesFactory overridesFactory,
    ProbeCapacitySource probeCapacity,
    PlaybackProbeClaims playbackProbeClaims,
    ProbeTaskCompletion completion,
    DataSource dataSource,
    Environment environment,
    List<SchedulerListener> applicationListeners,
    int threads,
    Duration pollingInterval,
    UnaryOperator<DbSchedulerOverrides> adjustOverrides) {

  static final ProbeCapacitySource FAKE_WORKERS =
      () ->
          ProbeCapacity.builder()
              .backgroundProbeCapacity(1_000)
              .freePlaybackProbeUnits(1_000)
              .freeBackgroundProbeUnits(1_000)
              .freeKeyframePacketScanUnits(1_000)
              .build();

  static final int THREADS = 2;

  record StartedProbeScheduler(Scheduler scheduler, SchedulerClient client) {}

  static ProbeSchedulerStarter fromContext(ApplicationContext context) {
    return ProbeSchedulerStarter.builder()
        .overridesFactory(context.getBean(SchedulerOverridesFactory.class))
        .probeCapacity(FAKE_WORKERS)
        .playbackProbeClaims(context.getBean(PlaybackProbeClaims.class))
        .completion(context.getBean(ProbeTaskCompletion.class))
        .dataSource(context.getBean(DataSource.class))
        .environment(context.getEnvironment())
        .applicationListeners(List.copyOf(context.getBeansOfType(SchedulerListener.class).values()))
        .threads(THREADS)
        .pollingInterval(
            UnstartedSchedulerConfiguration.schedulerProperties(context.getEnvironment())
                .getPollingInterval())
        .adjustOverrides(UnaryOperator.identity())
        .build();
  }

  StartedProbeScheduler start(
      ProbeExecution execution, AbstractSchedulerListener listener, Clock clock) {
    var task = MediaProbeTask.create(execution, completion, clock);
    var properties = UnstartedSchedulerConfiguration.schedulerProperties(environment);
    properties.setThreads(threads);
    properties.setPollingInterval(pollingInterval);
    var listeners = new ArrayList<SchedulerListener>(applicationListeners);
    listeners.add(listener);
    listeners.add(overridesFactory.getChecks().listener(ServerScheduler.PROBE));
    var serializer = overridesFactory.getSerializer();
    var scheduler =
        DbSchedulerConfigurationSupport.buildScheduler(
            properties,
            adjustOverrides.apply(pickingOverridesFactory().newOverrides(ServerScheduler.PROBE)),
            StatsRegistry.NOOP,
            clock::instant,
            dataSource,
            List.of(task),
            listeners,
            List.of());
    var client = SchedulerClient.Builder.create(dataSource, task).serializer(serializer).build();
    overridesFactory
        .getChecks()
        .register(ServerScheduler.PROBE, () -> SchedulerChecks.trigger(scheduler));
    scheduler.start();
    return new StartedProbeScheduler(scheduler, client);
  }

  /**
   * The application's scheduler overrides, claiming probes and keyframe packet scans up to the
   * probe capacity that this starter reads.
   */
  SchedulerOverridesFactory pickingOverridesFactory() {
    return new ProbeSchedulingConfiguration()
        .schedulerOverridesFactory(
            overridesFactory.getSerializer(),
            dataSource,
            ProbeCapacityJdbcCustomization.builder()
                .capacitySource(probeCapacity)
                .playbackProbeClaims(playbackProbeClaims)
                .extractionCapacitySource(() -> SubtitleExtractionCapacity.NONE)
                .probeSchedulerUpperLimit(threads)
                .scanSchedulerUpperLimit(
                    Binder.get(environment)
                        .bindOrCreate("probe", ProbeSchedulingProperties.class)
                        .keyframePacketScanSchedulerThreads())
                .checks(overridesFactory.getChecks())
                .build(),
            overridesFactory.getChecks());
  }
}
