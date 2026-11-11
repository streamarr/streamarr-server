package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackRequest;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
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
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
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
@DisplayName("Copy Mismatch Recovery Tests")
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
  private final CapturingEventPublisher events = new CapturingEventPublisher();

  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions()
              .configuration(
                  WorkerSessionServerConfiguration.builder()
                      .probeCancellationTimeout(Duration.ofMillis(50))
                      .build())
              .meterRegistry(meters)
              .eventPublisher(this::publish));
  private final WorkerSessions workerSessions = listener.sessions();
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(workerSessions, SOURCE_NAMESPACE_ID, Path.of("/media")))
          .eventPublisher(this::publish)
          .segmentStore(new FakeSegmentStore())
          .runtimeRegistry(sessions)
          .properties(StreamingProperties.builder().build())
          .heldRequests(workerSessions.heldSegmentRequests())
          .build();
  private final StartPlaybackSessionCommand start =
      startPlaybackBuilder()
          .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL).build())
          .build();
  private final PlaybackSessionSnapshot first = acceptedPlayback(playback.start(start));
  private final UUID stream = first.currentFormatAttempt().streamSessionId();
  private final StreamSessionRegistration playing = sessions.registrationOf(stream);

  private final ProbeTimeoutRace primary = new ProbeTimeoutRace(listener);
  private final List<EstablishWorkerSessionResponse> commands = new CopyOnWriteArrayList<>();
  private ReportingWorker spare;

  private void publish(Object event) {
    events.publishEvent(event);
    if (event instanceof VideoCopyOutputMismatchEvent failure) {
      playback.onVideoCopyOutputMismatch(failure);
    }
  }

  @BeforeEach
  void startCopy() throws Exception {
    rig.lifecycle()
        .startListedVariant(
            sessions.findById(stream).orElseThrow(),
            firstListedVariant(sessions.findById(stream).orElseThrow()));
    assertThat(first.formatAttemptCount()).isOne();
    assertThat(first.playbackChoice()).isEqualTo(VideoQuality.ORIGINAL);
    assertThat(primary.job().getDecision().getMode()).isEqualTo(TranscodeMode.TRANSCODE_MODE_REMUX);
    var worker =
        registration(
            UUID.randomUUID(),
            softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264"));
    spare = ReportingWorker.connect(listener, worker, collecting(commands));
    streams.beforeNextEnd(() -> workerSessions.stopStreamSessionAndForgetFailures(playing));
  }

  @AfterEach
  void close() {
    playback.close();
    workerSessions.close();
  }

  @Test
  @DisplayName("Should start Auto once when the probe expires during mismatch classification")
  void shouldStartAutoOnceWhenTheProbeExpiresDuringMismatchClassification() throws Exception {
    try (var request = delivery(REQUEST)) {
      await().atMost(BOUND).until(request::isAwaitingALatchWithDeadline);
      try (var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
        report.awaitDrain();
        assertThat(request.isDone()).isFalse();
        report.finish();
        assertThat(unknownReports()).isZero();
      }

      assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      assertThat(starts()).isEmpty();
    }

    assertAutoRecovery(primary.job());
  }

  @Test
  @DisplayName(
      "Should start no replacement copy when a request arrives during the mismatch's"
          + " classification")
  void shouldStartNoReplacementCopyWhenARequestArrivesDuringTheMismatchsClassification()
      throws Exception {
    try (var report = primary.pauseMismatchClassification()) {
      report.awaitPause();
      try (var independent = delivery("segment1.m4s")) {
        await().atMost(BOUND).until(independent::isAwaitingALatchWithDeadline);
        assertThat(primary.starts()).containsExactly(primary.job());
        report.finish();
        assertThat(independent.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
      }
    }

    assertThat(starts()).isEmpty();
    assertAutoRecovery(primary.job());
  }

  @Test
  @DisplayName(
      "Should recover in Auto when another delivery replaces the copy during classification")
  void shouldRecoverInAutoWhenAnotherDeliveryReplacesTheCopyDuringClassification()
      throws Exception {
    try (var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
      report.awaitDrain();
      assertThat(workerSessions.terminalFailure(playing, LABEL)).isEmpty();
      try (var independent = delivery("segment1.m4s")) {
        var copy = awaitReplacement(independent);
        report.finish();
        assertThat(unknownReports()).isZero();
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
        report.finish();
        assertThat(unknownReports()).isOne();
        assertThat(workerSessions.terminalFailure(playing, LABEL)).isEmpty();
        assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
        assertThat(scheduled).isEmpty();
        assertThat(workerSessions.isRunning(playing, LABEL)).isTrue();

        var mismatch =
            JobAttemptFailed.newBuilder()
                .setJobAttemptId(copy.getJobAttemptId())
                .setFailure(JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)
                .build();
        spare.reportFailed(mismatch);
        assertThat(unknownReports()).isOne();
        assertThat(request.await(BOUND)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
        assertAutoRecovery(copy);
      }
    }
  }

  // A report of a job attempt that the worker no longer runs only counts here and in the logs.
  private double unknownReports() {
    return meters.get("streamarr.streaming.unknown_job_attempt_reports").counter().count();
  }

  private BoundedTask<SegmentDelivery> delivery(String segment) {
    return BoundedTask.start(() -> rig.coordinator().deliver(playing, LABEL, segment));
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

  private void assertAutoRecovery(VariantJob failed) throws Exception {
    assertThat(primary.starts()).containsExactly(primary.job());
    assertThat(handle().status()).isEqualTo(TranscodeStatus.FAILED);
    assertThat(workerSessions.isRunning(playing, LABEL)).isFalse();
    assertThat(workerSessions.terminalFailure(playing, LABEL))
        .contains(TranscodeFailure.OUTPUT_MISMATCH);
    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
        .containsExactly(
            new VideoCopyOutputMismatchEvent(playing, fromProto(failed.getJobAttemptId()), LABEL));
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
    assertThat(workerSessions.terminalFailure(playing, LABEL)).isEmpty();
    assertEncodeOnSpare(changed);
  }

  private void assertEncodeOnSpare(UUID changed) {
    var previousStarts = starts().size();
    var child = sessions.findById(changed).orElseThrow();
    rig.lifecycle().startListedVariant(child, firstListedVariant(child));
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
