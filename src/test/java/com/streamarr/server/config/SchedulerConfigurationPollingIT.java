package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import com.streamarr.server.properties.ArtworkSchedulingProperties;
import com.streamarr.server.properties.LibraryOperationSchedulingProperties;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SchedulerPollingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.repositories.media.ArtworkRequestRepository;
import com.streamarr.server.repositories.media.BitrateScanRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.artwork.ArtworkStepsRunner;
import com.streamarr.server.services.library.BitrateScanExecution;
import com.streamarr.server.services.library.KeyframePacketScanExecution;
import com.streamarr.server.services.library.LibraryOperationExecution;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.ProbeCapacitySource;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacitySource;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

@Tag("IntegrationTest")
@DisplayName("Scheduler Configuration Polling Integration Tests")
class SchedulerConfigurationPollingIT extends AbstractIntegrationTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final Duration SHARED = Duration.ofSeconds(2);
  // A poll waits the interval after the poll before it, and the query takes far less than this.
  private static final Duration POLL_SLACK = Duration.ofSeconds(1);
  // db-scheduler times its wait on the wall clock, and the test on another clock.
  private static final Duration CLOCK_TOLERANCE = Duration.ofMillis(50);

  @Autowired private ApplicationContext context;

  private final Map<String, BlockingQueue<Long>> pollTimes = new ConcurrentHashMap<>();
  // The schedulers count their checks here rather than in the context, whose own schedulers poll.
  private final SimpleMeterRegistry checkMeters =
      new SimpleMeterRegistry() {
        @Override
        protected Counter newCounter(Meter.Id id) {
          var counter = super.newCounter(id);
          if (!"poll".equals(id.getTag("cause"))) {
            return counter;
          }

          return new PollRecordingCounter(counter, pollTimes(id.getTag("scheduler")));
        }
      };
  private Optional<SmartLifecycle> started = Optional.empty();

  @AfterEach
  void tearDown() {
    started.ifPresent(SmartLifecycle::stop);
  }

  @ParameterizedTest
  @EnumSource(SchedulerConfiguration.class)
  @DisplayName(
      "Should poll at the shared interval instead of the probe scheduler's hourly one when a"
          + " configuration builds its scheduler")
  void shouldPollAtTheSharedIntervalInsteadOfTheProbeSchedulersWhenAConfigurationBuildsIt(
      SchedulerConfiguration configuration) throws InterruptedException {
    var scheduler = configuration.build.apply(this, withSharedAndHourlyProbePolls());
    started = Optional.of(scheduler);

    scheduler.start();

    for (var polled : configuration.schedulers) {
      var times = pollTimes(polled.schedulerName());
      var first = times.poll(BOUND.toMillis(), TimeUnit.MILLISECONDS);
      var second = times.poll(BOUND.toMillis(), TimeUnit.MILLISECONDS);
      assertThat(second).as("%s's second poll within %s", polled, BOUND).isNotNull();
      assertThat(Duration.ofNanos(second - first))
          .as("%s's time between polls", polled)
          .isGreaterThan(SHARED.minus(CLOCK_TOLERANCE))
          .isLessThan(SHARED.plus(POLL_SLACK));
    }
  }

  @RequiredArgsConstructor
  private enum SchedulerConfiguration {
    ARTWORK(
        SchedulerConfigurationPollingIT::artworkSchedulers,
        List.of(ServerScheduler.ARTWORK_PRIMARY, ServerScheduler.ARTWORK_BACKGROUND)),
    LIBRARY_OPERATION(
        SchedulerConfigurationPollingIT::libraryOperationScheduler,
        List.of(ServerScheduler.LIBRARY_OPERATION)),
    KEYFRAME_AND_BITRATE_SCAN(
        SchedulerConfigurationPollingIT::keyframePacketScanScheduler,
        List.of(ServerScheduler.KEYFRAME_AND_BITRATE_SCAN)),
    SUBTITLE_EXTRACTION(
        SchedulerConfigurationPollingIT::subtitleExtractionScheduler,
        List.of(ServerScheduler.SUBTITLE_EXTRACTION));

    private final BiFunction<
            SchedulerConfigurationPollingIT, ConfigurableEnvironment, SmartLifecycle>
        build;
    private final List<ServerScheduler> schedulers;
  }

  private SmartLifecycle artworkSchedulers(ConfigurableEnvironment environment) {
    return new ArtworkSchedulingConfiguration()
        .artworkPrioritySchedulers(
            overridesFactory(environment),
            bean(DataSource.class),
            bean(PlatformTransactionManager.class),
            bean(ArtworkStepsRunner.class),
            bean(ArtworkRequestRepository.class),
            bean(Clock.class),
            bean(ArtworkSchedulingProperties.class),
            List.of(),
            sharedPolls(),
            environment);
  }

  private SmartLifecycle libraryOperationScheduler(ConfigurableEnvironment environment) {
    return new LibraryOperationSchedulingConfiguration()
        .libraryOperationScheduler(
            overridesFactory(environment),
            bean(DataSource.class),
            bean(LibraryOperationExecution.class),
            bean(LibraryOperationSchedulingProperties.class),
            sharedPolls(),
            bean(Clock.class),
            environment);
  }

  private SmartLifecycle keyframePacketScanScheduler(ConfigurableEnvironment environment) {
    return new ProbeSchedulingConfiguration()
        .keyframePacketScanScheduler(
            overridesFactory(environment),
            bean(DataSource.class),
            bean(PlatformTransactionManager.class),
            bean(KeyframePacketScanExecution.class),
            bean(BitrateScanExecution.class),
            bean(MediaFileContainerInfoRepository.class),
            bean(BitrateScanRepository.class),
            new SimpleMeterRegistry(),
            bean(ProbeSchedulingProperties.class),
            sharedPolls(),
            bean(Clock.class),
            environment);
  }

  private SmartLifecycle subtitleExtractionScheduler(ConfigurableEnvironment environment) {
    return new SubtitleExtractionConfiguration()
        .subtitleExtractionScheduler(
            overridesFactory(environment),
            bean(DataSource.class),
            bean(PlatformTransactionManager.class),
            bean(SubtitleExtractionExecution.class),
            bean(SubtitleExtractionRepository.class),
            bean(ProbeSchedulingProperties.class),
            bean(SubtitleExtractionProperties.class),
            sharedPolls(),
            bean(Clock.class),
            context,
            environment);
  }

  // Built as the application builds it, but with checks of the test's own.
  private SchedulerOverridesFactory overridesFactory(ConfigurableEnvironment environment) {
    var checks = SchedulerChecksFixture.defaultChecksBuilder().meterRegistry(checkMeters).build();
    var configuration = new ProbeSchedulingConfiguration();
    var claims =
        configuration.probeCapacityJdbcCustomization(
            bean(ProbeCapacitySource.class),
            bean(PlaybackProbeClaims.class),
            bean(SubtitleExtractionCapacitySource.class),
            checks,
            environment);
    return configuration.schedulerOverridesFactory(
        configuration.probeTaskSerializer(), bean(DataSource.class), claims, checks);
  }

  private ConfigurableEnvironment withSharedAndHourlyProbePolls() {
    var environment = new StandardEnvironment();
    environment.merge((ConfigurableEnvironment) context.getEnvironment());
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "shared and hourly probe polls",
                Map.of(
                    "scheduler.polling-interval",
                    SHARED.toString(),
                    "db-scheduler.polling-interval",
                    "1h")));
    // The merge copies the context's bound view of its own sources; bind from these instead.
    ConfigurationPropertySources.attach(environment);
    return environment;
  }

  private static SchedulerPollingProperties sharedPolls() {
    return SchedulerPollingProperties.builder().pollingInterval(SHARED).build();
  }

  private BlockingQueue<Long> pollTimes(String scheduler) {
    return pollTimes.computeIfAbsent(scheduler, _ -> new LinkedBlockingQueue<>());
  }

  private record PollRecordingCounter(Counter counter, BlockingQueue<Long> nanoTimes)
      implements Counter {

    @Override
    public void increment(double amount) {
      nanoTimes.add(System.nanoTime());
      counter.increment(amount);
    }

    @Override
    public double count() {
      return counter.count();
    }

    @Override
    public Id getId() {
      return counter.getId();
    }
  }

  private <T> T bean(Class<T> type) {
    return context.getBean(type);
  }
}
