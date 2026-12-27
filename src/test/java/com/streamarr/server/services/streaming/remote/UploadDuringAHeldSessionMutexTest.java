package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.softwareEncoder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.transcode.v1.VideoCodecFamily.VIDEO_CODEC_FAMILY_H264;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.concurrency.MutexFactory;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.remote.ReportingWorker.SegmentUpload;
import com.streamarr.server.services.streaming.remote.variant.RemoteTranscodeExecutor;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptStarted;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerVerifiedVideoEncoder;
import io.grpc.Status;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// Slow work on a stream session holds its mutex. A real worker upload stores a media segment
// meanwhile, with the server's own listeners behind it.
@Tag("UnitTest")
@DisplayName("Upload During a Held Session Mutex Tests")
class UploadDuringAHeldSessionMutexTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  private static final WorkerVerifiedVideoEncoder ENCODER =
      softwareEncoder(VIDEO_CODEC_FAMILY_H264, "libx264");

  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final MutexFactory<StreamSessionRegistration> mutexes = new MutexFactory<>();
  private final FakeSegmentStore store = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final InProcessListener listener =
      InProcessListener.serving(
          InProcessListener.defaultSessions()
              .segmentStore(store)
              .stillRegistered(streamSessions::isRegistered)
              .eventPublisher(events));
  private final StreamingRigFixture.StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(
              new RemoteTranscodeExecutor(
                  listener.sessions(), SOURCE_NAMESPACE_ID, Path.of("/media")))
          .segmentStore(store)
          .properties(StreamingProperties.builder().build())
          .runtimeRegistry(streamSessions)
          .heldRequests(listener.sessions().heldSegmentRequests())
          .sessionMutex(mutexes)
          .build();
  private final ReportingWorker worker =
      ReportingWorker.connect(listener, registration(UUID.randomUUID(), ENCODER));

  UploadDuringAHeldSessionMutexTest() {
    var progress = new JobAttemptProgressListener(rig.lifecycle());
    events.whilePublishing(event -> {
      switch (event) {
        case MediaSegmentPublishedEvent stored ->
            rig.mediaSegmentPublications().onMediaSegmentPublished(stored);
        case JobAttemptProgressedEvent progressed -> progress.onJobAttemptProgressed(progressed);
        default -> {
          // No other event has a listener here.
        }
      }
    });
  }

  @Test
  @DisplayName(
      "Should finish an upload and count its media segment when another thread holds the stream"
          + " session's mutex")
  void shouldFinishAnUploadAndCountItsMediaSegmentWhenAnotherThreadHoldsTheMutex()
      throws Exception {
    var session = watching480p();
    var upload = uploadWithAllItsBytes("segment0.m4s");
    var held = new CountDownLatch(1);

    // The mutex is free again before the end of an upload that waited for it.
    try (var completion = BoundedTask.start(() -> completeOnce(held, upload));
        var holder = BoundedTask.start(() -> holdMutexOf(session, held))) {
      assertThat(completion.await(BOUND).getCode()).isEqualTo(Status.Code.OK);
      assertThat(session.runningJobAttempt("480p").hasStored(0)).isTrue();
      assertThat(holder.isDone()).as("the mutex was free again").isFalse();
    }
  }

  // Holds the mutex until the end of the test interrupts this thread.
  private void holdMutexOf(StreamSession session, CountDownLatch held) throws InterruptedException {
    var mutex = mutexes.getMutex(session.getRegistration());
    mutex.lock();
    try {
      held.countDown();
      new CountDownLatch(1).await();
    } finally {
      mutex.unlock();
    }
  }

  private static Status completeOnce(CountDownLatch held, SegmentUpload upload)
      throws InterruptedException {
    assertThat(held.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
    return upload.complete();
  }

  private StreamSession watching480p() {
    var session = defaultLadderSessionBuilder().build();
    streamSessions.register(session);
    rig.lifecycle().startListedVariant(session, firstListedVariant(session));
    return session;
  }

  // The bytes arrive before the mutex is held, because they restart the stall clock under it.
  private SegmentUpload uploadWithAllItsBytes(String segmentName) {
    var job = startedJob();
    worker.reportStarted(
        JobAttemptStarted.newBuilder()
            .setJobAttemptId(job.getJobAttemptId())
            .setEncoderBackend(ENCODER.getBackend())
            .build());
    var upload = worker.startUpload(worker.segmentOf(job, segmentName));
    upload.sendData();
    return upload;
  }

  private VariantJob startedJob() {
    return worker.commands().stream()
        .filter(EstablishWorkerSessionResponse::hasStartVariant)
        .map(command -> command.getStartVariant().getJob())
        .findFirst()
        .orElseThrow();
  }
}
