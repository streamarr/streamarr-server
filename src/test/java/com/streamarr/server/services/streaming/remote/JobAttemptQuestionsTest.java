package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.JobAttemptFailed;
import com.streamarr.transcode.v1.JobAttemptFailure;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.VideoMode;
import com.streamarr.transcode.v1.WorkerRegistration;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Exchanger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// A caller asks under its stream session's lock. If its question waited for another stream
// session's dispatch or stop, its player would wait too.
@Tag("UnitTest")
@DisplayName("Job Attempt Questions Tests")
class JobAttemptQuestionsTest {

  // Well inside the five seconds for which each test holds the other work.
  private static final Duration BOUND = Duration.ofSeconds(2);

  private static final String VARIANT = "720p";
  private static final TranscodeDecision HARDWARE_ENCODE =
      TranscodeDecision.newBuilder()
          .setMode(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)
          .setVideo(
              VideoDecision.newBuilder()
                  .setMode(VideoMode.VIDEO_MODE_ENCODE)
                  .setCodecFamily(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264))
          .build();

  private final PausingSegmentStore store = new PausingSegmentStore(new FakeSegmentStore());
  private final InProcessListener listener =
      InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(store));
  private final WorkerSessions sessions = listener.sessions();
  private final ReportingWorker worker = ReportingWorker.connect(listener, hardwareWorker());
  private final StreamSessionJob refusedEncode =
      failed(worker, HARDWARE_ENCODE, JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
  private final StreamSessionJob hardwareFailure =
      failed(
          worker, HARDWARE_ENCODE, JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
  private final StreamSessionJob refusedCopy =
      failed(worker, streamCopyDecision(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
  private final StreamSessionJob mismatch =
      failed(worker, streamCopyDecision(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
  private final StreamSessionJob running = started(worker, variantJob());

  @Test
  @DisplayName(
      "Should answer every question about a job attempt when another stream session's dispatch is"
          + " sending its start")
  void shouldAnswerEveryQuestionWhenAnotherStreamSessionsDispatchIsSendingItsStart()
      throws Exception {
    try (var dispatch = GatedDispatch.sending(listener)) {
      assertAnswersEveryQuestion();

      assertThat(dispatch.isSending()).isTrue();
      dispatch.release();
    }
  }

  @Test
  @DisplayName(
      "Should answer every question about a job attempt when the end of another stream session"
          + " waits for a segment publication")
  void shouldAnswerEveryQuestionWhenTheEndOfAnotherStreamSessionWaitsForASegmentPublication()
      throws Exception {
    var other = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
    var ending = started(other, variantJob());
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);

    try (var upload =
            BoundedTask.start(() -> other.upload(other.segmentOf(ending.job(), "segment0.m4s")));
        var end = endOnceThePublicationPauses(ending)) {
      try {
        await().atMost(BOUND).until(end::isBlockedOnAMonitor);
        assertAnswersEveryQuestion();
        assertThat(end.isDone()).as("the end still waits for the publication").isFalse();
      } finally {
        store.releasePublication();
      }

      end.await(BOUND);
      upload.await(BOUND);
    }
  }

  private BoundedTask<Void> endOnceThePublicationPauses(StreamSessionJob ending) {
    return BoundedTask.start(() -> {
      store.awaitPausedPublication();
      sessions.destroyStreamSession(ending.registration());
    });
  }

  @Test
  @DisplayName(
      "Should answer every question about a job attempt until the sessions have closed when their"
          + " close waits for the workers' calls")
  void shouldAnswerEveryQuestionUntilTheSessionsHaveClosedWhenTheirCloseWaitsForTheWorkersCalls()
      throws Exception {
    listener.holdClose();

    try (var close = BoundedTask.start(sessions::close)) {
      try {
        listener.awaitClose();
        assertAnswersEveryQuestion();
        assertThat(close.isDone()).as("the close still waits").isFalse();
      } finally {
        listener.releaseClose();
      }

      close.await(BOUND);
    }

    assertThatThrownBy(() -> sessions.isRunning(running.registration(), VARIANT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not started");
  }

  // A stress test. Two callers seldom meet on one refusal, so they meet before each of many.
  @Test
  @DisplayName(
      "Should name the worker that refused an encode to only one of two callers when both take the"
          + " refusal at once")
  void shouldNameTheRefusingWorkerToOnlyOneOfTwoCallersWhenBothTakeTheRefusalAtOnce()
      throws Exception {
    var full = ReportingWorker.connect(listener, hardwareWorker());
    var refusals =
        Stream.generate(() ->
                failed(
                    full,
                    HARDWARE_ENCODE,
                    JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED))
            .limit(1_000)
            .map(JobAttemptQuestionsTest::attemptId)
            .toList();
    var meeting = new Exchanger<UUID>();

    try (var first = BoundedTask.start(() -> takeTogether(refusals, meeting));
        var second = BoundedTask.start(() -> takeTogether(refusals, meeting))) {
      assertThat(Stream.of(first.await(BOUND), second.await(BOUND)).flatMap(List::stream))
          .containsExactlyInAnyOrderElementsOf(
              refusals.stream()
                  .map(refusal -> new Taken(refusal, full.executionTarget()))
                  .toList());
    }
  }

  private record Taken(UUID refusal, ExecutionTargetId refusingWorker) {}

  // An exchanger spins before it parks. A thread that parked would wake too late to collide.
  private List<Taken> takeTogether(List<UUID> refusals, Exchanger<UUID> meeting)
      throws InterruptedException, TimeoutException {
    var taken = new ArrayList<Taken>();
    for (var refusal : refusals) {
      assertThat(meeting.exchange(refusal, BOUND.toSeconds(), TimeUnit.SECONDS)).isEqualTo(refusal);
      sessions
          .takeRefusedEncodeStart(refusal)
          .ifPresent(refusingWorker -> taken.add(new Taken(refusal, refusingWorker)));
    }

    return taken;
  }

  // The last answer can be taken only once.
  private void assertAnswersEveryQuestion() throws Exception {
    var target = worker.executionTarget();
    BoundedTask.runWithin(
        BOUND,
        () -> {
          assertThat(sessions.isRunning(running.registration(), VARIANT)).isTrue();
          assertThat(sessions.runningExecutionTarget(running.registration(), VARIANT))
              .contains(target);
          assertThat(sessions.terminalFailure(mismatch.registration()))
              .contains(TranscodeFailure.OUTPUT_MISMATCH);
          assertThat(sessions.hasHardwareEncoderFailed(hardwareFailure.registration(), VARIANT))
              .isTrue();
          assertThat(sessions.refusedCopyStart(attemptId(refusedCopy))).contains(target);
          assertThat(sessions.takeRefusedEncodeStart(attemptId(refusedEncode))).contains(target);
        });
  }

  private StreamSessionJob failed(
      ReportingWorker target, TranscodeDecision decision, JobAttemptFailure failure) {
    var started = started(target, variantJob().toBuilder().setDecision(decision).build());
    target.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(started.job().getJobAttemptId())
            .setFailure(failure)
            .build());
    return started;
  }

  private StreamSessionJob started(ReportingWorker target, VariantJob job) {
    var dispatched = registered(job);
    assertThat(sessions.dispatchTo(target.executionTarget(), dispatched, Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    return dispatched;
  }

  private static WorkerRegistration hardwareWorker() {
    return registration(
        UUID.randomUUID(),
        keyframeVerifiedHardwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc"));
  }

  private static UUID attemptId(StreamSessionJob dispatched) {
    return fromProto(dispatched.job().getJobAttemptId());
  }
}
