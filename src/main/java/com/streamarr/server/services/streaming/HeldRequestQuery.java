package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;

/** Whether a player waits on a variant's job attempt, including through an audio rendition. */
@FunctionalInterface
public interface HeldRequestQuery {

  boolean holdsRequestsOn(StreamSessionRegistration registration, String variantLabel);
}
