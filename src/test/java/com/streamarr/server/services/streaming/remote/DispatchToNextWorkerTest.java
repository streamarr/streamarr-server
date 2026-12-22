package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.keyframeVerifiedHardwareEncoder;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.SegmentRequestFixture.earliestArrivingSegmentRequestBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.services.streaming.streamsession.RecoveryResult;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VideoCodecFamily;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The first worker of each dispatch receives the start and disconnects before it returns. */
@Tag("UnitTest")
@DisplayName("Dispatch To The Next Worker Tests")
class DispatchToNextWorkerTest {

  private static final String VARIANT = StreamSession.defaultVariant();

  private final InProcessListener listener = InProcessListener.withDefaults();
  private final RemoteTranscodeExecutor executor =
      new RemoteTranscodeExecutor(listener.sessions(), SOURCE_NAMESPACE_ID, Path.of("/media"));
  private ReportingWorker first;
  private ReportingWorker next;

  // The server tries a hardware encoder's worker before a software encoder's (ADR 0009).
  @BeforeEach
  void connectWorkers() {
    first =
        ReportingWorker.connect(
            listener,
            registration(
                UUID.randomUUID(),
                keyframeVerifiedHardwareEncoder(
                    VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "h264_nvenc")),
            new DisconnectAtStart());
    next =
        ReportingWorker.connect(
            listener,
            registration(
                UUID.randomUUID(),
                softwareEncoder(VideoCodecFamily.VIDEO_CODEC_FAMILY_H264, "libx264")));
  }

  // ADR 0069: the server creates a job attempt with a fresh id each time it dispatches a job.
  @Test
  @DisplayName(
      "Should send the job to the next worker as a new job attempt when the first worker"
          + " disconnects after it received the start")
  void
      shouldSendTheJobToTheNextWorkerAsANewJobAttemptWhenTheFirstWorkerDisconnectsAfterItReceivedTheStart() {
    executor.start(h264Encode());

    assertThat(startedOn(next).getJobId()).isEqualTo(startedOn(first).getJobId());
    assertThat(startedOn(next).getJobAttemptId())
        .as("the first worker already received the start under its job attempt")
        .isNotEqualTo(startedOn(first).getJobAttemptId());
  }

  @Test
  @DisplayName(
      "Should answer with the job attempt that the next worker runs when the first worker"
          + " disconnects after it received the start")
  void
      shouldAnswerWithTheJobAttemptThatTheNextWorkerRunsWhenTheFirstWorkerDisconnectsAfterItReceivedTheStart() {
    var handle = executor.start(h264Encode());

    assertThat(handle.attemptId()).isEqualTo(fromProto(startedOn(next).getJobAttemptId()));
  }

  @Test
  @DisplayName(
      "Should keep the stall clock of the next worker's job attempt when progress that the server"
          + " accepted from the disconnected first worker arrives late")
  void
      shouldKeepTheStallClockOfTheNextWorkersJobAttemptWhenProgressOfTheDisconnectedFirstWorkerArrivesLate() {
    var clock = new MutableClock();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var lifecycle =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(executor)
            .segmentStore(new FakeSegmentStore())
            .properties(StreamingProperties.builder().build())
            .runtimeRegistry(registry)
            .clock(clock)
            .build()
            .lifecycle();
    var session =
        StreamSessionFixture.defaultSessionBuilder()
            .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("h264"))
            .build();
    var streamSessionId = session.getSessionId();
    registry.save(session);
    lifecycle.startFirstListedVariant(session);
    var waiting =
        earliestArrivingSegmentRequestBuilder()
            .sessionId(streamSessionId)
            .segmentName("segment0.m4s")
            .build();
    assertThat(lifecycle.recoverResolved(waiting).result()).isEqualTo(RecoveryResult.WAITING);
    var untilStall = lifecycle.timeUntilStall(streamSessionId, VARIANT);
    clock.advance(Duration.ofSeconds(5));

    new JobAttemptProgressListener(lifecycle).onJobAttemptProgressed(progressOf(startedOn(first)));

    assertThat(lifecycle.timeUntilStall(streamSessionId, VARIANT))
        .isEqualTo(untilStall.minusSeconds(5));
  }

  private static TranscodeRequest h264Encode() {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of("/media/movie.mkv"))
        .transcodeDecision(StreamSessionFixture.fullTranscodeDecision("h264"))
        .build();
  }

  private static JobAttemptProgressedEvent progressOf(VariantJob job) {
    return JobAttemptProgressedEvent.builder()
        .streamSessionId(fromProto(job.getStreamSessionId()))
        .jobAttemptId(fromProto(job.getJobAttemptId()))
        .variantLabel(job.getVariant().getVariantLabel())
        .build();
  }

  private static VariantJob startedOn(ReportingWorker worker) {
    var starts =
        worker.commands().stream().filter(EstablishWorkerSessionResponse::hasStartVariant).toList();
    assertThat(starts).as("the starts that the worker received").hasSize(1);
    return starts.getFirst().getStartVariant().getJob();
  }

  /** The first worker's connection, lost inside the send that delivers its start. */
  private final class DisconnectAtStart implements StreamObserver<EstablishWorkerSessionResponse> {

    @Override
    public void onNext(EstablishWorkerSessionResponse command) {
      if (command.hasStartVariant()) {
        first.disconnect();
      }
    }

    @Override
    public void onError(Throwable failure) {
      // The server closes the lost worker session.
    }

    @Override
    public void onCompleted() {
      // The server closes the lost worker session.
    }
  }
}
