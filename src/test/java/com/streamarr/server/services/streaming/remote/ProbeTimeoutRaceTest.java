package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistry.ReportedJobAttemptEnd;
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
class ProbeTimeoutRaceTest {
  private static final String LABEL = "720p";
  private final UUID stream = UUID.randomUUID();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final HeldSegmentRequests held = new HeldSegmentRequests(meters);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final LiveWorkerConnectionRegistry registry =
      LiveWorkerConnectionRegistry.builder()
          .configuration(
              WorkerSessionServerConfiguration.builder()
                  .probeCancellationTimeout(Duration.ofMillis(50))
                  .build())
          .meterRegistry(meters)
          .heldRequests(held)
          .eventPublisher(events)
          .build();
  private final ProbeTimeoutRace primary = new ProbeTimeoutRace(registry);

  @BeforeEach
  void startCopy() {
    assertThat(registry.dispatch(copy(), Optional.empty())).isPresent();
    var spare = UUID.randomUUID();
    registry.register(spare, registration(spare, 1), collecting(new ArrayList<>()));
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
    registry.close();
  }

  @Test
  @DisplayName(
      "Should defer the wake until failure is recorded when classification overlaps probe timeout")
  void shouldDeferTheWakeUntilFailureIsRecordedWhenClassificationOverlapsProbeTimeout()
      throws Exception {
    try (var wake = held.nextWake(stream, LABEL);
        var report = primary.pauseMismatch(Pause.CLASSIFYING)) {
      report.awaitDrain();
      assertThat(wake.await(Duration.ZERO)).isFalse();
      assertThat(registry.terminalFailure(stream)).isEmpty();
      assertThat(report.finish()).isEqualTo(new ReportedJobAttemptEnd.Released(primary.job()));
      assertThat(wake.await(Duration.ZERO)).isTrue();
      assertThat(registry.terminalFailure(stream)).contains(TranscodeFailure.OUTPUT_MISMATCH);
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
          .containsExactly(
              new VideoCopyOutputMismatchEvent(
                  stream, fromProto(primary.job().getJobAttemptId()), LABEL));
      assertThat(registry.dispatch(copy(), Optional.empty())).isEmpty();
    }
  }

  @Test
  @DisplayName("Should wake only once and allow another copy when the probe drains first")
  void shouldWakeOnlyOnceAndAllowAnotherCopyWhenTheProbeDrainsFirst() throws Exception {
    try (var wake = held.nextWake(stream, LABEL);
        var report = primary.pauseMismatch(Pause.READING_ID)) {
      report.awaitDrain();
      assertThat(wake.await(Duration.ZERO)).isTrue();
      try (var next = held.nextWake(stream, LABEL)) {
        assertThat(report.finish()).isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
        assertThat(next.await(Duration.ZERO)).isFalse();
      }

      assertThat(registry.terminalFailure(stream)).isEmpty();
      assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class)).isEmpty();
      assertThat(registry.dispatch(copy(), Optional.empty())).isPresent();
    }
  }
}
