package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.ProbeTimeoutRace.Pause;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Probe Timeout Race Tests")
class ProbeTimeoutRaceTest {
  private static final String LABEL = "720p";
  private final UUID stream = UUID.randomUUID();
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
              .eventPublisher(events));
  private final WorkerSessions sessions = listener.sessions();
  private final HeldSegmentRequests held = sessions.heldSegmentRequests();
  private final ProbeTimeoutRace primary = new ProbeTimeoutRace(listener);

  @BeforeEach
  void startCopy() {
    assertThat(sessions.dispatch(registered(copy()), Optional.empty())).isPresent();
    var spare = UUID.randomUUID();
    ReportingWorker.connect(listener, registration(spare, 1), collecting(new ArrayList<>()));
  }

  private VariantJob copy() {
    return VariantJob.newBuilder()
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setStreamSessionId(toProto(stream))
        .setSource(MediaSourceRef.newBuilder().setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID)))
        .setVariant(VariantSpec.newBuilder().setVariantLabel(LABEL))
        .setDecision(streamCopyDecision())
        .build();
  }

  @AfterEach
  void close() {
    sessions.close();
  }

  @Test
  @DisplayName(
      "Should defer the wake until failure is recorded when classification overlaps probe timeout")
  void shouldDeferTheWakeUntilFailureIsRecordedWhenClassificationOverlapsProbeTimeout()
      throws Exception {
    try (var wake = held.nextWake(reg(stream), LABEL);
        var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
      report.awaitDrain();
      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(sessions.terminalFailure(reg(stream), LABEL)).isEmpty();
      report.finish();
      assertThat(unknownReports()).isZero();
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(sessions.terminalFailure(reg(stream), LABEL))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
          .containsExactly(
              new VideoCopyOutputMismatchEvent(
                  reg(stream), fromProto(primary.job().getJobAttemptId()), LABEL));
      assertThat(sessions.dispatch(registered(copy()), Optional.empty())).isEmpty();
    }
  }

  @Test
  @DisplayName("Should wake only once and allow another copy when the probe drains first")
  void shouldWakeOnlyOnceAndAllowAnotherCopyWhenTheProbeDrainsFirst() throws Exception {
    try (var wake = held.nextWake(reg(stream), LABEL);
        var report = primary.pauseMismatch(Pause.READING_ID)) {
      report.awaitDrain();
      assertThat(wake.await(Duration.ZERO)).isTrue();
      try (var next = held.nextWake(reg(stream), LABEL)) {
        report.finish();
        assertThat(unknownReports()).isOne();
        assertThat(next.await(Duration.ZERO)).isFalse();
      }

      assertThat(sessions.terminalFailure(reg(stream), LABEL)).isEmpty();
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
      assertThat(sessions.dispatch(registered(copy()), Optional.empty())).isPresent();
    }
  }

  // A report of a job attempt that the worker no longer runs only counts here and in the logs.
  private double unknownReports() {
    return meters.get("streamarr.streaming.unknown_job_attempt_reports").counter().count();
  }
}
