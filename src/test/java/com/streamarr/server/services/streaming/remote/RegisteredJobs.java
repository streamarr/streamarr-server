package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.transcode.v1.VariantJob;
import lombok.experimental.UtilityClass;

@UtilityClass
public class RegisteredJobs {

  /** The job with the one registration of a stream session that never starts again. */
  public static StreamSessionJob registered(VariantJob job) {
    return new StreamSessionJob(reg(fromProto(job.getStreamSessionId())), job);
  }
}
