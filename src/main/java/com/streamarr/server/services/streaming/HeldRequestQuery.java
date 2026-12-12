package com.streamarr.server.services.streaming;

import java.util.UUID;

/** Whether a player waits on a variant's job attempt, including through an audio rendition. */
@FunctionalInterface
public interface HeldRequestQuery {

  boolean holdsRequestsOn(UUID sessionId, String variantLabel);
}
