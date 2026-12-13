package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
class JobAttemptsTest {

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final JobAttempts attempts = new JobAttempts(new HeldSegmentRequests(meters), meters);

  @Test
  @DisplayName("Should refuse an admitted upload when its exact registration has drained")
  void shouldRefuseAnAdmittedUploadWhenItsExactRegistrationHasDrained() {
    var worker = registration();
    var route = new JobAttemptRoute(WORKER_ID, worker, collecting(new ArrayList<>()));
    route.commands.accept(ProbeReportLimits.DEFAULT, SubtitleReportLimits.DEFAULT);
    var job = VariantJob.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var active = attempts.start(route, job, new VariantDispatch.UnknownMode()).orElseThrow();
    var upload =
        SegmentUploadMetadata.newBuilder()
            .setWorkerSessionId(toProto(route.workerSessionId()))
            .setWorker(worker.getWorker())
            .setJobAttemptId(job.getJobAttemptId())
            .build();
    assertThat(attempts.authorizesUpload(route, upload)).isTrue();

    assertThat(attempts.drain(route)).containsExactly(job);

    assertThat(
            attempts.publishIfStillAuthorized(
                active,
                upload,
                () -> {
                  throw new AssertionError("A drained attempt reached storage");
                }))
        .isEmpty();
    assertThat(attempts.releaseJobAttempt(active)).isEmpty();
    assertThat(attempts.slotsInUse(route)).isZero();
  }
}
