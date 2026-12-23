package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.transcode.v1.VariantJob;
import lombok.NonNull;

/** A variant's job with the registration of its stream session, which the worker does not learn. */
public record StreamSessionJob(
    @NonNull StreamSessionRegistration registration, @NonNull VariantJob job) {

  public StreamSessionJob {
    var streamSessionId = fromProto(job.getStreamSessionId());
    if (!streamSessionId.equals(registration.streamSessionId())) {
      throw new IllegalArgumentException(
          "A job of stream session %s cannot run for %s".formatted(streamSessionId, registration));
    }
  }
}
