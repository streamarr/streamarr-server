package com.streamarr.server.services.streaming.remote.upload;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static com.streamarr.server.services.streaming.remote.upload.SegmentUploadTickets.admitted;
import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.ForwardingPreparedSegment;
import com.streamarr.server.services.streaming.remote.FakeSegmentUploadSessions;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.UploadSegmentRequest;
import com.streamarr.transcode.v1.UploadSegmentResponse;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.WorkerIdentity;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Segment Upload Reclaim Tests")
class SegmentUploadReclaimTest {

  private static final Duration MAXIMUM_UPLOAD_AGE = Duration.ofSeconds(30);

  @Test
  @DisplayName("Should terminate an upload when admission reclaims its expired ticket")
  void shouldTerminateUploadWhenAdmissionReclaimsExpiredTicket() {
    var clock = new MutableClock();
    var admission = oneUploadAtATime().clock(clock).build().admission();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var job = variantJob(sourceNamespaceId);
    var workerSessionId = UUID.randomUUID();

    var error = new AtomicReference<Throwable>();
    var observer =
        SegmentUploadObserver.builder()
            .authenticatedWorkerId(workerId)
            .workerConnections(FakeSegmentUploadSessions.authorizingEveryUpload())
            .segmentStore(new FakeSegmentStore())
            .responseObserver(errorCapturingResponseObserver(error))
            .uploadTicket(admitted(admission.tryAdmit(workerId)))
            .build();
    var partialData = ByteString.copyFromUtf8("partial");
    observer.onNext(
        UploadSegmentRequest.newBuilder()
            .setMetadata(
                metadataBuilder(workerSessionId, worker, job)
                    .setContentLengthBytes(partialData.size() + 1L))
            .build());
    observer.onNext(UploadSegmentRequest.newBuilder().setData(partialData).build());
    assertThat(error.get()).isNull();

    clock.advance(MAXIMUM_UPLOAD_AGE.plusSeconds(1));
    try (var successor = admitted(admission.tryAdmit(UUID.randomUUID()))) {
      assertThat(successor.tryReserve(partialData.size() + 1L)).isTrue();
    }

    assertThat(error.get())
        .as("reclaim must terminate the observer without waiting for another onNext")
        .isNotNull();
    assertThat(Status.fromThrowable(error.get()).getCode())
        .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
  }

  @Test
  @DisplayName(
      "Should discard the upload's temporary bytes when admission reclaims its ticket before the upload's first data")
  void shouldDiscardTemporaryBytesWhenAdmissionReclaimsTicketBeforeFirstData() {
    var clock = new MutableClock();
    var admission = oneUploadAtATime().clock(clock).build().admission();
    var workerId = UUID.randomUUID();
    var sourceNamespaceId = UUID.randomUUID();
    var worker = worker(workerId);
    var job = variantJob(sourceNamespaceId);
    var workerSessionId = UUID.randomUUID();
    var discarded = new AtomicBoolean();
    // The ticket expires and a successor reclaims it after the upload reserved its bytes and
    // before the upload learns of the reclaim.
    var store =
        new FakeSegmentStore() {
          @Override
          public PreparedSegment prepareSegment(
              StreamSessionRegistration registration, String segmentName) {
            clock.advance(MAXIMUM_UPLOAD_AGE.plusSeconds(1));
            admitted(admission.tryAdmit(UUID.randomUUID())).close();
            return new ForwardingPreparedSegment(super.prepareSegment(registration, segmentName)) {
              @Override
              public void close() {
                discarded.set(true);
              }
            };
          }
        };
    var error = new AtomicReference<Throwable>();
    var observer =
        SegmentUploadObserver.builder()
            .authenticatedWorkerId(workerId)
            .workerConnections(FakeSegmentUploadSessions.authorizingEveryUpload())
            .segmentStore(store)
            .responseObserver(errorCapturingResponseObserver(error))
            .uploadTicket(admitted(admission.tryAdmit(workerId)))
            .build();

    observer.onNext(
        UploadSegmentRequest.newBuilder()
            .setMetadata(metadataBuilder(workerSessionId, worker, job).setContentLengthBytes(8L))
            .build());

    assertThat(Status.fromThrowable(error.get()).getCode())
        .isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    assertThat(discarded).isTrue();
  }

  // One upload at a time, so a successor is admitted only by reclaiming the expired ticket.
  private static AdmissionLimits.AdmissionLimitsBuilder oneUploadAtATime() {
    return AdmissionLimits.builder()
        .maximumConcurrentUploads(1)
        .maximumBufferedBytes(1024)
        .maximumUploadsPerWorker(8)
        .maximumUploadAge(MAXIMUM_UPLOAD_AGE);
  }

  @Builder
  private record AdmissionLimits(
      int maximumConcurrentUploads,
      long maximumBufferedBytes,
      int maximumUploadsPerWorker,
      Duration maximumUploadAge,
      Clock clock) {

    private SegmentUploadAdmission admission() {
      return new SegmentUploadAdmission(
          maximumConcurrentUploads,
          maximumBufferedBytes,
          maximumUploadsPerWorker,
          maximumUploadAge,
          clock);
    }
  }

  private static WorkerIdentity worker(UUID workerId) {
    return WorkerIdentity.newBuilder()
        .setWorkerId(toProto(workerId))
        .setBootId(toProto(UUID.randomUUID()))
        .build();
  }

  private static VariantJob variantJob(UUID sourceNamespaceId) {
    return VariantJob.newBuilder()
        .setStreamSessionId(toProto(UUID.randomUUID()))
        .setJobId(toProto(UUID.randomUUID()))
        .setJobAttemptId(toProto(UUID.randomUUID()))
        .setSource(
            MediaSourceRef.newBuilder()
                .setSourceNamespaceId(toProto(sourceNamespaceId))
                .setRelativeKey("movie.mkv"))
        .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
        .build();
  }

  private static SegmentUploadMetadata.Builder metadataBuilder(
      UUID workerSessionId, WorkerIdentity worker, VariantJob job) {
    return SegmentUploadMetadata.newBuilder()
        .setWorkerSessionId(toProto(workerSessionId))
        .setWorker(worker)
        .setStreamSessionId(job.getStreamSessionId())
        .setJobId(job.getJobId())
        .setJobAttemptId(job.getJobAttemptId())
        .setVariantLabel(job.getVariant().getVariantLabel())
        .setSegmentName("segment0.m4s")
        .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
  }

  private static StreamObserver<UploadSegmentResponse> errorCapturingResponseObserver(
      AtomicReference<Throwable> error) {
    return new StreamObserver<>() {
      @Override
      public void onNext(UploadSegmentResponse value) {
        // This observer records only terminal errors.
      }

      @Override
      public void onError(Throwable throwable) {
        error.set(throwable);
      }

      @Override
      public void onCompleted() {
        // This observer records only terminal errors.
      }
    };
  }

  private static final class MutableClock extends Clock {

    private Instant instant = Instant.parse("2026-01-01T00:00:00Z");

    private void advance(Duration duration) {
      instant = instant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
