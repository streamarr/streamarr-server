package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;

/** Wakes held requests and drops delivery state after a stream session ends. */
public interface SessionDeliveryCleanup {

  /** Wakes the requests held on the ended stream session. Comes before each step that can hang. */
  void wakeHeldRequests(StreamSessionRegistration registration);

  /** Drops the delivery state of the ended stream session, as the last step of its cleanup. */
  void forgetSession(StreamSessionRegistration registration);
}
