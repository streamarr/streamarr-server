package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED;
import static com.streamarr.transcode.v1.JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.services.events.streaming.WorkerCapacityGrantedEvent;
import com.streamarr.server.services.streaming.events.HardwareEncoderFailedEvent;
import com.streamarr.server.services.streaming.events.VideoCopyOutputMismatchEvent;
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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Job Failure Registry Tests")
class JobFailureRegistryTest {

  private static final String VARIANT = "720p";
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
    try (var wake = sessions.heldSegmentRequests().nextWake(reg(session), VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.terminalFailure(reg(session), VARIANT))
          .contains(TranscodeFailure.OUTPUT_MISMATCH);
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
    try (var wake = sessions.heldSegmentRequests().nextWake(reg(session), VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.hasHardwareEncoderFailed(reg(session), VARIANT)).isTrue();
      assertThat(sessions.terminalFailure(reg(session), VARIANT)).isEmpty();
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
    try (var wake = sessions.heldSegmentRequests().nextWake(reg(session), VARIANT);
        var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var reporting = executor.submit(() -> fail(job, JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED));
      assertThat(wake.await(Duration.ofSeconds(5))).isTrue();
      assertThat(sessions.takeStartRefusedAsFull(reg(session), fromProto(job.getJobAttemptId())))
          .contains(worker.executionTarget());
      reporting.get(5, TimeUnit.SECONDS);
    }

    assertThat(sessions.availableSlots(SOURCE_NAMESPACE_ID)).isOne();

    assertThat(published).isNotDone();
    assertThat(sessions.terminalFailure(reg(session), VARIANT)).isEmpty();
  }

  enum RecordedFailure {
    TERMINAL(streamCopyDecision(), JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH) {
      @Override
      boolean checkAndTakeRefusal(WorkerSessions sessions, VariantJob job) {
        return sessions.terminalFailure(streamSessionOf(job), VARIANT).isPresent();
      }
    },
    HARDWARE_ENCODER(HARDWARE_ENCODE, JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED) {
      @Override
      boolean checkAndTakeRefusal(WorkerSessions sessions, VariantJob job) {
        return sessions.hasHardwareEncoderFailed(streamSessionOf(job), VARIANT);
      }
    },
    REFUSED_COPY(streamCopyDecision(), JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED) {
      @Override
      boolean checkAndTakeRefusal(WorkerSessions sessions, VariantJob job) {
        return sessions
            .takeStartRefusedAsFull(streamSessionOf(job), fromProto(job.getJobAttemptId()))
            .isPresent();
      }
    },
    REFUSED_ENCODE(HARDWARE_ENCODE, JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED) {
      @Override
      boolean checkAndTakeRefusal(WorkerSessions sessions, VariantJob job) {
        return sessions
            .takeStartRefusedAsFull(streamSessionOf(job), fromProto(job.getJobAttemptId()))
            .isPresent();
      }
    };

    private final TranscodeDecision decision;
    private final JobAttemptFailure report;

    RecordedFailure(TranscodeDecision decision, JobAttemptFailure report) {
      this.decision = decision;
      this.report = report;
    }

    abstract boolean checkAndTakeRefusal(WorkerSessions sessions, VariantJob job);

    private static StreamSessionRegistration streamSessionOf(VariantJob job) {
      return reg(fromProto(job.getStreamSessionId()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RecordedFailure.class)
  @DisplayName(
      "Should keep the failure of the restarted stream session when the start before it ends")
  void shouldKeepTheFailureOfTheRestartedStreamSessionWhenTheStartBeforeItEnds(
      RecordedFailure failure) {
    resume.complete(null);
    var earlierStart = StreamSessionRegistration.forStartOf(session);
    fail(start(earlierStart, failure.decision), failure.report);
    var restartedJob = start(failure.decision);
    fail(restartedJob, failure.report);

    sessions.stopStreamSessionAndForgetFailures(earlierStart);

    assertThat(failure.checkAndTakeRefusal(sessions, restartedJob)).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(RecordedFailure.class)
  @DisplayName("Should keep every earlier failure of a stream session when another one is recorded")
  void shouldKeepEveryEarlierFailureOfAStreamSessionWhenAnotherOneIsRecorded(
      RecordedFailure latest) {
    resume.complete(null);
    var reporting = connectWithSlots(2);
    var jobs = startOneForEachFailureOn(reporting);
    jobs.keySet().stream()
        .filter(failure -> failure != latest)
        .forEach(failure -> fail(reporting, jobs.get(failure), failure.report));

    fail(reporting, jobs.get(latest), latest.report);

    assertThat(RecordedFailure.values())
        .allMatch(failure -> failure.checkAndTakeRefusal(sessions, jobs.get(failure)));
  }

  @Test
  @DisplayName(
      "Should keep every other failure of a stream session when recovery takes a refused encode")
  void shouldKeepEveryOtherFailureOfAStreamSessionWhenRecoveryTakesARefusedEncode() {
    resume.complete(null);
    var reporting = connectWithSlots(3);
    var jobs = startOneForEachFailureOn(reporting);
    var taken = startOn(reporting, HARDWARE_ENCODE);
    fail(reporting, taken, JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
    jobs.forEach((failure, job) -> fail(reporting, job, failure.report));

    assertThat(sessions.takeStartRefusedAsFull(reg(session), fromProto(taken.getJobAttemptId())))
        .contains(reporting.executionTarget());

    assertThat(RecordedFailure.values())
        .allMatch(failure -> failure.checkAndTakeRefusal(sessions, jobs.get(failure)));
  }

  private ReportingWorker connectWithSlots(int slots) {
    var registration =
        registration(
            UUID.randomUUID(),
            keyframeVerifiedHardwareEncoder(VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
    return ReportingWorker.connect(
        listener, registration.toBuilder().setAvailableSlots(slots).build());
  }

  // All start before the first one fails, because a terminal failure refuses every later start.
  private Map<RecordedFailure, VariantJob> startOneForEachFailureOn(ReportingWorker reporting) {
    return Stream.of(RecordedFailure.values())
        .collect(
            Collectors.toMap(Function.identity(), failure -> startOn(reporting, failure.decision)));
  }

  private VariantJob startOn(ReportingWorker reporting, TranscodeDecision decision) {
    var job = job(decision);
    assertThat(
            sessions.dispatchTo(
                reporting.executionTarget(),
                new StreamSessionJob(reg(session), job),
                Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    return job;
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
    assertThat(sessions.terminalFailure(reg(session), VARIANT)).isEmpty();
    assertThat(published).isNotDone();
  }

  private double unknownReports() {
    return meters.get("streamarr.streaming.unknown_job_attempt_reports").counter().count();
  }

  private VariantJob start(TranscodeDecision decision) {
    return start(reg(session), decision);
  }

  private VariantJob start(StreamSessionRegistration registration, TranscodeDecision decision) {
    var job = job(decision);
    assertThat(sessions.dispatch(new StreamSessionJob(registration, job), Optional.empty()))
        .isPresent();
    return job;
  }

  private VariantJob job(TranscodeDecision decision) {
    return VariantJob.newBuilder()
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setStreamSessionId(toProto(session))
        .setSource(MediaSourceRef.newBuilder().setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID)))
        .setVariant(VariantSpec.newBuilder().setVariantLabel(VARIANT))
        .setDecision(decision)
        .build();
  }

  private void fail(VariantJob job, JobAttemptFailure failure) {
    fail(worker, job, failure);
  }

  private static void fail(ReportingWorker reporting, VariantJob job, JobAttemptFailure failure) {
    reporting.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(failure)
            .build());
  }
}
