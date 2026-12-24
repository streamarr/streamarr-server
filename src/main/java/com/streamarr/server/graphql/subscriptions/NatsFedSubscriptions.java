package com.streamarr.server.graphql.subscriptions;

import com.streamarr.server.graphql.dto.WatchStateChange;
import com.streamarr.server.services.auth.events.ProfileShareChangedEvent;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import java.util.UUID;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Ends the operations of each subscription field that receives other server instances' changes
 * through NATS when this server instance reconnects to NATS, because it may have missed changes.
 */
@Component
@ConditionalOnNats
class NatsFedSubscriptions {

  NatsFedSubscriptions(
      @NonNull NatsMessaging nats,
      @NonNull LibraryBroadcasters libraries,
      @NonNull LibraryContentsBroadcasters libraryContents,
      @NonNull KeyedSubscriptionBroadcaster<UUID, WatchStateChange> watchStateChangeBroadcaster,
      @NonNull
          KeyedSubscriptionBroadcaster<
                  FinishedSubtitleExtractions.Audience, FinishedSubtitleExtractions.Notice>
              playbackSubtitleExtractionFinishedBroadcaster,
      @NonNull ActiveStreamBroadcaster activeStreams,
      @NonNull
          KeyedSubscriptionBroadcaster<
                  PlaybackSessionChanges.Audience, PlaybackSessionChanges.Notice>
              playbackSessionChangedBroadcaster,
      @NonNull SubscriptionBroadcaster<ProfileShareChangedEvent> profileShareChangeBroadcaster) {
    nats.whenReconnected(() -> {
      libraries.getStatusChanges().endForMissedChanges();
      libraries.getAdditions().endForMissedChanges();
      libraries.getRemovedLibraries().endForMissedChanges();
      libraryContents.getAdditions().endForMissedChanges();
      libraryContents.getUpdates().endForMissedChanges();
      libraryContents.getRemovals().endForMissedChanges();
      libraryContents.getRecentlyAddedMediaChanges().endForMissedChanges();
      libraryContents.getItemCountChanges().endForMissedChanges();
      watchStateChangeBroadcaster.endForMissedChanges();
      playbackSubtitleExtractionFinishedBroadcaster.endForMissedChanges();
      activeStreams.getChanges().endForMissedChanges();
      playbackSessionChangedBroadcaster.endForMissedChanges();
      profileShareChangeBroadcaster.endForMissedChanges();
    });
  }
}
