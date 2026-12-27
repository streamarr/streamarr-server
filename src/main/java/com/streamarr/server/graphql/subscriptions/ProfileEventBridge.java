package com.streamarr.server.graphql.subscriptions;

import com.streamarr.identity.v1.Passport;
import com.streamarr.profile.v1.ManagerInvitationChanged;
import com.streamarr.profile.v1.ManagerInvitationReaders;
import com.streamarr.profile.v1.ProfileEvent;
import com.streamarr.profile.v1.ProfileManagerChanged;
import com.streamarr.profile.v1.ProfileShareChanged;
import com.streamarr.profile.v1.ShareChangeKind;
import com.streamarr.profile.v1.ShareLiveness;
import com.streamarr.profile.v1.ShareStatus;
import com.streamarr.profile.v1.WatchStateChanged;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.WaitingInvitationChange;
import com.streamarr.server.domain.auth.WaitingInvitationChange.Readers;
import com.streamarr.server.services.events.auth.ProfileManagerChangedEvent;
import com.streamarr.server.services.events.auth.ProfileManagerInvitationChangedEvent;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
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
 * Publishes this server instance's committed changes of watch state and of a Profile's shares,
 * managers and manager invitations to the other instances through NATS, and hands the changes that
 * they publish to this instance's listeners. A change that names an Account carries a Passport.
 */
@Component
@ConditionalOnNats
public class ProfileEventBridge {

  private final NatsMessaging nats;
  private final ServerInstance serverInstance;
  private final WatchStateEventListener watchStates;
  private final LibraryItemChangeListener libraryItemChanges;
  private final ProfileShareEventListener shareChanges;
  private final ProfileManagersEventListener managerChanges;

