package com.streamarr.server.services.library;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.streamarr.server.exceptions.ProbeTaskSchedulingException;
import com.streamarr.server.fakes.FakeLibraryRepository;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.ReportingLibraryWatcher;
import com.streamarr.server.properties.LibraryScanProperties;
import com.streamarr.server.properties.NatsProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.subtitle.SubtitleExtractionQueue;
import com.streamarr.server.services.validation.IgnoredFileValidator;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("IntegrationTest")
@DisplayName("Reported File Changes Integration Tests")
class ReportedFileChangesIT {

  // JetStream delivers an unacknowledged message again once its 30-second ack wait ends.
  private static final Duration REDELIVERY_BOUND = Duration.ofSeconds(60);

  @TempDir Path folder;

  private final FakeLibraryRepository libraries = new FakeLibraryRepository();
  private final AtomicInteger attempts = new AtomicInteger();
  private final CountDownLatch secondAttempt = new CountDownLatch(2);
  private NatsServerContainer nats;
  private NatsMessaging serverInstance;
  private UUID libraryId;
  private Path path;

  @BeforeEach
  void setUp() {
    nats = NatsServerContainer.dedicated();
    nats.start();
    libraryId =
        libraries
            .save(
                LibraryFixtureCreator.buildFakeLibrary().toBuilder()
                    .filepathUri(FilepathCodec.encode(folder))
                    .build())
            .getId();
    path = folder.resolve("Movie (2024).mkv");
    serverInstance = new NatsMessaging(new NatsProperties(nats.url()));
  }

  @AfterEach
  void tearDown() {
    serverInstance.stop();
    nats.stop();
  }

  @Test
  @DisplayName("Should deliver a change again when its probe request cannot read the file")
  void shouldDeliverAChangeAgainWhenItsProbeRequestCannotReadTheFile() throws Exception {
    startFailingFirstWith(new ProbeTaskSchedulingException(UUID.randomUUID(), new IOException()));
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      watcher.reportChanged(libraryId, path);

      assertThat(secondAttempt.await(REDELIVERY_BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
      watcher.awaitHandled();
    }

    assertThat(attempts).hasValue(2);
  }

  @Test
  @DisplayName(
      "Should stop delivering a change and apply a later change to its path when processing fails"
          + " for another reason")
  void shouldStopDeliveringAChangeAndApplyALaterChangeToItsPathWhenProcessingFailsForAnotherReason()
      throws Exception {
    startFailingFirstWith(new IllegalStateException("The change cannot be processed."));
    try (var watcher = ReportingLibraryWatcher.connect(nats)) {
      watcher.reportChanged(libraryId, path);
      watcher.awaitHandled();
      assertThat(attempts).hasValue(1);

      watcher.reportChanged(libraryId, path);
      watcher.awaitHandled();
    }

    assertThat(attempts).hasValue(2);
  }

  // Processing fails with the failure at the first attempt and succeeds at every later one.
  private void startFailingFirstWith(RuntimeException failure) {
    var libraryManagementService = mock(LibraryManagementService.class);
    doAnswer(
            _ -> {
              secondAttempt.countDown();
              if (attempts.incrementAndGet() == 1) {
                throw failure;
              }

              return null;
            })
        .when(libraryManagementService)
        .processDiscoveredFile(any(), any());
    ReportedFileChanges.builder()
        .nats(serverInstance)
        .libraries(libraries)
        .libraryManagementService(libraryManagementService)
        .ignoredFileValidator(new IgnoredFileValidator(new LibraryScanProperties(null, null, null)))
        .subtitleExtractionQueue(mock(SubtitleExtractionQueue.class))
        .build();
    serverInstance.start();
  }
}
