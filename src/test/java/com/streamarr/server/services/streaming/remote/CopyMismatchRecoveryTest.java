package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.PlaybackFormatChange;
import com.streamarr.server.services.streaming.PlaybackSessionService;
import com.streamarr.server.services.streaming.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.ProbeTimeoutRace.Pause;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Tag("UnitTest")
@Timeout(40)
class CopyMismatchRecoveryTest {
  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final String LABEL = StreamSession.defaultVariant();
  private static final String REQUEST = "segment0.m4s";

  private final FakeRuntimeStreamSessionRegistry sessions = new FakeRuntimeStreamSessionRegistry();
  private final FakeCreatingStreamingService streams = new FakeCreatingStreamingService(sessions);
  private final ConcurrentLinkedQueue<Runnable> scheduled = new ConcurrentLinkedQueue<>();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(streams).maximumFormatAttempts(4).executor(scheduled::add).build();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final HeldSegmentRequests held = new HeldSegmentRequests(meters);
  private final CapturingEventPublisher events = new CapturingEventPublisher();

  private final WorkerServices registry =
      WorkerServices.builder()
          .configuration(
              WorkerSessionServerConfiguration.builder()
                  .probeCancellationTimeout(Duration.ofMillis(50))
                  .build())
          .meterRegistry(meters)
          .heldRequests(held)
          .eventPublisher(this::publish)
          .build();
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(transport(), SOURCE_NAMESPACE_ID, Path.of("/media")))
          .eventPublisher(this::publish)
          .segmentStore(new FakeSegmentStore())
          .runtimeRegistry(sessions)
          .properties(StreamingProperties.builder().build())
          .heldRequests(held)
          .build();
  private final StartPlaybackSessionCommand start =
      startPlaybackBuilder()
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
          .build();
  private final PlaybackSessionSnapshot first = acceptedPlayback(playback.start(start));
  private final UUID stream = first.currentFormatAttempt().streamSessionId();

  private final ProbeTimeoutRace primary = new ProbeTimeoutRace(registry);
  private final UUID spare = UUID.randomUUID();
  private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();
  private UUID spareSession;

  private void publish(Object event) {
    events.publishEvent(event);
    if (event instanceof VideoCopyOutputMismatchEvent failure) {
      playback.onVideoCopyOutputMismatch(failure);
    }
  }

  // The server normally creates its registry privately. Forward its query and dispatch calls
  // to the one whose worker reports we can gate without a socket.
  private WorkerSessionServer transport() {
    var transport = mock(WorkerSessionServer.class);
    when(transport.dispatch(any(), any()))
        .thenAnswer(i -> registry.placement.dispatch(i.getArgument(0), i.getArgument(1)));
    when(transport.dispatchTo(any(), any(), any()))
        .thenAnswer(
            i ->
                registry.placement.dispatchTo(
                    i.getArgument(0), i.getArgument(1), i.getArgument(2)));
    when(transport.eligibleWorkers(any(), any(), any()))
        .thenAnswer(
            i ->
                registry.placement.eligibleWorkers(
                    i.getArgument(0), i.getArgument(1), i.getArgument(2)));
    when(transport.availableSlots(any(), any(), any()))
        .thenAnswer(
            i ->
                registry.placement.availableSlots(
                    i.getArgument(0), i.getArgument(1), i.getArgument(2)));
    when(transport.availableSlots(any()))
        .thenAnswer(i -> registry.placement.availableSlots(i.getArgument(0)));
    when(transport.runningExecutionTarget(any(), any()))
        .thenAnswer(
            i -> registry.control.runningExecutionTarget(i.getArgument(0), i.getArgument(1)));
    when(transport.isRunning(any(), any()))
        .thenAnswer(i -> registry.control.isRunning(i.getArgument(0), i.getArgument(1)));
    when(transport.stopVariant(any(), any(), any()))
        .thenAnswer(
            i ->
                registry.control.stopVariant(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
    when(transport.terminalFailure(any()))
        .thenAnswer(i -> registry.jobs.terminalFailure(i.getArgument(0)));
    when(transport.hasHardwareEncoderFailed(any(), any()))
        .thenAnswer(
            i -> registry.jobs.hasHardwareEncoderFailed(i.getArgument(0), i.getArgument(1)));
    when(transport.refusedCopyStart(any()))
        .thenAnswer(i -> registry.jobs.refusedCopyStart(i.getArgument(0)));
    when(transport.hasConnectedWorker(any()))
        .thenAnswer(i -> registry.placement.hasConnectedWorker(i.getArgument(0)));
    when(transport.encoders(any(), any()))
        .thenAnswer(i -> registry.placement.encoders(i.getArgument(0), i.getArgument(1)));
    return transport;
  }

  @BeforeEach
  void startCopy() throws Exception {
    rig.lifecycle().startFirstListedVariant(sessions.findById(stream).orElseThrow());
    assertThat(first.formatAttemptCount()).isOne();
    assertThat(first.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(primary.job().getDecision().getMode()).isEqualTo(TranscodeMode.TRANSCODE_MODE_REMUX);
    var worker =
        registration(spare, softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"));
    spareSession = registry.connections.register(spare, worker, collecting(commands));
    streams.beforeNextDestroy(() -> registry.control.destroyStreamSession(stream));
  }

  @AfterEach
  void close() {
    playback.close();
    registry.connections.close();
  }

  @Test
  @DisplayName("Should start Auto once when the probe expires during mismatch classification")
  void shouldStartAutoOnceWhenTheProbeExpiresDuringMismatchClassification() throws Exception {
    try (var request = delivery(REQUEST)) {
      await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
      try (var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
        report.awaitDrain();
        assertThat(request.isDone()).isFalse();
        assertThat(report.finish()).isEqualTo(new ReportedJobAttemptEnd.Released(primary.job()));
      }

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts()).isEmpty();
    }

    assertAutoRecovery(primary.job());
  }

  @Test
  @DisplayName(
      "Should recover in Auto when another delivery replaces the copy during classification")
  void shouldRecoverInAutoWhenAnotherDeliveryReplacesTheCopyDuringClassification()
      throws Exception {
    try (var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
      report.awaitDrain();
      assertThat(registry.jobs.terminalFailure(stream)).isEmpty();
      try (var independent = delivery("segment1.m4s")) {
        var copy = awaitReplacement(independent);
        assertThat(report.finish()).isEqualTo(new ReportedJobAttemptEnd.Released(primary.job()));
        assertThat(independent.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertThat(handle().attemptId()).isEqualTo(fromProto(copy.getJobAttemptId()));
        assertThat(
                commands.stream()
                    .filter(EstablishWorkerSessionResponse::hasStopVariant)
                    .map(command -> command.getStopVariant().getJobAttemptId()))
            .containsExactly(copy.getJobAttemptId());
      }
    }

    assertAutoRecovery(primary.job());
  }

  @Test
  @DisplayName(
      "Should recover from the replacement copy's own mismatch when the probe drains first")
  void shouldRecoverFromTheReplacementCopysOwnMismatchWhenTheProbeDrainsFirst() throws Exception {
    try (var request = delivery(REQUEST)) {
      await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
      try (var report = primary.pauseMismatch(Pause.READING_ID)) {
        report.awaitDrain();
        var copy = awaitReplacement(request);
        assertThat(report.finish()).isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
        assertThat(registry.jobs.terminalFailure(stream)).isEmpty();
        assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
        assertThat(scheduled).isEmpty();
        assertThat(registry.control.isRunning(stream, LABEL)).isTrue();

        var mismatch =
            JobAttemptFailed.newBuilder()
                .setJobAttemptId(copy.getJobAttemptId())
                .setFailure(JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)
                .build();
        assertThat(registry.reports.failJobAttempt(spare, spareSession, mismatch))
            .isEqualTo(new ReportedJobAttemptEnd.Released(copy));
        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertAutoRecovery(copy);
      }
    }
  }

  private BoundedTask<SegmentDelivery> delivery(String segment) {
    return BoundedTask.start(() -> rig.coordinator().deliver(stream, LABEL, segment));
  }

  private TranscodeHandle handle() {
    return sessions.findById(stream).orElseThrow().getHandle().orElseThrow();
  }

  private List<VariantJob> starts() {
    return commands.stream()
        .filter(EstablishWorkerSessionResponse::hasStartVariant)
        .map(command -> command.getStartVariant().getJob())
        .toList();
  }

  private VariantJob awaitReplacement(BoundedTask<SegmentDelivery> request) throws Exception {
    await()
        .atMost(BOUND)
        .until(() -> !starts().isEmpty() && request.isAwaitingALatchWithDeadline());
    assertThat(starts()).hasSize(1);
    var copy = starts().getFirst();
    assertThat(copy.getDecision().getMode()).isEqualTo(TranscodeMode.TRANSCODE_MODE_REMUX);
    assertThat(copy.getJobAttemptId()).isNotEqualTo(primary.job().getJobAttemptId());
    assertThat(fromProto(copy.getStreamSessionId())).isEqualTo(stream);
    assertThat(handle().attemptId()).isEqualTo(fromProto(copy.getJobAttemptId()));
    assertThat(handle().status()).isEqualTo(TranscodeStatus.ACTIVE);
    return copy;
  }

  private void assertAutoRecovery(VariantJob failed) {
    assertThat(handle().status()).isEqualTo(TranscodeStatus.FAILED);
    assertThat(registry.control.isRunning(stream, LABEL)).isFalse();
    assertThat(registry.jobs.terminalFailure(stream)).contains(TranscodeFailure.OUTPUT_MISMATCH);
    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
        .containsExactly(
            new VideoCopyOutputMismatchEvent(stream, fromProto(failed.getJobAttemptId()), LABEL));
    assertThat(scheduled).hasSize(1);
    scheduled.remove().run();

    var next = playback.access(playbackRequest(first, start)).orElseThrow();
    assertThat(next.formatAttemptCount()).isEqualTo(2);
    assertThat(next.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(next.formatChange()).contains(PlaybackFormatChange.COPY_FAILED);
    assertThat(next.currentFormatAttempt()).isInstanceOf(PlaybackFormatAttempt.Ready.class);
    var changed = next.currentFormatAttempt().streamSessionId();
    assertThat(changed).isNotEqualTo(stream);
    assertThat(sessions.findById(stream)).isEmpty();
    assertThat(registry.jobs.terminalFailure(stream)).isEmpty();
    assertEncodeOnSpare(changed);
  }

  private void assertEncodeOnSpare(UUID changed) {
    var previousStarts = starts().size();
    var child = sessions.findById(changed).orElseThrow();
    rig.lifecycle().startFirstListedVariant(child);
    assertThat(starts()).hasSize(previousStarts + 1);
    var encode = starts().getLast();
    assertThat(encode.getDecision().getMode())
        .isEqualTo(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    assertThat(fromProto(encode.getStreamSessionId())).isEqualTo(changed);
    var handle = child.getHandle().orElseThrow();
    assertThat(handle.status()).isEqualTo(TranscodeStatus.ACTIVE);
    assertThat(handle.attemptId()).isEqualTo(fromProto(encode.getJobAttemptId()));
    assertThat(starts()).extracting(VariantJob::getJobAttemptId).doesNotHaveDuplicates();
  }
}
