package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;
import java.util.Optional;
import lombok.NonNull;

/** What a player's request finds when it accesses a stream session. */
public sealed interface StreamSessionAccess {

  /** The stream session admits the request, which counts as an access of it. */
  record Granted(@NonNull StreamSession session) implements StreamSessionAccess {}

  /** The stream session is registered and does not admit the request. */
  record Refused() implements StreamSessionAccess {}

  /** No stream session with the requested identifier is registered. */
  record Missing() implements StreamSessionAccess {}

  default Optional<StreamSession> granted() {
    return this instanceof Granted(var session) ? Optional.of(session) : Optional.empty();
  }
}
