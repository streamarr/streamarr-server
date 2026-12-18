package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSession;

/** Whether the server accepts the requests that a stream session's stream URLs lead to. */
@FunctionalInterface
public interface StreamUrlLimit {

  boolean admits(StreamSession session);
}
