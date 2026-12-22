package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerOverrides;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.jdbc.JdbcTaskRepository;
import com.github.kagkarlsson.scheduler.stats.StatsRegistry;
import com.streamarr.server.config.persistence.SecurityAuditActorSource;
import com.streamarr.server.domain.audit.AuditActor;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.KeyframeScanScheduledTasks;
import com.streamarr.server.domain.task.ProbeTaskRequest;
import com.streamarr.server.domain.task.SubtitleExtractionScheduledTasks;
import com.streamarr.server.fakes.FakeTaskRepository;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.scheduler.SchedulerChecks;
import com.streamarr.server.services.scheduler.ServerScheduler;
import com.streamarr.server.services.streaming.probe.ProbeCapacity;
import com.streamarr.server.services.subtitle.SubtitleExtractionCapacity;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

@Tag("UnitTest")
@DisplayName("Probe scheduling configuration")
class ProbeSchedulingConfigurationTest {

  private static final long BOUND_SECONDS = 5;
  private static final String PROBE_TABLE = JdbcTaskRepository.DEFAULT_TABLE_NAME;
  private static final SchedulerChecks CHECKS =
      SchedulerChecksFixture.defaultChecksBuilder().build();

  private final ProbeSchedulingConfiguration configuration = new ProbeSchedulingConfiguration();

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName("Should run scheduler executions on virtual threads when building a scheduler")
  void shouldRunSchedulerExecutionsOnVirtualThreadsWhenBuildingAScheduler(SchedulerBuilder builder)
      throws InterruptedException, ExecutionException {
    try (var executor = overrides(builder).executorService().orElseThrow()) {
      assertThat(executor.submit(() -> Thread.currentThread().isVirtual()).get()).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName("Should run scheduler executions as the System actor when building a scheduler")
  void shouldRunSchedulerExecutionsAsSystemActorWhenBuildingAScheduler(SchedulerBuilder builder)
      throws InterruptedException, ExecutionException, TimeoutException {
    try (var executor = overrides(builder).executorService().orElseThrow()) {
      var actor = executor.submit(() -> new SecurityAuditActorSource().currentActor());

      assertThat(actor.get(BOUND_SECONDS, TimeUnit.SECONDS)).contains(new AuditActor.System());
    }
  }

  // Each scheduler shuts down its executor when it stops, so schedulers must not share one.
  @Test
  @DisplayName(
      "Should keep running scheduler executions when another scheduler's executor shuts down")
  void shouldKeepRunningSchedulerExecutionsWhenAnotherSchedulersExecutorShutsDown()
      throws InterruptedException, ExecutionException, TimeoutException {
    var factory = overridesFactory(new DriverManagerDataSource());
    try (var first =
            factory
                .newOverrides(ServerScheduler.LIBRARY_OPERATION)
                .executorService()
                .orElseThrow();
        var second =
            factory
                .newOverrides(ServerScheduler.LIBRARY_OPERATION)
                .executorService()
                .orElseThrow()) {
      first.shutdown();

      var execution = second.submit(() -> true);

      assertThat(execution.get(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName(
      "Should leave the commit to the surrounding Spring transaction when a scheduler commits"
          + " inside one")
  void shouldLeaveTheCommitToTheSurroundingSpringTransactionWhenASchedulerCommitsInsideOne(
      SchedulerBuilder builder) throws SQLException {
    var applicationDataSource = new DriverManagerDataSource();
    var transactionConnection = mock(Connection.class);
    doThrow(new SQLException("The scheduler committed the surrounding transaction"))
        .when(transactionConnection)
        .commit();
    TransactionSynchronizationManager.bindResource(
        applicationDataSource, new ConnectionHolder(transactionConnection));
    var overrides = builder.overrides(overridesFactory(applicationDataSource));
    try (var _ = overrides.executorService().orElseThrow();
        var connection = overrides.dataSource().orElseThrow().getConnection()) {

      assertThat(((ConnectionProxy) connection).getTargetConnection())
          .isSameAs(transactionConnection);
      assertThatNoException().isThrownBy(connection::commit);
    } finally {
      TransactionSynchronizationManager.unbindResource(applicationDataSource);
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName(
      "Should leave the scheduler name and the builder to db-scheduler when building a scheduler")
  void shouldLeaveTheSchedulerNameAndTheBuilderToDbSchedulerWhenBuildingAScheduler(
      SchedulerBuilder builder) {
    var overrides = overrides(builder);
    try (var _ = overrides.executorService().orElseThrow()) {
      assertThat(overrides.schedulerName()).isEmpty();
      assertThat(overrides.builderCustomizer()).isEmpty();
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName("Should poll and send heartbeats on virtual threads when building a scheduler")
  void shouldPollAndSendHeartbeatsOnVirtualThreadsWhenBuildingAScheduler(SchedulerBuilder builder)
      throws InterruptedException, ExecutionException, TimeoutException {
    var overrides = overrides(builder);
    try (var poll = overrides.dueExecutor().orElseThrow();
        var housekeeper = overrides.housekeeperExecutor().orElseThrow()) {
      var polls = poll.submit(() -> Thread.currentThread().isVirtual());
      var heartbeats = housekeeper.submit(() -> Thread.currentThread().isVirtual());

      assertThat(polls.get(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
      assertThat(heartbeats.get(BOUND_SECONDS, TimeUnit.SECONDS)).isTrue();
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName("Should give the scheduler the probe task serializer when building a scheduler")
  void shouldGiveTheSchedulerTheProbeTaskSerializerWhenBuildingAScheduler(
      SchedulerBuilder builder) {
    var serializer = configuration.probeTaskSerializer();
    var overrides =
        builder.overrides(
            configuration.schedulerOverridesFactory(
                serializer, new DriverManagerDataSource(), jdbcCustomization(), CHECKS));
    try (var _ = overrides.executorService().orElseThrow()) {
      assertThat(overrides.serializer()).containsSame(serializer);
    }
  }

  @ParameterizedTest
  @EnumSource(SchedulerBuilder.class)
  @DisplayName("Should claim through the probe capacity customization when building a scheduler")
  void shouldClaimThroughTheProbeCapacityCustomizationWhenBuildingAScheduler(
      SchedulerBuilder builder) {
    var customization = jdbcCustomization();
    var overrides =
        builder.overrides(
            configuration.schedulerOverridesFactory(
                configuration.probeTaskSerializer(),
                new DriverManagerDataSource(),
                customization,
                CHECKS));
    try (var _ = overrides.executorService().orElseThrow()) {
      assertThat(overrides.jdbcCustomization()).containsSame(customization);
    }
  }

  @Test
  @DisplayName("Should round-trip a probe task request when serializing task data")
  void shouldRoundTripAProbeTaskRequestWhenSerializingTaskData() {
    var serializer = configuration.probeTaskSerializer();
    var request =
        ProbeTaskRequest.builder()
            .mediaFileId(UUID.randomUUID())
            .libraryId(UUID.randomUUID())
            .filepathUri("file:///library/movie.mkv")
            .snapshot(new SourceFileSnapshot(1234, Instant.parse("2026-09-11T10:00:00.123456789Z")))
            .probeVersion(1)
            .build();

    var restored = serializer.deserialize(ProbeTaskRequest.class, serializer.serialize(request));

    assertThat(new JsonMapper().readTree(serializer.serialize(request)).isObject()).isTrue();
    assertThat(restored).isEqualTo(request);
  }

  @Test
  @DisplayName(
      "Should leave the probe executions in progress out of the free probe capacity when"
          + " db-scheduler sets the probe scheduler's threads")
  void
      shouldLeaveTheProbeExecutionsInProgressOutOfTheFreeProbeCapacityWhenDbSchedulerSetsThreads() {
    var environment =
        new MockEnvironment()
            .withProperty("db-scheduler.threads", "8")
            .withProperty("db-scheduler.polling-strategy", "lock-and-fetch")
            .withProperty("db-scheduler.polling-strategy-upper-limit-fraction-of-threads", "1.0");
    var customization =
        configuration.probeCapacityJdbcCustomization(
            () ->
                ProbeCapacity.builder()
                    .freeBackgroundProbeUnits(3)
                    .freeKeyframePacketScanUnits(1)
                    .build(),
            new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()),
            () -> SubtitleExtractionCapacity.NONE,
            CHECKS,
            environment);

    // Two of the eight threads run probe executions, so db-scheduler asks for at most six probes.
    assertThat(customization.createGenericSelectForUpdateQuery(PROBE_TABLE, 6, "", true))
        .endsWith(" LIMIT 1");
    // One of the scan scheduler's sixteen threads runs a scan that no worker runs yet.
    assertThat(
            customization.createGenericSelectForUpdateQuery(
                KeyframeScanScheduledTasks.TABLE_NAME, 15, "", false))
        .endsWith(" LIMIT 0");
  }

  @Test
  @DisplayName("Should claim scans against the configured scheduler ceiling when a scan is running")
  void shouldClaimScansAgainstConfiguredSchedulerCeilingWhenAScanIsRunning() {
    var environment =
        new MockEnvironment()
            .withProperty("probe.keyframe-packet-scan-scheduler-threads", "2")
            .withProperty("db-scheduler.polling-strategy", "lock-and-fetch")
            .withProperty("db-scheduler.polling-strategy-upper-limit-fraction-of-threads", "1.0");
    var customization =
        configuration.probeCapacityJdbcCustomization(
            () -> ProbeCapacity.builder().freeKeyframePacketScanUnits(2).build(),
            new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()),
            () -> SubtitleExtractionCapacity.NONE,
            CHECKS,
            environment);

    assertThat(
            customization.createGenericSelectForUpdateQuery(
                KeyframeScanScheduledTasks.TABLE_NAME, 1, "", false))
        .endsWith(" LIMIT 1");
  }

  @Test
  @DisplayName(
      "Should claim extractions against the configured extraction scheduler threads when an"
          + " extraction is running")
  void
      shouldClaimExtractionsAgainstTheConfiguredExtractionSchedulerThreadsWhenAnExtractionIsRunning() {
    var environment =
        new MockEnvironment()
            .withProperty("subtitle-extraction.scheduler-threads", "3")
            .withProperty("db-scheduler.polling-strategy", "lock-and-fetch")
            .withProperty("db-scheduler.polling-strategy-upper-limit-fraction-of-threads", "1.0");
    var customization =
        configuration.probeCapacityJdbcCustomization(
            () -> ProbeCapacity.NONE,
            new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()),
            () -> SubtitleExtractionCapacity.builder().freeUnits(2).build(),
            CHECKS,
            environment);

    // One of the three threads runs an extraction that no worker runs yet.
    assertThat(
            customization.createGenericSelectForUpdateQuery(
                SubtitleExtractionScheduledTasks.TABLE_NAME, 2, "", true))
        .endsWith(" LIMIT 1");
  }

  // A playback probe whose wake-up is lost waits for the probe scheduler's next poll.
  @ParameterizedTest
  @CsvSource({"PT5S, PT3S", "PT30S, PT15S", "PT5.001S, PT15S"})
  @DisplayName(
      "Should refuse to build the probe scheduler when its polling interval is more than a third of"
          + " the probe wait limit")
  void shouldRefuseToBuildTheProbeSchedulerWhenItsPollingIntervalIsMoreThanAThirdOfTheWaitLimit(
      Duration pollingInterval, Duration probeWaitLimit) {
    assertThatThrownBy(() -> probeScheduler(pollingInterval, probeWaitLimit))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("db-scheduler.polling-interval")
        .hasMessageContaining("streaming.probe-wait-limit")
        .hasMessageContaining("a third");
  }

  @ParameterizedTest
  @CsvSource({"PT5S, PT15S", "PT1S, PT3S"})
  @DisplayName(
      "Should build the probe scheduler when its polling interval is at most a third of the probe"
          + " wait limit")
  void shouldBuildTheProbeSchedulerWhenItsPollingIntervalIsAtMostAThirdOfTheProbeWaitLimit(
      Duration pollingInterval, Duration probeWaitLimit) {
    assertThat(probeScheduler(pollingInterval, probeWaitLimit)).isNotNull();
  }

  private Scheduler probeScheduler(Duration pollingInterval, Duration probeWaitLimit) {
    var properties = new DbSchedulerProperties();
    properties.setPollingInterval(pollingInterval);
    var dataSource = new DriverManagerDataSource();
    var factory = overridesFactory(dataSource);
    return configuration.probeScheduler(
        properties,
        StreamingProperties.builder().probeWaitLimit(probeWaitLimit).build(),
        configuration.dbSchedulerOverrides(factory),
        factory,
        StatsRegistry.NOOP,
        dataSource,
        List.of(),
        List.of(),
        new FakeTaskRepository());
  }

  private DbSchedulerOverrides overrides(SchedulerBuilder builder) {
    return builder.overrides(overridesFactory(new DriverManagerDataSource()));
  }

  private SchedulerOverridesFactory overridesFactory(DataSource dataSource) {
    return configuration.schedulerOverridesFactory(
        configuration.probeTaskSerializer(), dataSource, jdbcCustomization(), CHECKS);
  }

  private static ProbeCapacityJdbcCustomization jdbcCustomization() {
    return ProbeCapacityJdbcCustomization.builder()
        .capacitySource(() -> ProbeCapacity.NONE)
        .playbackProbeClaims(new PlaybackProbeClaims(System::nanoTime, new SimpleMeterRegistry()))
        .extractionCapacitySource(() -> SubtitleExtractionCapacity.NONE)
        .checks(CHECKS)
        .probeSchedulerUpperLimit(1)
        .scanSchedulerUpperLimit(1)
        .extractionSchedulerUpperLimit(1)
        .build();
  }

  // The probe scheduler builds from the overrides bean, and every other scheduler makes its own.
  @RequiredArgsConstructor
  private enum SchedulerBuilder {
    EVERY_OTHER_SCHEDULER(factory -> factory.newOverrides(ServerScheduler.LIBRARY_OPERATION)),
    PROBE_SCHEDULER(new ProbeSchedulingConfiguration()::dbSchedulerOverrides);

    private final Function<SchedulerOverridesFactory, DbSchedulerOverrides> overrides;

    DbSchedulerOverrides overrides(SchedulerOverridesFactory factory) {
      return overrides.apply(factory);
    }
  }
}
