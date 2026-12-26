package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.JobAttemptPauserFixture.jobAttemptPauserBuilder;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.fixtures.StreamSessionFixture.remuxDecisionBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ProbeExecutionRequest;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.ProbePriority;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fixtures.Fmp4Fixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.fixtures.UnservedSegmentsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.delivery.AnsweredWithoutSegmentMetrics;
import com.streamarr.server.services.streaming.delivery.PassedOverAudioSegments;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.probe.RemoteFfprobeService;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real-FFmpeg proof of ADR 0019's recovery contract: after a producer dies mid-stream, a
 * replacement starts at the requested segment and its timestamps, set by input {@code -ss} with
 * {@code -copyts} and {@code -start_at_zero}, continue on media time.
 */
@Tag("SmokeTest")
@DisplayName("HLS Recovery Continuity Smoke Tests")
class HlsRecoveryContinuitySmokeTest {

  private static final Path TEST_VIDEO =
      Path.of("src/test/resources/BigBuckBunny_320x180_10s.mp4").toAbsolutePath();
  private static final int SEGMENT_DURATION_SECONDS = 2;

  private Path segmentFolder;
  private LocalSegmentStore segmentStore;
  private RemoteTranscodeExecutor transcodeExecutor;
  private WorkerStreamingSmokeFixture workerFixture;
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private ProducerLifecycleService lifecycle;
  private SegmentDeliveryCoordinator coordinator;
  @TempDir private Path temporaryDirectory;
  private Path testVideo;
  private MediaProbe mediaProbe;

  @BeforeEach
  void setUp() throws Exception {
    assertThat(TEST_VIDEO).isRegularFile();
    var sourceRoot = Files.createDirectory(temporaryDirectory.resolve("media"));
    testVideo = Files.copy(TEST_VIDEO, sourceRoot.resolve(TEST_VIDEO.getFileName()));
    var segmentBaseDir = Files.createDirectory(temporaryDirectory.resolve("segments"));
    segmentFolder = segmentBaseDir.resolve("server");
    segmentStore = new LocalSegmentStore(segmentFolder);
    workerFixture =
        WorkerStreamingSmokeFixture.builder()
            .sourceRoot(sourceRoot)
            .segmentStore(segmentStore)
            .build();
    workerFixture.start();
    mediaProbe =
        switch (new RemoteFfprobeService(
                workerFixture.workerSessions(), workerFixture.sourceNamespaceId(), sourceRoot)
            .probe(
                ProbeExecutionRequest.builder()
                    .sourcePath(testVideo)
                    .attemptId(UUID.randomUUID())
                    .probeVersion(ProbeVersion.CURRENT)
                    .priority(ProbePriority.BACKGROUND)
                    .build())) {
          case ProbeOutcome.Success success -> success.mediaProbe();
          case ProbeOutcome.Failure failure -> throw new AssertionError(failure);
        };
    transcodeExecutor =
        new RemoteTranscodeExecutor(
            workerFixture.workerSessions(),
            workerFixture.sourceNamespaceId(),
            testVideo.getParent());
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(Duration.ofSeconds(SEGMENT_DURATION_SECONDS))
            .sessionTimeout(Duration.ofSeconds(60))
            .producerStallThreshold(Duration.ofSeconds(10))
            .build();
    var jobAttemptPauser =
        jobAttemptPauserBuilder()
            .jobAttemptControl(transcodeExecutor)
            .pauseCommands(transcodeExecutor)
            .runtimeRegistry(runtimeRegistry)
            .properties(properties)
            .build();
    lifecycle =
        ProducerLifecycleService.builder()
            .connectedWorkers(transcodeExecutor)
            .jobAttemptControl(transcodeExecutor)
            .unservedSegments(UnservedSegmentsFixture.unservedSegments())
            .eventPublisher(new CapturingEventPublisher())
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .sessionMutex(new MutexFactory<>())
            .jobAttemptPauser(jobAttemptPauser)
            .build();
    workerFixture.creditUploadsTo(
        new MediaSegmentPublicationListener(runtimeRegistry, jobAttemptPauser));
    coordinator =
        SegmentDeliveryCoordinator.builder()
            .segmentStore(segmentStore)
            .producerLifecycle(lifecycle)
            .heldRequests(workerFixture.workerSessions().heldSegmentRequests())
            .eventPublisher(new CapturingEventPublisher())
            .unservedSegments(UnservedSegmentsFixture.unservedSegments())
            .runtimeRegistry(runtimeRegistry)
            .passedOverAudioSegments(new PassedOverAudioSegments(runtimeRegistry))
            .answeredWithoutSegment(new AnsweredWithoutSegmentMetrics(new SimpleMeterRegistry()))
            .nanoClock(System::nanoTime)
            .build();
  }

  @AfterEach
  void tearDown() {
    if (workerFixture == null) {
      return;
    }

    workerFixture.stopStreamSessionsAndClose(
        runtimeRegistry.findAll().stream().map(StreamSession::getRegistration).toList());
  }

