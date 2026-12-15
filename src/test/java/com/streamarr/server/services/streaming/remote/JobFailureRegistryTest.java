package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistry.ReportedJobAttemptEnd;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Job Failure Registry Tests")
class JobFailureRegistryTest {

  private static final String VARIANT = "720p";
  private final UUID session = UUID.randomUUID();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final HeldSegmentRequests held = new HeldSegmentRequests(meters);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final CompletableFuture<Void> published = new CompletableFuture<>();
  private final CompletableFuture<Void> resume = new CompletableFuture<>();
  private final LiveWorkerConnectionRegistry registry =
      LiveWorkerConnectionRegistry.builder()
          .configuration(WorkerSessionServerConfiguration.builder().build())
          .meterRegistry(meters)
          .heldRequests(held)
          .eventPublisher(
              event -> {
                events.publishEvent(event);
                published.complete(null);
                resume.orTimeout(10, TimeUnit.SECONDS).join();
              })
          .build();
  private final UUID workerSession =
      registry.register(
          WORKER_ID,
          registration(
              WORKER_ID, keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
          collecting(new ArrayList<>()));

  @Test
  @DisplayName(
      "Should wake with terminal state and accept another report when publication is blocked")
  void shouldWakeWithTerminalStateAndAcceptAnotherReportWhenPublicationIsBlocked()
      throws Exception {
    var job = start(streamCopyDecision());
    try (var wake = held.nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(registry.terminalFailure(session)).contains(TranscodeFailure.OUTPUT_MISMATCH);
      published.get(5, TimeUnit.SECONDS);

      var duplicate = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH));
      assertThat(duplicate.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
      resume.complete(null);
      assertThat(reporting.get(5, TimeUnit.SECONDS))
          .isEqualTo(new ReportedJobAttemptEnd.Released(job));
    }

    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
        .containsExactly(
            new VideoCopyOutputMismatchEvent(session, fromProto(job.getJobAttemptId()), VARIANT));
    assertThat(
            meters
                .get("streamarr.streaming.terminal_job_attempt_failures")
                .tag("reason", "output_mismatch")
                .counter()
                .count())
        .isOne();
    assertThat(unknownReports()).isOne();
  }

  @Test
  @DisplayName("Should expose the hardware failure to held requests when publication is blocked")
  void shouldExposeTheHardwareFailureToHeldRequestsWhenPublicationIsBlocked() throws Exception {
    var job =
        start(
            TranscodeDecision.newBuilder()
                .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
                .setVideo(
                    VideoDecision.newBuilder()
                        .setMode(VideoMode.VIDEO_MODE_ENCODE)
                        .setCodecFamily(VIDEO_CODEC_FAMILY_H264))
                .build());
    try (var wake = held.nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(registry.hasHardwareEncoderFailed(session, VARIANT)).isTrue();
      assertThat(registry.terminalFailure(session)).isEmpty();
      resume.complete(null);
      assertThat(reporting.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ReportedJobAttemptEnd.Released.class);
    }

    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName("Should expose the refusing target without publishing when a copy reaches its cap")
  void shouldExposeTheRefusingTargetWithoutPublishingWhenACopyReachesItsCap() throws Exception {
    var job = start(streamCopyDecision());
    try (var wake = held.nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(registry.refusedCopyStart(fromProto(job.getJobAttemptId())))
          .contains(new ExecutionTargetId(workerSession.toString()));
      assertThat(reporting.get(5, TimeUnit.SECONDS))
          .isInstanceOf(ReportedJobAttemptEnd.Released.class);
    }

    assertThat(published).isNotDone();
    assertThat(registry.terminalFailure(session)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should acknowledge only once and leave the replacement alone when a stopped job fails")
  void shouldAcknowledgeOnlyOnceAndLeaveTheReplacementAloneWhenAStoppedJobFails() {
    var job = start(streamCopyDecision());
    assertThat(registry.stopVariant(session, VARIANT, fromProto(job.getJobAttemptId()))).isTrue();
    start(streamCopyDecision());

    assertThat(fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
        .isInstanceOf(ReportedJobAttemptEnd.StoppedByServer.class);
    assertThat(unknownReports()).isZero();
    assertThat(fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
        .isInstanceOf(ReportedJobAttemptEnd.Unknown.class);
    assertThat(unknownReports()).isOne();
    assertThat(registry.isRunning(session, VARIANT)).isTrue();
    assertThat(registry.terminalFailure(session)).isEmpty();
    assertThat(published).isNotDone();
  }

  private double unknownReports() {
    return meters.get("streamarr.streaming.unknown_job_attempt_reports").counter().count();
  }

  private VariantJob start(TranscodeDecision decision) {
    var job =
        VariantJob.newBuilder()
            .setJobAttemptId(toProto(UUID.randomUUID()))
            .setStreamSessionId(toProto(session))
            .setSource(
                MediaSourceRef.newBuilder().setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID)))
            .setVariant(VariantSpec.newBuilder().setVariantLabel(VARIANT))
            .setDecision(decision)
            .build();
    assertThat(registry.dispatch(job, Optional.empty())).isPresent();
    return job;
  }

  private ReportedJobAttemptEnd fail(VariantJob job, JobAttemptFailure failure) {
    return registry.failJobAttempt(
        WORKER_ID,
        workerSession,
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(failure)
            .build());
  }
}
