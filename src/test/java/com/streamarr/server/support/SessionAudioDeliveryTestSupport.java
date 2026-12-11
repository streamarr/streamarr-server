package com.streamarr.server.support;

import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamSession;

public final class SessionAudioDeliveryTestSupport {

  private SessionAudioDeliveryTestSupport() {}

  public static SessionAudioDelivery.Renditions renditionsOf(StreamSession session) {
    return switch (session.getTranscodeDecision().audioDelivery()) {
      case SessionAudioDelivery.Renditions renditions -> renditions;
      case SessionAudioDelivery.Multiplexed multiplexed ->
          throw new AssertionError("expected audio renditions but got " + multiplexed);
    };
  }
}
