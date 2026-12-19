package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
  private static final int POLLS = 3;

  @Autowired private ApplicationContext context;

  // The schedulers count their checks here rather than in the context, whose own schedulers poll.
  private final SimpleMeterRegistry checkMeters = new SimpleMeterRegistry();
  private Optional<SmartLifecycle> started = Optional.empty();

  @AfterEach
  void tearDown() {
    started.ifPresent(SmartLifecycle::stop);
  }

  // The test profile polls every 100 ms at the shared interval. The probe scheduler's hourly
  // interval would leave a scheduler at the one poll that its start runs.
  @ParameterizedTest
  @EnumSource(SchedulerConfiguration.class)
  @DisplayName(
      "Should poll at the shared interval instead of the probe scheduler's when a configuration"
          + " builds its scheduler")
  void shouldPollAtTheSharedIntervalInsteadOfTheProbeSchedulersWhenAConfigurationBuildsIt(
      SchedulerConfiguration configuration) {
    var environment = withHourlyProbePolls();
    var scheduler = configuration.build.apply(this, environment);
    started = Optional.of(scheduler);

    scheduler.start();

    await()
        .atMost(BOUND)
        .untilAsserted(() ->
            assertThat(configuration.schedulers)
                .allSatisfy(it -> assertThat(polls(it)).isGreaterThanOrEqualTo(POLLS)));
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
            bean(SchedulerPollingProperties.class),
            environment);
  }

  private SmartLifecycle libraryOperationScheduler(ConfigurableEnvironment environment) {
    return new LibraryOperationSchedulingConfiguration()
        .libraryOperationScheduler(
            overridesFactory(environment),
            bean(DataSource.class),
            bean(LibraryOperationExecution.class),
            bean(LibraryOperationSchedulingProperties.class),
            bean(SchedulerPollingProperties.class),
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
            bean(SchedulerPollingProperties.class),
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
            bean(SchedulerPollingProperties.class),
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

  private ConfigurableEnvironment withHourlyProbePolls() {
    var environment = new StandardEnvironment();
    environment.merge((ConfigurableEnvironment) context.getEnvironment());
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "hourly probe polls", Map.of("db-scheduler.polling-interval", "1h")));
    // The merge copies the context's bound view of its own sources; bind from these instead.
    ConfigurationPropertySources.attach(environment);
    return environment;
  }

  private double polls(ServerScheduler scheduler) {
    return Optional.ofNullable(
            checkMeters
                .find("streamarr.scheduler.checks")
                .tags("scheduler", scheduler.schedulerName(), "cause", "poll")
                .counter())
        .map(counter -> counter.count())
        .orElse(0.0);
  }

  private <T> T bean(Class<T> type) {
    return context.getBean(type);
  }
}
