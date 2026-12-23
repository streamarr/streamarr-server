package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;

/** Drops delivery state and wakes held requests after a stream session ends. */
@FunctionalInterface
public interface SessionDeliveryCleanup {

  void forgetSession(StreamSessionRegistration registration);
}
