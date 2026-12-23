package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Starts a stream session that this process lacks from its stream URL's signed decisions. */
@FunctionalInterface
public interface MissingStreamSessions {

  /**
   * Answers the registration that the process holds then, or empty when the signed decisions or
   * live authority refuse a start. Reads no signed decisions while the process holds the stream
   * session (ADR 0119).
   */
  Optional<StreamSessionRegistration> startIfMissing(
      UUID streamSessionId, Supplier<StreamRequestUrl> url, AuthenticatedIdentity identity);
}
