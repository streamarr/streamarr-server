package com.streamarr.server.graphql.subscriptions;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.library.LibraryItemChangeListener;
import com.streamarr.server.services.nats.ConditionalOnNats;
import com.streamarr.server.services.nats.NatsMessaging;
import com.streamarr.server.services.nats.NatsSubject;
import com.streamarr.server.services.nats.ServerInstance;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Publishes this server instance's committed watch-state changes to the other instances through
 * NATS, with a Passport that names the Account and Profile, and hands the changes that they publish
 * to this instance's watch-state and library-item listeners.
 */
@Component
@ConditionalOnNats
public class ProfileEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final WatchStateEventListener watchStates;
  private final LibraryItemChangeListener libraryItemChanges;

  @Builder
  ProfileEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull WatchStateEventListener watchStates,
      @NonNull LibraryItemChangeListener libraryItemChanges) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.watchStates = watchStates;
    this.libraryItemChanges = libraryItemChanges;
    nats.subscribe(NatsSubject.PROFILE_EVENTS, this::receive);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onWatchStateChanged(WatchStateChangedEvent event) {
    var passport =
        Passport.newBuilder()
            .setAccountId(event.accountId().toString())
            .setProfileId(event.profileId().toString());
    var changed =
        WatchStateChanged.newBuilder()
            .setPassport(passport)
            .addAllItemIds(event.itemIds().stream().map(UUID::toString).toList());
    nats.publish(
        NatsSubject.PROFILE_EVENTS,
        ProfileEvent.newBuilder()
            .setServerInstanceId(serverInstance.id().toString())
            .setWatchStateChanged(changed)
            .build());
  }

  private void receive(ProfileEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case WATCH_STATE_CHANGED -> receiveWatchStateChange(event.getWatchStateChanged());
      case EVENT_NOT_SET -> {
        // An event that a later version of the contract added.
      }
    }
  }

  private void receiveWatchStateChange(WatchStateChanged changed) {
    var passport = changed.getPassport();
    var event =
        WatchStateChangedEvent.builder()
            .accountId(UUID.fromString(passport.getAccountId()))
            .profileId(UUID.fromString(passport.getProfileId()))
            .itemIds(
                changed.getItemIdsList().stream().map(UUID::fromString).collect(Collectors.toSet()))
            .build();
    watchStates.onWatchStateChanged(event);
    libraryItemChanges.onWatchStateChanged(event);
  }
}
