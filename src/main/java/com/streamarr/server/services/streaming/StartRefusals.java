package com.streamarr.server.services.streaming;

import com.streamarr.server.services.auth.AuthenticatedIdentity;
import java.util.Optional;
import java.util.UUID;

/** Why the server would refuse every new stream session of a media file, whatever it plays. */
@FunctionalInterface
public interface StartRefusals {

  /** Empty does not promise that a stream session starts. */
  Optional<CreateStreamSessionRejection> of(AuthenticatedIdentity identity, UUID mediaFileId);
}
