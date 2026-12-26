package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.variantJob;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.local.LocalSegmentStore;
import com.streamarr.server.services.streaming.remote.PausingSegmentStore.PublicationPause;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.VariantJob;
import io.grpc.Status;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Late Upload During Stream Session End Tests")
class LateUploadDuringStreamSessionEndTest {

  // Well inside the five seconds for which a store holds a publication.
  private static final Duration BOUND = Duration.ofSeconds(2);

  @TempDir private Path segmentFolder;

  @Test
  @DisplayName(
      "Should keep no file of an ended stream session when a worker disconnects during its upload"
          + " and another worker's upload is stored after its job attempt stopped")
  void shouldKeepNoFileOfAnEndedSessionWhenUploadsOfAStoppedAndOfALeavingWorkerFinishLate()
      throws Exception {
    var stoppedStore = new PausingSegmentStore(new LocalSegmentStore(segmentFolder));
    var lateStore = new PausingSegmentStore(stoppedStore);
    var listener =
        InProcessListener.serving(InProcessListener.defaultSessions().segmentStore(lateStore));
    var sessions = listener.sessions();
    var stoppedJob = variantJob();
    var lateJob = otherVariantOf(stoppedJob);
    var streamSessionId = fromProto(stoppedJob.getStreamSessionId());
    lateStore.acceptSegmentsOf(reg(streamSessionId));
    var stopped = connectAndStart(listener, stoppedJob);
    var leaving = connectAndStart(listener, lateJob);

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        var stoppedUpload =
            pausedUpload(
                executor,
                stoppedStore,
                () -> stopped.upload(stopped.segmentOf(stoppedJob, "segment0.m4s")));
        var lateUpload =
            pausedUpload(
                executor,
                lateStore,
                () -> leaving.upload(leaving.segmentOf(lateJob, "segment0.m4s")));
        leaving.disconnect();
        BoundedTask.runWithin(
            BOUND, () -> sessions.stopStreamSessionAndForgetFailures(reg(streamSessionId)));
        assertThat(stopped.commands().getLast().getStopVariant().getJobAttemptId())
            .isEqualTo(stoppedJob.getJobAttemptId());
        assertThat(
                sessions.isRunning(reg(streamSessionId), stoppedJob.getVariant().getVariantLabel()))
            .isFalse();
        stoppedStore.releasePublication();
        assertThat(stoppedUpload)
            .succeedsWithin(BOUND)
            .extracting(Status::getCode)
            .isEqualTo(Status.Code.OK);
        lateStore.deleteSegmentsOf(reg(streamSessionId));

        lateStore.releasePublication();

        assertThat(lateUpload)
            .succeedsWithin(BOUND)
            .extracting(Status::getCode)
            .isEqualTo(Status.Code.PERMISSION_DENIED);
      } finally {
        stoppedStore.releasePublication();
        lateStore.releasePublication();
      }
    }

    assertThat(segmentFolder).isEmptyDirectory();
  }

  private static VariantJob otherVariantOf(VariantJob job) {
    var other = variantJob().toBuilder().setStreamSessionId(job.getStreamSessionId());
    other.getVariantBuilder().setVariantLabel("480p");
    return other.build();
  }

  private static ReportingWorker connectAndStart(InProcessListener listener, VariantJob job) {
    var worker = ReportingWorker.connect(listener, registration(UUID.randomUUID(), 1));
    assertThat(
            listener
                .sessions()
                .dispatchTo(worker.executionTarget(), registered(job), Optional.empty()))
        .isInstanceOf(JobDispatch.Dispatched.class);
    return worker;
  }

  private static Future<Status> pausedUpload(
      ExecutorService executor, PausingSegmentStore store, Callable<Status> upload)
      throws InterruptedException {
    store.pauseNextPublication(PublicationPause.BEFORE_THE_SEGMENT_IS_READABLE);
    var pausedUpload = executor.submit(upload);
    store.awaitPausedPublication();
    return pausedUpload;
  }
}
