package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.PreemptionPolicy;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.streaming.ViewerStatusSource;
import com.streamarr.transcode.v1.VariantJob;
import lombok.Builder;
import lombok.NonNull;

/**
 * A variant's job with the registration of its stream session, which the worker does not learn, the
 * source of the viewer's status, and what a full worker may stop to run it.
 */
@Builder(toBuilder = true)
public record StreamSessionJob(
    @NonNull StreamSessionRegistration registration,
    @NonNull VariantJob job,
    @NonNull ViewerStatusSource viewerStatusSource,
    @NonNull PreemptionPolicy preemptionPolicy) {

  public StreamSessionJob(StreamSessionRegistration registration, VariantJob job) {
    this(registration, job, ViewerStatusSource.NONE, PreemptionPolicy.NEVER);
  }

  public StreamSessionJob {
    var streamSessionId = fromProto(job.getStreamSessionId());
    if (!streamSessionId.equals(registration.streamSessionId())) {
      throw new IllegalArgumentException(
          "A job of stream session %s cannot run for %s".formatted(streamSessionId, registration));
    }
  }

  // Lombok skips its own builder() because this one exists.
  public static StreamSessionJobBuilder builder() {
    return new StreamSessionJobBuilder().preemptionPolicy(PreemptionPolicy.NEVER);
  }

  boolean mayStopLeftVariant() {
    return preemptionPolicy == PreemptionPolicy.LEFT_VARIANT;
  }
}
