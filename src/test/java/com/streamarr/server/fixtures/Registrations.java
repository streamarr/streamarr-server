package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import lombok.experimental.UtilityClass;

@UtilityClass
public class Registrations {

  /**
   * The one registration of a stream session that never starts again. It is the same for each call,
   * so a test can build its stream session, jobs and segments from the identifier alone.
   */
  public static StreamSessionRegistration reg(UUID streamSessionId) {
    var id = UUID.nameUUIDFromBytes(streamSessionId.toString().getBytes(StandardCharsets.UTF_8));
    return new StreamSessionRegistration(streamSessionId, id);
  }
}