  @Test
  @DisplayName("Should continue the absolute timeline when a dead producer is replaced")
  void shouldContinueAbsoluteTimelineWhenDeadProducerIsReplaced() throws Exception {
    var session = startedSession();
    assertThat(session.getHandle().orElseThrow().processId()).isEmpty();
    var sessionId = session.getStreamSessionId();
    await()
        .atMost(30, TimeUnit.SECONDS)
        .until(() ->
            segmentStore.segmentExists(reg(sessionId), "segment0.m4s")
                && segmentStore.segmentExists(reg(sessionId), "segment1.m4s"));

    killProducerAndDropSegmentsFrom(session, 2);

    var delivery =
        coordinator.deliver(reg(sessionId), StreamSession.defaultVariant(), "segment2.m4s");

    assertThat(delivery).isInstanceOf(SegmentDelivery.Ready.class);
    var replacementCommand =
        workerFixture
            .worker()
            .commandFor(session.getHandle().orElseThrow().attemptId())
            .orElseThrow();
    assertThat(replacementCommand)
        .containsSubsequence("-ss", String.valueOf(2 * SEGMENT_DURATION_SECONDS));

    // fMP4 output adds no muxer offset, so each job attempt's timestamps are media time itself.
    var initialTimestamps = packetTimestamps(sessionId, "segment0.m4s");
    var lastTimestampBeforeDeath = packetTimestamps(sessionId, "segment1.m4s").getLast();
    var replacementTimestamps = packetTimestamps(sessionId, "segment2.m4s");
    assertThat(initialTimestamps.getFirst()).isCloseTo(0.0, offset(0.1));
    assertThat(replacementTimestamps.getFirst())
        .isCloseTo(2.0 * SEGMENT_DURATION_SECONDS, offset(0.5));
    assertThat(replacementTimestamps.getFirst())
        .isGreaterThanOrEqualTo(lastTimestampBeforeDeath - 0.1);

    // The replacement emits a contiguous run from the requested index, never a lone segment.
    await()
        .atMost(30, TimeUnit.SECONDS)
        .until(() -> segmentStore.segmentExists(reg(sessionId), "segment3.m4s"));
  }

  @Test
  @DisplayName("Should keep the stored initialization segment when a dead producer is replaced")
  void shouldKeepStoredInitializationSegmentWhenDeadProducerIsReplaced() throws Exception {
    var session = startedSession();
    var sessionId = session.getStreamSessionId();
    await()
        .atMost(30, TimeUnit.SECONDS)
        .until(() ->
            segmentStore.segmentExists(reg(sessionId), "init.mp4")
                && segmentStore.segmentExists(reg(sessionId), "segment0.m4s"));
    var storedInitialization = StoredSegments.bytes(segmentStore, sessionId, "init.mp4");

    killProducerAndDropSegmentsFrom(session, 1);

    var delivery =
        coordinator.deliver(reg(sessionId), StreamSession.defaultVariant(), "segment1.m4s");

    assertThat(delivery)
        .as("the replacement attempt's initialization segment matched the stored one")
        .isInstanceOf(SegmentDelivery.Ready.class);
    assertThat(StoredSegments.bytes(segmentStore, sessionId, "init.mp4"))
        .isEqualTo(storedInitialization);
    var recoveredMedia = decodableMediaFile(sessionId, "segment1.m4s");

    assertThat(workerFixture.worker().decodedVideoFrameCount(recoveredMedia))
        .as("recovered initialization and media fragment must decode together")
        .isPositive();
  }

  private StreamSession startedSession() {
    var session =
        defaultSessionBuilder()
            .sourcePath(testVideo)
            .mediaProbe(mediaProbe)
            .transcodeDecision(
                remuxDecisionBuilder().videoSource(mediaProbe.videoPlaybackFacts()).build())
            .build();
    runtimeRegistry.register(session);
    segmentStore.acceptSegmentsOf(session.getRegistration());
    lifecycle.startListedVariant(session, firstListedVariant(session));
    return session;
  }

  /**
   * Forces the recovery precondition deterministically: the producer is dead (killed if still
   * alive, completed otherwise) and the advertised segments from {@code firstMissingIndex} on are
   * absent — the same observable state as a mid-stream crash.
   */
  private void killProducerAndDropSegmentsFrom(StreamSession session, int firstMissingIndex)
      throws Exception {
    workerFixture.worker().killProducer(session.getHandle().orElseThrow().attemptId());
    await()
        .atMost(10, TimeUnit.SECONDS)
        .until(() ->
            !transcodeExecutor.isRunning(
                session.getRegistration(), StreamSession.defaultVariant()));

    var sessionFolder = StreamSessionFolders.onlyIn(segmentFolder);
    for (var index = firstMissingIndex; index < 16; index++) {
      Files.deleteIfExists(sessionFolder.resolve(SegmentNames.mediaSegmentName(index)));
    }
  }

  private List<Double> packetTimestamps(UUID sessionId, String segmentName) throws Exception {
    return workerFixture.worker().packetTimestamps(decodableMediaFile(sessionId, segmentName));
  }

  private Path decodableMediaFile(UUID sessionId, String segmentName) throws Exception {
    var media = temporaryDirectory.resolve("decodable-" + segmentName + ".mp4");
    return Files.write(
        media, Fmp4Fixture.withInitializationSegment(segmentStore, reg(sessionId), segmentName));
  }
}
