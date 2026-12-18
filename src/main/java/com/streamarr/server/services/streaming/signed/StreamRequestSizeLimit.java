package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import java.util.UUID;
import java.util.function.LongSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * Admits a stream session when the requests of its stream URLs, which carry its signed decisions,
 * fit the server's request header size limit. Admitting signs the decisions for the playback.
 */
@RequiredArgsConstructor
public class StreamRequestSizeLimit implements StreamUrlLimit {
  // Beside the stream session ID and signed decisions, a stream request's path, resource name,
  // playback token, request line and a browser's headers and cookies take at most this much.
  private static final long REQUEST_ALLOWANCE_BYTES = 3_072;

  @NonNull private final SignedDecisionsService signedDecisions;
  @NonNull private final LongSupplier maximumRequestHeaderBytes;

  @Override
  public boolean admits(@NonNull StreamSession session, @NonNull UUID playbackSessionId) {
    var signed = signedDecisions.signedDecisionsOf(session, playbackSessionId);
    var pathBytes = session.getSessionId().toString().length() + signed.length();
    return pathBytes + REQUEST_ALLOWANCE_BYTES <= maximumRequestHeaderBytes.getAsLong();
  }
}
