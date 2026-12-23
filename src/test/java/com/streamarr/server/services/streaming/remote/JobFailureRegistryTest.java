package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.streaming.StartRefusal;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
import com.streamarr.server.support.BoundedTask;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Job Failure Registry Tests")
class JobFailureRegistryTest {

  private static final String VARIANT = "720p";
  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final TranscodeDecision HARDWARE_ENCODE =
      TranscodeDecision.newBuilder()
          .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
          .setVideo(
              VideoDecision.newBuilder()
                  .setMode(VideoMode.VIDEO_MODE_ENCODE)
                  .setCodecFamily(VIDEO_CODEC_FAMILY_H264))
          .build();

  private final UUID session = UUID.randomUUID();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final CompletableFuture<Void> published = new CompletableFuture<>();
  private final CompletableFuture<Void> resume = new CompletableFuture<>();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions()
              .meterRegistry(meters)
              .eventPublisher(event -> {
                events.publishEvent(event);
                if (event instanceof WorkerCapacityGrantedEvent) {
                  return;
                }

                published.complete(null);
                resume.orTimeout(10, TimeUnit.SECONDS).join();
              }));
  private final WorkerSessions sessions = listener.sessions();
  private final ReportingWorker worker =
      ReportingWorker.connect(
          listener,
          registration(
              WORKER_ID, keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
          collecting(new ArrayList<>()));

  @Test
  @DisplayName(
      "Should wake with terminal state and accept another report when publication is blocked")
  void shouldWakeWithTerminalStateAndAcceptAnotherReportWhenPublicationIsBlocked()
      throws Exception {
    var job = start(streamCopyDecision());
    try (var wake = sessions.heldSegmentRequests().nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.terminalFailure(reg(session))).contains(TranscodeFailure.OUTPUT_MISMATCH);
      published.get(5, TimeUnit.SECONDS);

      executor
          .submit(() -> fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH))
          .get(5, TimeUnit.SECONDS);
      assertThat(unknownReports()).isOne();
      resume.complete(null);
      reporting.get(5, TimeUnit.SECONDS);
    }

    assertThat(events.getEventsOfType(VideoCopyOutputMismatchEvent.class))
        .containsExactly(
            new VideoCopyOutputMismatchEvent(
                reg(session), fromProto(job.getJobAttemptId()), VARIANT));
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
    var job = start(HARDWARE_ENCODE);
    try (var wake = sessions.heldSegmentRequests().nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.hasHardwareEncoderFailed(reg(session), VARIANT)).isTrue();
      assertThat(sessions.terminalFailure(reg(session))).isEmpty();
      resume.complete(null);
      reporting.get(5, TimeUnit.SECONDS);
    }

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();

    assertThat(events.getEventsOfType(HardwareEncoderFailedEvent.class)).hasSize(1);
  }

  @Test
  @DisplayName("Should expose the refusing target without publishing when a copy reaches its cap")
  void shouldExposeTheRefusingTargetWithoutPublishingWhenACopyReachesItsCap() throws Exception {
    var job = start(streamCopyDecision());
    try (var wake = sessions.heldSegmentRequests().nextWake(session, VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.refusedCopyStart(fromProto(job.getJobAttemptId())))
          .contains(worker.executionTarget());
      reporting.get(5, TimeUnit.SECONDS);
    }

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();

    assertThat(published).isNotDone();
    assertThat(sessions.terminalFailure(reg(session))).isEmpty();
  }

  enum RecordedFailure {
    TERMINAL(streamCopyDecision(), JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH) {
      @Override
      boolean isRecorded(WorkerSessions sessions, VariantJob job) {
        return sessions.terminalFailure(streamSessionOf(job)).isPresent();
      }
    },
    HARDWARE_ENCODER(HARDWARE_ENCODE, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED) {
      @Override
      boolean isRecorded(WorkerSessions sessions, VariantJob job) {
        return sessions.hasHardwareEncoderFailed(streamSessionOf(job), VARIANT);
      }
    },
    REFUSED_COPY(streamCopyDecision(), JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED) {
      @Override
      boolean isRecorded(WorkerSessions sessions, VariantJob job) {
        return sessions.refusedCopyStart(fromProto(job.getJobAttemptId())).isPresent();
      }
    },
    REFUSED_ENCODE(HARDWARE_ENCODE, JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED) {
      @Override
      boolean isRecorded(WorkerSessions sessions, VariantJob job) {
        return sessions.takeRefusedEncodeStart(fromProto(job.getJobAttemptId())).isPresent();
      }
    };

    private final TranscodeDecision decision;
    private final JobAttemptFailure report;

    RecordedFailure(TranscodeDecision decision, JobAttemptFailure report) {
      this.decision = decision;
      this.report = report;
    }

    abstract boolean isRecorded(WorkerSessions sessions, VariantJob job);

    private static StreamSessionRegistration streamSessionOf(VariantJob job) {
      return reg(fromProto(job.getStreamSessionId()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RecordedFailure.class)
  @DisplayName(
      "Should keep the variant running and its requests held until the failure is recorded when a"
          + " worker reports a failure")
  void shouldKeepTheVariantRunningAndItsRequestsHeldUntilTheFailureIsRecordedWhenAWorkerReportsOne(
      RecordedFailure failure) throws Exception {
    var job = start(failure.decision);
    var classifying = new CountDownLatch(1);
    var classified = new CountDownLatch(1);
    var failed = mock(JobAttemptFailed.class);
    when(failed.getJobAttemptId()).thenReturn(job.getJobAttemptId());
    when(failed.getFailure())
        .thenAnswer(_ -> {
          classifying.countDown();
          assertThat(classified.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
          return failure.report;
        });
    resume.complete(null);

    try (var wake = sessions.heldSegmentRequests().nextWake(session, VARIANT);
        var report = BoundedTask.start(() -> worker.reportFailed(failed))) {
      try {
        assertThat(classifying.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(failure.isRecorded(sessions, job)).isFalse();
        assertThat(sessions.isRunning(reg(session), VARIANT)).isTrue();
        assertThat(wake.await(Duration.ZERO)).isFalse();
        assertThat(published).isNotDone();
      } finally {
        classified.countDown();
      }

      assertThat(wake.await(BOUND)).isTrue();
      assertThat(failure.isRecorded(sessions, job)).isTrue();
      assertThat(sessions.isRunning(reg(session), VARIANT)).isFalse();
      report.await(BOUND);
    }
  }

  @Test
  @DisplayName(
      "Should refuse to start the variant again on any worker when its hardware encoder failed")
  void shouldRefuseToStartTheVariantAgainOnAnyWorkerWhenItsHardwareEncoderFailed() {
    var failed = start(HARDWARE_ENCODE);
    resume.complete(null);
    fail(failed, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
    var spare =
        ReportingWorker.connect(
            listener,
            registration(
                UUID.randomUUID(),
                keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc")));
    var again = registered(job(HARDWARE_ENCODE, VARIANT));
    var otherVariant = registered(job(HARDWARE_ENCODE, "480p"));

    assertThat(sessions.dispatch(again, Optional.empty())).isEmpty();
    assertThat(sessions.dispatchTo(spare.executionTarget(), again, Optional.empty()))
        .isEqualTo(new JobDispatch.Refused(StartRefusal.INCOMPATIBLE));
    assertThat(sessions.dispatch(otherVariant, Optional.empty())).isPresent();
  }

  @Test
  @DisplayName(
      "Should acknowledge only once and leave the replacement alone when a stopped job fails")
  void shouldAcknowledgeOnlyOnceAndLeaveTheReplacementAloneWhenAStoppedJobFails() {
    var job = start(streamCopyDecision());
    assertThat(sessions.stopVariant(reg(session), VARIANT, fromProto(job.getJobAttemptId())))
        .isTrue();
    start(streamCopyDecision());

    fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
    assertThat(unknownReports()).isZero();
    fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
    assertThat(unknownReports()).isOne();
    assertThat(sessions.isRunning(reg(session), VARIANT)).isTrue();
    assertThat(sessions.terminalFailure(reg(session))).isEmpty();
    assertThat(published).isNotDone();
  }

  private double unknownReports() {
    return meters.get("streamarr.streaming.unknown_job_attempt_reports").counter().count();
  }

  private VariantJob start(TranscodeDecision decision) {
    var job = job(decision, VARIANT);
    assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
    return job;
  }

  private VariantJob job(TranscodeDecision decision, String variantLabel) {
    return VariantJob.newBuilder()
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setStreamSessionId(toProto(session))
        .setSource(MediaSourceRef.newBuilder().setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID)))
        .setVariant(VariantSpec.newBuilder().setVariantLabel(variantLabel))
        .setDecision(decision)
        .build();
  }

  private void fail(VariantJob job, JobAttemptFailure failure) {
    worker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(failure)
            .build());
  }
}
