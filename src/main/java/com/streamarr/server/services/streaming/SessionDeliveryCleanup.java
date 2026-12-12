package com.streamarr.server.services.streaming;

import java.util.UUID;

/** Drops delivery state and wakes held requests after a stream session ends. */
@FunctionalInterface
public interface SessionDeliveryCleanup {

  void forgetSession(UUID sessionId);
}
