package com.streamarr.server.services.streaming.playbacksession;

import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.subtitle.v1.SubtitleEvent;
import com.streamarr.subtitle.v1.SubtitleExtractionFinished;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Publishes each subtitle extraction that finishes on this server instance to the other instances
 * through NATS, and hands the ones that they publish to this instance's announcer.
 */
@Component
@ConditionalOnNats
public class SubtitleEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final SubtitleExtractionAnnouncer announcer;

  @Builder
  SubtitleEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull SubtitleExtractionAnnouncer announcer) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.announcer = announcer;
    nats.subscribe(NatsSubject.SUBTITLE_EVENTS, this::receive);
  }

  @EventListener
  public void onSubtitleExtractionFinished(SubtitleExtractionFinishedEvent event) {
    var finished =
        SubtitleExtractionFinished.newBuilder().setMediaFileId(event.mediaFileId().toString());
    nats.publish(
        NatsSubject.SUBTITLE_EVENTS,
        SubtitleEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setSubtitleExtractionFinished(finished)
            .build());
  }

  private void receive(SubtitleEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case SUBTITLE_EXTRACTION_FINISHED -> {
        var mediaFileId = event.getSubtitleExtractionFinished().getMediaFileId();
        announcer.onSubtitleExtractionFinished(
            new SubtitleExtractionFinishedEvent(UUID.fromString(mediaFileId)));
      }
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }
}