  @Builder
  ProfileEventBridge(
      @NonNull NatsMessaging nats,
      @NonNull ServerInstance serverInstance,
      @NonNull WatchStateEventListener watchStates,
      @NonNull LibraryItemChangeListener libraryItemChanges,
      @NonNull ProfileShareEventListener shareChanges,
      @NonNull ProfileManagersEventListener managerChanges) {
    this.nats = nats;
    this.serverInstance = serverInstance;
    this.watchStates = watchStates;
    this.libraryItemChanges = libraryItemChanges;
    this.shareChanges = shareChanges;
    this.managerChanges = managerChanges;
    nats.subscribe(NatsSubject.PROFILE_EVENTS, this::receive);
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onWatchStateChanged(WatchStateChangedEvent event) {
    var changed =
        WatchStateChanged.newBuilder()
            .setPassport(passport(event.accountId(), event.profileId()))
            .addAllItemIds(event.itemIds().stream().map(UUID::toString).toList());
    publish(ProfileEvent.newBuilder().setWatchStateChanged(changed));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onProfileShareChanged(ProfileShareChangedEvent event) {
    publish(ProfileEvent.newBuilder().setProfileShareChanged(shareChanged(event)));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onProfileManagerChanged(ProfileManagerChangedEvent event) {
    var changed =
        ProfileManagerChanged.newBuilder()
            .setPassport(passport(event.accountId(), event.profileId()));
    publish(ProfileEvent.newBuilder().setProfileManagerChanged(changed));
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onManagerInvitationChanged(ProfileManagerInvitationChangedEvent event) {
    WaitingInvitationChange.of(event.invitation(), event.action())
        .map(ProfileEventBridge::invitationChanged)
        .ifPresent(
            changed -> publish(ProfileEvent.newBuilder().setManagerInvitationChanged(changed)));
  }

  private static Passport.Builder passport(UUID accountId, UUID profileId) {
    return Passport.newBuilder()
        .setAccountId(accountId.toString())
        .setProfileId(profileId.toString());
  }

  private void publish(ProfileEvent.Builder event) {
    event.setServerInstanceId(serverInstance.id().toString());
    nats.publish(NatsSubject.PROFILE_EVENTS, event.build());
  }

  private void receive(ProfileEvent event) {
    if (serverInstance.isSelf(event.getServerInstanceId())) {
      return;
    }

    switch (event.getEventCase()) {
      case WATCH_STATE_CHANGED -> receiveWatchStateChange(event.getWatchStateChanged());
      case PROFILE_SHARE_CHANGED ->
          shareChanges.onProfileShareChanged(shareChanged(event.getProfileShareChanged()));
      case PROFILE_MANAGER_CHANGED ->
          managerChanges.onProfileManagerChanged(managerChanged(event.getProfileManagerChanged()));
      case MANAGER_INVITATION_CHANGED ->
          managerChanges.broadcastInvitationChange(
              invitationChanged(event.getManagerInvitationChanged()));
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

  private static ProfileShareChanged shareChanged(ProfileShareChangedEvent event) {
    var share = event.share();
    return ProfileShareChanged.newBuilder()
        .setShareId(share.shareId().toString())
        .setProfileId(share.profileId().toString())
        .setHouseholdId(share.householdId().toString())
        .setStatus(status(share.status()))
        .setLivenessBefore(
            event.liveBefore()
                ? ShareLiveness.SHARE_LIVENESS_LIVE
                : ShareLiveness.SHARE_LIVENESS_OVER)
        .setKind(
            event.removal()
                ? ShareChangeKind.SHARE_CHANGE_KIND_REMOVED
                : ShareChangeKind.SHARE_CHANGE_KIND_STORED)
        .build();
  }

  private static ProfileShareChangedEvent shareChanged(ProfileShareChanged changed) {
    var share =
        ChangedShare.builder()
            .shareId(UUID.fromString(changed.getShareId()))
            .profileId(UUID.fromString(changed.getProfileId()))
            .householdId(UUID.fromString(changed.getHouseholdId()))
            .status(status(changed.getStatus()))
            .build();
    return new ProfileShareChangedEvent(
        share, wasLive(changed.getLivenessBefore()), isRemoval(changed.getKind()));
  }

  private static ProfileManagerChangedEvent managerChanged(ProfileManagerChanged changed) {
    var passport = changed.getPassport();
    return new ProfileManagerChangedEvent(
        UUID.fromString(passport.getProfileId()), UUID.fromString(passport.getAccountId()));
  }

  private static ManagerInvitationChanged invitationChanged(WaitingInvitationChange change) {
    return ManagerInvitationChanged.newBuilder()
        .setProfileId(change.profileId().toString())
        .setInvitationId(change.invitationId().toString())
        .setReaders(readers(change.readers()))
        .build();
  }

  private static WaitingInvitationChange invitationChanged(ManagerInvitationChanged changed) {
    return new WaitingInvitationChange(
        UUID.fromString(changed.getProfileId()),
        UUID.fromString(changed.getInvitationId()),
        readers(changed.getReaders()));
  }

  private static ManagerInvitationReaders readers(Readers readers) {
    return switch (readers) {
      case MANAGERS_AND_SERVER_ADMINS ->
          ManagerInvitationReaders.MANAGER_INVITATION_READERS_MANAGERS_AND_SERVER_ADMINS;
      case SERVER_ADMINS -> ManagerInvitationReaders.MANAGER_INVITATION_READERS_SERVER_ADMINS;
    };
  }

  private static Readers readers(ManagerInvitationReaders readers) {
    return switch (readers) {
      case MANAGER_INVITATION_READERS_MANAGERS_AND_SERVER_ADMINS ->
          Readers.MANAGERS_AND_SERVER_ADMINS;
      case MANAGER_INVITATION_READERS_SERVER_ADMINS -> Readers.SERVER_ADMINS;
      case MANAGER_INVITATION_READERS_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalArgumentException(
              "A manager invitation change names no known readers: " + readers);
    };
  }

  private static ShareStatus status(ProfileShareStatus status) {
    return switch (status) {
      case PENDING -> ShareStatus.SHARE_STATUS_PENDING;
      case ACTIVE -> ShareStatus.SHARE_STATUS_ACTIVE;
      case DECLINED -> ShareStatus.SHARE_STATUS_DECLINED;
      case CANCELED -> ShareStatus.SHARE_STATUS_CANCELED;
      case EXPIRED -> ShareStatus.SHARE_STATUS_EXPIRED;
      case INVALIDATED -> ShareStatus.SHARE_STATUS_INVALIDATED;
      case ENDED -> ShareStatus.SHARE_STATUS_ENDED;
    };
  }

  // The client reports a failure to receive a message to its error listener, which logs it.
  private static ProfileShareStatus status(ShareStatus status) {
    return switch (status) {
      case SHARE_STATUS_PENDING -> ProfileShareStatus.PENDING;
      case SHARE_STATUS_ACTIVE -> ProfileShareStatus.ACTIVE;
      case SHARE_STATUS_DECLINED -> ProfileShareStatus.DECLINED;
      case SHARE_STATUS_CANCELED -> ProfileShareStatus.CANCELED;
      case SHARE_STATUS_EXPIRED -> ProfileShareStatus.EXPIRED;
      case SHARE_STATUS_INVALIDATED -> ProfileShareStatus.INVALIDATED;
      case SHARE_STATUS_ENDED -> ProfileShareStatus.ENDED;
      case SHARE_STATUS_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalArgumentException("A share change names no known status: " + status);
    };
  }

  private static boolean wasLive(ShareLiveness liveness) {
    return switch (liveness) {
      case SHARE_LIVENESS_LIVE -> true;
      case SHARE_LIVENESS_OVER -> false;
      case SHARE_LIVENESS_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalArgumentException("A share change names no known liveness: " + liveness);
    };
  }

  private static boolean isRemoval(ShareChangeKind kind) {
    return switch (kind) {
      case SHARE_CHANGE_KIND_REMOVED -> true;
      case SHARE_CHANGE_KIND_STORED -> false;
      case SHARE_CHANGE_KIND_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalArgumentException("A share change names no known kind: " + kind);
    };
  }
}
