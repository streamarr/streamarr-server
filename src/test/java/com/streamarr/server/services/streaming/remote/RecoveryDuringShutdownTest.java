package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.fullTranscodeDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.RequestedVariantChangedEvent;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.VideoCodecFamily;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Recovery During Shutdown Tests")
class RecoveryDuringShutdownTest {

  private static final Duration BOUND = Duration.ofSeconds(2);
  private static final String VARIANT = StreamSession.defaultVariant();

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final CapturingEventPublisher recoveryEvents = new CapturingEventPublisher();
  private final InProcessListener listener =
      InProcessListener.serving(InProcessListener.defaultSessions().meterRegistry(meters));
  private final WorkerSessions workerSessions = listener.sessions();
  private final ReportingWorker worker =
      ReportingWorker.connect(
          listener,
          registration(
              UUID.randomUUID(),
              softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(workerSessions, SOURCE_NAMESPACE_ID, Path.of("/media")))
          .segmentStore(new FakeSegmentStore())
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .heldRequests(workerSessions.heldSegmentRequests())
          .eventPublisher(recoveryEvents)
          .meterRegistry(meters)
          .build();

  enum EndOfTheJobAttempt {
    ITS_WORKER_LEFT("eligibleWorkers") {
      @Override
      void happen(ReportingWorker worker, TranscodeHandle handle) {
        worker.disconnect();
      }
    },
    IT_FAILED_TERMINALLY("stopVariant") {
      @Override
      void happen(ReportingWorker worker, TranscodeHandle handle) {
        worker.reportFailed(
            JobAttemptFailed.newBuilder()
                .setJobAttemptId(toProto(handle.attemptId()))
                .setFailure(JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH)
                .build());
      }
    };

    // The first call of the recovery that needs the monitor, which the close holds.
    private final String callThatWaits;

    EndOfTheJobAttempt(String callThatWaits) {
      this.callThatWaits = callThatWaits;
    }

    abstract void happen(ReportingWorker worker, TranscodeHandle handle);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EndOfTheJobAttempt.class)
  @DisplayName(
      "Should record no failure and count nothing when a request recovers an ended job attempt"
          + " while the worker sessions close")
  void shouldRecordNoFailureAndCountNothingWhenARequestRecoversWhileTheWorkerSessionsClose(
      EndOfTheJobAttempt end) throws Exception {
    var session = defaultSessionBuilder().transcodeDecision(fullTranscodeDecision("h264")).build();
    streamSessions.save(session);
    rig.lifecycle().startFirstListedVariant(session);
    var started = session.getHandle().orElseThrow();
    end.happen(worker, started);
    var counted = counts();
    listener.holdClose();

    try (var close = BoundedTask.start(workerSessions::close)) {
      try {
        listener.awaitClose();
        assertRefusedOnceClosed(session, end);
      } finally {
        listener.releaseClose();
      }

      close.await(BOUND);
    }

    assertThat(streamSessions.findById(session.getSessionId()).flatMap(StreamSession::getHandle))
        .hasValueSatisfying(handle -> {
          assertThat(handle.attemptId()).isEqualTo(started.attemptId());
          assertThat(handle.status()).isEqualTo(TranscodeStatus.ACTIVE);
        });
    assertThat(recoveryEvents.getEventsOfType(Object.class))
        .as("only the request itself announced something: the variant that it asks for")
        .hasOnlyElementsOfType(RequestedVariantChangedEvent.class);
    assertThat(counts()).isEqualTo(counted);
  }

  private void assertRefusedOnceClosed(StreamSession session, EndOfTheJobAttempt end) {
    try (var request =
        BoundedTask.start(
            () -> rig.coordinator().deliver(session.getSessionId(), VARIANT, "segment0.m4s"))) {
      await()
          .atMost(BOUND)
          .until(() -> request.isBlockedEntering(WorkerSessions.class, end.callThatWaits));
      listener.releaseClose();

      assertThatThrownBy(() -> request.await(BOUND))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("not started");
    }
  }

  private Map<Meter.Id, Double> counts() {
    return meters.getMeters().stream()
        .filter(Counter.class::isInstance)
        .map(Counter.class::cast)
        .collect(Collectors.toMap(Counter::getId, Counter::count));
  }
}
