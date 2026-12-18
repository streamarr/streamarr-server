package com.streamarr.server.services.streaming;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.UUID;
import java.util.function.Supplier;

/** Starts a stream session that this process lacks from its stream URL's signed decisions. */
@FunctionalInterface
public interface MissingStreamSessions {

  /** Reads no signed decisions while the process holds the stream session (ADR 0119). */
  void startIfMissing(
      UUID streamSessionId, Supplier<String> signedDecisions, AuthenticatedIdentity identity);
}
