package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.WORKER_ID;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.collecting;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registration;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.VariantJob;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
class JobAttemptsTest {

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final JobAttempts attempts = new JobAttempts(new HeldSegmentRequests(meters), meters);

  @Test
  @DisplayName("Should require the registration monitor to start a job attempt")
  void shouldRequireTheRegistrationMonitorToStartAJobAttempt() {
    var route = acceptedRoute();
    var job = VariantJob.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var dispatch = new VariantDispatch.UnknownMode();

    assertThatThrownBy(() -> attempts.start(route, job, dispatch))
        .isInstanceOf(IllegalStateException.class);
    assertThat(attempts.slotsInUse(route)).isZero();
  }

  private Optional<ActiveJobAttempt> start(JobAttemptRoute route, VariantJob job) {
    synchronized (route) {
      return attempts.start(route, job, new VariantDispatch.UnknownMode());
    }
  }

  @Test
  @DisplayName("Should keep the first assignment when another route offers the same attempt")
  void shouldKeepTheFirstAssignmentWhenAnotherRouteOffersTheSameAttempt() {
    var owner = acceptedRoute();
    var other = acceptedRoute();
    var job = VariantJob.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var first = start(owner, job).orElseThrow();

    assertThat(start(other, job)).isEmpty();
    assertThat(start(owner, job)).isEmpty();

    assertThat(attempts.slotsInUse(other)).isZero();
    assertThat(attempts.releaseJobAttempt(first)).contains(job);
    assertThat(attempts.slotsInUse(owner)).isZero();
  }

  private static JobAttemptRoute acceptedRoute() {
    var route = new JobAttemptRoute(WORKER_ID, registration(), collecting(new ArrayList<>()));
    route.commands.accept(ProbeReportLimits.DEFAULT, SubtitleReportLimits.DEFAULT);
    return route;
  }

  @Test
  @DisplayName("Should leave the new assignment intact when the first route rolls back twice")
  void shouldLeaveTheNewAssignmentIntactWhenTheFirstRouteRollsBackTwice() {
    var first = acceptedRoute();
    var next = acceptedRoute();
    var job = VariantJob.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var previous = start(first, job).orElseThrow();
    assertThat(attempts.releaseJobAttempt(previous)).contains(job);
    var current = start(next, job).orElseThrow();

    assertThat(attempts.releaseJobAttempt(previous)).isEmpty();
    assertThat(attempts.drain(first)).isEmpty();

    assertThat(attempts.slotsInUse(next)).isOne();
    assertThat(attempts.releaseJobAttempt(current)).contains(job);
  }

  @Test
  @DisplayName("Should refuse an admitted upload when its exact registration has drained")
  void shouldRefuseAnAdmittedUploadWhenItsExactRegistrationHasDrained() {
    var worker = registration();
    var route = new JobAttemptRoute(WORKER_ID, worker, collecting(new ArrayList<>()));
    route.commands.accept(ProbeReportLimits.DEFAULT, SubtitleReportLimits.DEFAULT);
    var job = VariantJob.newBuilder().setJobAttemptId(toProto(UUID.randomUUID())).build();
    var active = start(route, job).orElseThrow();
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
