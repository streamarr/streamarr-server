package com.streamarr.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.boot.config.DbSchedulerProperties;
import com.github.kagkarlsson.scheduler.jdbc.DefaultJdbcCustomization;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeBitrateScanRepository;
import com.streamarr.server.fakes.FakeLibraryOperationRepository;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fakes.UnreachableDataSource;
import com.streamarr.server.fixtures.ArtworkFixture;
import com.streamarr.server.fixtures.SchedulerChecksFixture;
import com.streamarr.server.properties.ProbeSchedulingProperties;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.services.library.BitrateScanExecution;
import com.streamarr.server.services.library.KeyframePacketScanExecution;
import com.streamarr.server.services.library.LibraryOperationExecution;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.SmartLifecycle;

@Tag("UnitTest")
@DisplayName("Background scheduler stop tests")
class BackgroundSchedulerStopTest {

  private static final long BOUND_SECONDS = 5;

  // Spring calls the stops of one phase one after another, so a stop that ran on Spring's thread
  // would hold up every stop after it.
  @ParameterizedTest
  @MethodSource("backgroundSchedulers")
  @DisplayName(
      "Should run the stop's callback on a thread other than Spring's when Spring stops a"
          + " background scheduler")
  void shouldRunTheStopsCallbackOnAThreadOtherThanSpringsWhenSpringStopsABackgroundScheduler(
      SmartLifecycle scheduler) throws InterruptedException, ExecutionException, TimeoutException {
    var callback = new CompletableFuture<Thread>();

    scheduler.stop(() -> callback.complete(Thread.currentThread()));

    assertThat(callback.get(BOUND_SECONDS, TimeUnit.SECONDS)).isNotSameAs(Thread.currentThread());
  }

  static Stream<Named<SmartLifecycle>> backgroundSchedulers() {
    return Stream.of(
        Named.of("the library operation scheduler", libraryOperationScheduler()),
        Named.of("the artwork schedulers", artworkSchedulers()),
        Named.of("the keyframe packet scan scheduler", keyframePacketScanScheduler()),
        Named.of("the subtitle extraction scheduler", subtitleExtractionScheduler()),
        Named.of(
            "the probe scheduler",
            new ProbeSchedulerStop(
                Scheduler.create(new UnreachableDataSource()).threads(1).build())));
  }

  private static LibraryOperationScheduler libraryOperationScheduler() {
    return LibraryOperationScheduler.builder()
        .schedulerProperties(new DbSchedulerProperties())
        .overridesFactory(overridesFactory())
        .dataSource(new UnreachableDataSource())
        .execution(
            LibraryOperationExecution.builder()
                .libraryOperations(new FakeLibraryOperationRepository(new FakeLibraryRepository()))
                .build())
        .threads(1)
        .clock(Clock.systemUTC())
        .build();
  }

  private static ArtworkPrioritySchedulers artworkSchedulers() {
    return ArtworkPrioritySchedulers.builder()
        .primary(artworkScheduler(ArtworkPriority.PRIMARY))
        .background(artworkScheduler(ArtworkPriority.BACKGROUND))
        .build();
  }

  private static ArtworkScheduler artworkScheduler(ArtworkPriority priority) {
    var artwork = ArtworkFixture.builder().build();
    return ArtworkScheduler.builder()
        .schedulerProperties(new DbSchedulerProperties())
        .overridesFactory(overridesFactory())
        .dataSource(new UnreachableDataSource())
        .transactionManager(new FakeTransactionManager())
        .stepsRunner(artwork.stepsRunner())
        .requests(artwork.requests())
        .tableName(priority.name().toLowerCase() + "_artwork_scheduled_tasks")
        .taskName(priority.name().toLowerCase() + "-artwork-steps")
        .threads(1)
        .clock(Clock.systemUTC())
        .listeners(List.of())
        .build();
  }

  private static KeyframePacketScanScheduler keyframePacketScanScheduler() {
    var meterRegistry = new SimpleMeterRegistry();
    return KeyframePacketScanScheduler.builder()
        .schedulerProperties(new DbSchedulerProperties())
        .overridesFactory(overridesFactory())
        .dataSource(new UnreachableDataSource())
        .transactionManager(new FakeTransactionManager())
        .execution(
            KeyframePacketScanExecution.builder()
                .eventPublisher(new CapturingEventPublisher())
                .transactionManager(new FakeTransactionManager())
                .meterRegistry(meterRegistry)
                .build())
        .bitrateScanExecution(BitrateScanExecution.builder().meterRegistry(meterRegistry).build())
        .outcomes(new FakeMediaFileContainerInfoRepository())
        .bitrateScans(new FakeBitrateScanRepository())
        .meterRegistry(meterRegistry)
        .properties(new ProbeSchedulingProperties(null, null, null))
        .clock(Clock.systemUTC())
        .build();
  }

  private static SubtitleExtractionScheduler subtitleExtractionScheduler() {
    return SubtitleExtractionScheduler.builder()
        .schedulerProperties(new DbSchedulerProperties())
        .overridesFactory(overridesFactory())
        .dataSource(new UnreachableDataSource())
        .transactionManager(new FakeTransactionManager())
        .execution(SubtitleExtractionExecution.builder().build())
        .extractions(new FakeSubtitleExtractionRepository())
        .probeProperties(new ProbeSchedulingProperties(null, null, null))
        .properties(SubtitleExtractionProperties.builder().build())
        .clock(Clock.systemUTC())
        .eventPublisher(new CapturingEventPublisher())
        .build();
  }

  private static SchedulerOverridesFactory overridesFactory() {
    return SchedulerOverridesFactory.builder()
        .serializer(Serializer.DEFAULT_JAVA_SERIALIZER)
        .dataSource(new UnreachableDataSource())
        .jdbcCustomization(new DefaultJdbcCustomization(false))
        .checks(SchedulerChecksFixture.defaultChecksBuilder().build())
        .build();
  }
}
