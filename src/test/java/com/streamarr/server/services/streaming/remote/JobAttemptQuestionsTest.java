package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.streamCopyDecision;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.startBlocked;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.GatedDispatchObserver;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
  private final ReportingWorker worker =
      ReportingWorker.connect(
          listener,
          registration(
              UUID.randomUUID(),
              keyframeVerifiedHardwareEncoder(
                  VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")));
  private final VariantJob refusedEncode =
      failed(HARDWARE_ENCODE, JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
  private final VariantJob hardwareFailure =
      failed(HARDWARE_ENCODE, JobAttemptFailure.JOB_ATTEMPT_FAILURE_HARDWARE_ENCODER_FAILED);
  private final VariantJob refusedCopy =
      failed(streamCopyDecision(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
  private final VariantJob mismatch =
      failed(streamCopyDecision(), JobAttemptFailure.JOB_ATTEMPT_FAILURE_OUTPUT_MISMATCH);
  private final VariantJob running = started(worker, variantJob());

  enum Question {
    IS_THE_VARIANT_RUNNING {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.isRunning(streamSessionOf(test.running), VARIANT);
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return true;
      }
    },
    WHICH_WORKER_RUNS_THE_VARIANT {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.runningExecutionTarget(streamSessionOf(test.running), VARIANT);
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return Optional.of(test.worker.executionTarget());
      }
    },
    WHICH_FAILURE_IS_TERMINAL {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.terminalFailure(streamSessionOf(test.mismatch));
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return Optional.of(TranscodeFailure.OUTPUT_MISMATCH);
      }
    },
    HAS_THE_HARDWARE_ENCODER_FAILED {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.hasHardwareEncoderFailed(
            streamSessionOf(test.hardwareFailure), VARIANT);
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return true;
      }
    },
    WHICH_WORKER_REFUSED_THE_COPY {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.refusedCopyStart(fromProto(test.refusedCopy.getJobAttemptId()));
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return Optional.of(test.worker.executionTarget());
      }
    },
    WHICH_WORKER_REFUSED_THE_ENCODE {
      @Override
      Object ask(JobAttemptQuestionsTest test) {
        return test.sessions.takeRefusedEncodeStart(
            fromProto(test.refusedEncode.getJobAttemptId()));
      }

      @Override
      Object answer(JobAttemptQuestionsTest test) {
        return Optional.of(test.worker.executionTarget());
      }
    };

    abstract Object ask(JobAttemptQuestionsTest test);

    abstract Object answer(JobAttemptQuestionsTest test);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Question.class)
  @DisplayName(
      "Should answer a question about a job attempt when another stream session's dispatch is"
          + " sending its start")
  void shouldAnswerWhenAnotherStreamSessionsDispatchIsSendingItsStart(Question question)
      throws Exception {
    var otherNamespace = UUID.randomUUID();
    var gate = new GatedDispatchObserver();
    ReportingWorker.connect(listener, workerOf(otherNamespace), gate);
    var job = jobIn(otherNamespace);

    try (var dispatch =
        BoundedTask.start(() -> sessions.dispatch(registered(job), Optional.empty()))) {
      try {
        assertThat(gate.dispatchReached.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertAnswers(question);
        assertThat(dispatch.isDone()).as("the dispatch is still sending").isFalse();
      } finally {
        gate.dispatchRelease.countDown();
      }

      assertThat(dispatch.await(BOUND)).isPresent();
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Question.class)
  @DisplayName(
      "Should answer a question about a job attempt when the end of another stream session waits"
          + " for a segment publication")
  void shouldAnswerWhenTheEndOfAnotherStreamSessionWaitsForASegmentPublication(Question question)
      throws Exception {
    var other = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
    var ending = started(other, variantJob());
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);

    try (var upload =
        BoundedTask.start(() -> other.upload(other.segmentOf(ending, "segment0.m4s")))) {
      FutureTask<Void> end;
      try {
        store.awaitPausedPublication();
        end =
            startBlocked(
                new FutureTask<>(
                    () -> sessions.destroyStreamSession(streamSessionOf(ending)), null));
        assertAnswers(question);
        assertThat(end).as("the end still waits for the publication").isNotDone();
      } finally {
        store.releasePublication();
      }

      assertThat(end).succeedsWithin(BOUND);
      upload.await(BOUND);
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Question.class)
  @DisplayName(
      "Should answer a question about a job attempt until the sessions have closed when their"
          + " close waits for the workers' calls")
  void shouldAnswerUntilTheSessionsHaveClosedWhenTheirCloseWaitsForTheWorkersCalls(
      Question question) throws Exception {
    listener.holdClose();

    try (var close = BoundedTask.start(sessions::close)) {
      try {
        listener.awaitClose();
        assertAnswers(question);
        assertThat(close.isDone()).as("the close still waits").isFalse();
      } finally {
        listener.releaseClose();
      }

      close.await(BOUND);
    }

    assertThatThrownBy(() -> question.ask(this))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not started");
  }

  private void assertAnswers(Question question) {
    assertThat(CompletableFuture.supplyAsync(() -> question.ask(this)))
        .as("%s", question)
        .succeedsWithin(BOUND)
        .isEqualTo(question.answer(this));
  }

  private VariantJob failed(TranscodeDecision decision, JobAttemptFailure failure) {
    var job = started(worker, variantJob().toBuilder().setDecision(decision).build());
    worker.reportFailed(
        JobAttemptFailed.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setFailure(failure)
            .build());
    return job;
  }

  private VariantJob started(ReportingWorker target, VariantJob job) {
    assertThat(sessions.dispatchTo(target.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    return job;
  }

  private static StreamSessionRegistration streamSessionOf(VariantJob job) {
    return reg(fromProto(job.getStreamSessionId()));
  }

  private static WorkerRegistration workerOf(UUID sourceNamespaceId) {
    var registration = registration(UUID.randomUUID(), 1).toBuilder();
    registration
        .getCapabilitiesBuilder()
        .clearSourceNamespaceIds()
        .addSourceNamespaceIds(toProto(sourceNamespaceId));
    return registration.build();
  }

  private static VariantJob jobIn(UUID sourceNamespaceId) {
    var job = variantJob().toBuilder();
    job.getSourceBuilder().setSourceNamespaceId(toProto(sourceNamespaceId));
    return job.build();
  }
}
