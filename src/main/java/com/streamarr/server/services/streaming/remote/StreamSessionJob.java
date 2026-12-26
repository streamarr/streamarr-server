package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.JobAttemptDescriber;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.transcode.v1.VariantJob;
import lombok.Builder;
import lombok.NonNull;

/**
 * A variant's job with the registration of its stream session, which the worker does not learn, the
 * describer of its job attempts, and whether a full worker may stop a left variant to run it.
 */
@Builder(toBuilder = true)
public record StreamSessionJob(
    @NonNull StreamSessionRegistration registration,
    @NonNull VariantJob job,
    @NonNull JobAttemptDescriber describer,
    boolean mayStopLeftVariant) {

  public StreamSessionJob(StreamSessionRegistration registration, VariantJob job) {
    this(registration, job, JobAttemptDescriber.SILENT, false);
  }

  public StreamSessionJob {
    var streamSessionId = fromProto(job.getStreamSessionId());
    if (!streamSessionId.equals(registration.streamSessionId())) {
      throw new IllegalArgumentException(
          "A job of stream session %s cannot run for %s".formatted(streamSessionId, registration));
    }
  }
}
