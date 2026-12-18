package com.streamarr.server.services.streaming.signed;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.services.streaming.StreamUrlLimit;
import java.util.UUID;
import java.util.function.LongSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * Admits a stream session when its stream URL requests fit the server's request header size limit
 * with its start position, subtitle extraction and starting text track at their longest. A return
 * decides its delivery again, so it can sign a longer record and still be refused as too long.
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
    var pathBytes =
        session.getSessionId().toString().length()
            + signedDecisions.longestSignedDecisionsLength(session, playbackSessionId);
    return pathBytes + REQUEST_ALLOWANCE_BYTES <= maximumRequestHeaderBytes.getAsLong();
  }
}
