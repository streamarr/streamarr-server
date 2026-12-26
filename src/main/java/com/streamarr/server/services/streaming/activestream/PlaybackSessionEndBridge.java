package com.streamarr.server.services.streaming.activestream;

import com.streamarr.instances.v1.PlaybackSessionEndProto.PlaybackSessionEndRequested;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import java.util.UUID;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Tells the other server instances through NATS that a ServerAdmin ends a playback session, and
 * ends each one that another instance names. The instance that asks has checked the authority.
 */
@Slf4j
@Component
@ConditionalOnNats
public class PlaybackSessionEndBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final PlaybackSessionService playbackSessions;

  public PlaybackSessionEndBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull PlaybackSessionService playbackSessions) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.playbackSessions = playbackSessions;
    nats.subscribe(NatsSubject.PLAYBACK_SESSION_ENDS, this::receive);
  }

  /**
   * Whether NATS took the message for the other server instances. Without a connection it sends
   * nothing, because a late message could end a stream that nobody wants to end any more.
   */
  boolean tellTheOthers(@NonNull UUID playbackSessionId) {
    return nats.isConnected()
        && nats.publish(
            NatsSubject.PLAYBACK_SESSION_ENDS,
            PlaybackSessionEndRequested.newBuilder()
                .setServerInstanceId(serverInstance.id().toString())
                .setPlaybackSessionId(playbackSessionId.toString())
                .build());
  }

  // The cleanup of a stream session can hang, so each end has a thread of its own.
  private void receive(PlaybackSessionEndRequested message) {
    if (serverInstance.isSelf(message.getServerInstanceId())) {
      return;
    }

    var playbackSessionId = UUID.fromString(message.getPlaybackSessionId());
    Thread.ofVirtual().name("playback-session-end").start(() -> end(playbackSessionId));
  }

  private void end(UUID playbackSessionId) {
    try {
      playbackSessions.administrativelyEnd(playbackSessionId);
    } catch (RuntimeException e) {
      log.warn("The end of playback session {} left something behind.", playbackSessionId, e);
    }
  }
}
