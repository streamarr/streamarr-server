package com.streamarr.server.graphql.subscriptions;

import com.streamarr.playbackreport.v1.PlaybackReportEvent;
import com.streamarr.playbackreport.v1.PlaybackReportsChanged;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.services.playbackreport.events.PlaybackReportsChangeCommittedEvent;
import java.util.UUID;
import lombok.NonNull;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Publishes this server instance's committed changes to the playback reports to the other instances
 * through NATS, by id alone, and hands the changes that they publish to this instance's listener.
 */
@Component
@ConditionalOnNats
public class PlaybackReportEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final PlaybackReportEventListener playbackReports;

  PlaybackReportEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull PlaybackReportEventListener playbackReports) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.playbackReports = playbackReports;
    nats.subscribe(NatsSubject.PLAYBACK_REPORT_EVENTS, this::receive);
  }

  @EventListener
  public void onPlaybackReportsChangeCommitted(PlaybackReportsChangeCommittedEvent event) {
    var changed =
        PlaybackReportsChanged.newBuilder()
            .addAllPlaybackReportIds(
                event.playbackReportIds().stream().map(UUID::toString).toList());
    nats.publish(
        NatsSubject.PLAYBACK_REPORT_EVENTS,
        PlaybackReportEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setPlaybackReportsChanged(changed)
            .build());
  }

  private void receive(PlaybackReportEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case PLAYBACK_REPORTS_CHANGED ->
          playbackReports.onPlaybackReportsChangeCommitted(
              changeCommitted(event.getPlaybackReportsChanged()));
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }

  private static PlaybackReportsChangeCommittedEvent changeCommitted(
      PlaybackReportsChanged changed) {
    return new PlaybackReportsChangeCommittedEvent(
        changed.getPlaybackReportIdsList().stream().map(UUID::fromString).toList());
  }
}
