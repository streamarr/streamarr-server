package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.AccountAuthorityFacts;
import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.domain.notification.DismissalSelector;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.RequestAnswer;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileManagerRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.events.notification.DismissNotificationsEvent;
import com.streamarr.server.services.events.notification.ProfileShareAnswer;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareEndedBy;
import com.streamarr.server.services.events.notification.ProfileShareEndedSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareReader;
import com.streamarr.server.services.events.notification.ProfileShareRequestedSnapshot;
import com.streamarr.server.services.events.notification.ResolveRequestsEvent;
import com.streamarr.server.services.events.notification.SharingNotificationKinds;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Tells the sides of a share what happened to it, and resolves or dismisses what was said about it
 * (ADR 0063 §The sharing kinds, §Dismissal), inside the write's transaction. It holds the rows that
 * name the recipients until the write commits, and never tells the Account that acted.
 */
@Component
@RequiredArgsConstructor
class SharingNotifications {

  private final UserAccountRepository userAccountRepository;
  private final ProfileManagerRepository profileManagerRepository;
  private final ProfileRepository profileRepository;
  private final HouseholdRepository householdRepository;
  private final ApplicationEventPublisher events;

  @EventListener
  public void onProfileShareChanged(ProfileShareChangedEvent change) {
    if (change.removal()) {
      dismissEverythingAbout(change.share());
      return;
    }

    switch (change.action()) {
      case ShareAction.Requested() -> tellShareRequest(change);
      case ShareAction.Answered(var answeredBy) -> answer(change, answeredBy);
      case ShareAction.StoppedWaiting _ -> resolveRequests(change);
      case ShareAction.EndedBySide(var endedBy) ->
          tellEnd(change, endedBy, sideThatEnded(change.share(), endedBy));
      case ShareAction.EndedByServer(var endedBy) ->
          tellEnd(change, endedBy, ProfileShareEndedBy.SERVER);
      // The Account that the Profile is connected to is not stored yet, so nobody is left out.
      case ShareAction.EndedByConnectingProfile _ ->
          tellEndTo(readersOnBothSides(change.share()), change, ProfileShareEndedBy.SERVER);
      case ShareAction.EndedWithHousehold _, ShareAction.Other _ -> {}
    }
  }

  // A share deleted with its Profile or its Household leaves nothing to link to, so every
  // recipient loses what it was told about it.
  private void dismissEverythingAbout(ChangedShare share) {
    events.publishEvent(
        new DismissNotificationsEvent(
            DismissalSelector.bySubject(Set.of(SubjectReference.profileShare(share.shareId())))
                .build()));
  }

  // The share records the Account that sent the share request. When accepting an Account invitation
  // sends one, that is the new Account, or the invitation's issuer when the Profile is restricted.
  private void tellShareRequest(ProfileShareChangedEvent change) {
    var share = change.share();
    var recipients = householdSide(share);
    share.requestedByAccountId().ifPresent(recipients::remove);
    events.publishEvent(
        tellAbout(change, recipients)
            .kind(SharingNotificationKinds.PROFILE_SHARE_REQUESTED)
            .snapshot(new ProfileShareRequestedSnapshot(profileNameOf(share), Optional.empty()))
            .subjectExpiresAt(share.expiresAt())
            .build());
  }

  // A share request that stopped waiting resolves every recipient's Notification request at once,
  // as the status the write left it in says, at the instant the write recorded.
  private void resolveRequests(ProfileShareChangedEvent change) {
    var share = change.share();
    Resolution.of(change)
        .map(resolved ->
            ResolveRequestsEvent.builder()
                .kind(SharingNotificationKinds.PROFILE_SHARE_REQUESTED)
                .subject(SubjectReference.profileShare(share.shareId()))
                .resolution(resolved.resolution())
                .answer(resolved.answer().<RequestAnswer>map(answer -> answer))
                .at(instantOf(change))
                .build())
        .ifPresent(events::publishEvent);
  }

  // An answer that finds the share request's time run out, or its requester no longer allowed to
  // send one, stores no answer, so nobody is told.
  private void answer(ProfileShareChangedEvent change, UUID answeredBy) {
    resolveRequests(change);
    Resolution.of(change)
        .flatMap(Resolution::answer)
        .ifPresent(answer -> tellAnswer(change, answer, answeredBy));
  }

  private void tellAnswer(
      ProfileShareChangedEvent change, ProfileShareAnswer answer, UUID answeredBy) {
    var told = readersOnTheProfilesSide(change.share());
    told.remove(answeredBy);
    var profileName = profileNameOf(change.share());
    var householdName = householdNameOf(change.share());
    accountsByReader(told)
        .forEach((reader, accountIds) ->
            events.publishEvent(
                tellAbout(change, accountIds)
                    .kind(SharingNotificationKinds.PROFILE_SHARE_ANSWERED)
                    .snapshot(
                        new ProfileShareAnsweredSnapshot(
                            profileName, householdName, reader, answer))
                    .build()));
  }

  // An Account that administers the Household ends the share for the Household's side, even when
  // it also manages the Profile.
  private ProfileShareEndedBy sideThatEnded(ChangedShare share, UUID endedBy) {
    return householdSide(share).contains(endedBy)
        ? ProfileShareEndedBy.HOUSEHOLD_SIDE
        : ProfileShareEndedBy.PROFILE_SIDE;
  }

  private void tellEnd(ProfileShareChangedEvent change, UUID endedBy, ProfileShareEndedBy side) {
    var told = toldOfEnd(change.share(), side);
    told.remove(endedBy);
    tellEndTo(told, change, side);
  }

  private void tellEndTo(
      Map<UUID, ProfileShareReader> told,
      ProfileShareChangedEvent change,
      ProfileShareEndedBy side) {
    var profileName = profileNameOf(change.share());
    var householdName = householdNameOf(change.share());
    accountsByReader(told)
        .forEach((reader, accountIds) ->
            events.publishEvent(
                tellAbout(change, accountIds)
                    .kind(SharingNotificationKinds.PROFILE_SHARE_ENDED)
                    .snapshot(
                        new ProfileShareEndedSnapshot(profileName, householdName, reader, side))
                    .build()));
  }

  /** The side that did not end the share, or both sides when the server ended it. */
  private Map<UUID, ProfileShareReader> toldOfEnd(ChangedShare share, ProfileShareEndedBy endedBy) {
    return switch (endedBy) {
      case HOUSEHOLD_SIDE -> readersOnTheProfilesSide(share);
      case PROFILE_SIDE -> readersOnTheHouseholdsSide(share);
      case SERVER -> readersOnBothSides(share);
    };
  }

  // An Account on both sides is one recipient, so it is told once, as the Profile's side is.
  private Map<UUID, ProfileShareReader> readersOnBothSides(ChangedShare share) {
    var both = readersOnTheHouseholdsSide(share);
    both.putAll(readersOnTheProfilesSide(share));
    return both;
  }

  private Map<UUID, ProfileShareReader> readersOnTheHouseholdsSide(ChangedShare share) {
    var side = new HashMap<UUID, ProfileShareReader>();
    householdSide(share).forEach(admin -> side.put(admin, ProfileShareReader.HOUSEHOLD_ADMIN));
    return side;
  }

  // A line names the Profile and the Household as its reader knows them, so each kind of reader
  // gets its own tell.
  private static Map<ProfileShareReader, Set<UUID>> accountsByReader(
      Map<UUID, ProfileShareReader> readers) {
    return readers.entrySet().stream()
        .collect(
            Collectors.groupingBy(
                Map.Entry::getValue,
                () -> new EnumMap<>(ProfileShareReader.class),
                Collectors.mapping(Map.Entry::getKey, Collectors.toSet())));
  }

  private TellNotificationEvent.TellNotificationEventBuilder tellAbout(
      ProfileShareChangedEvent change, Set<UUID> told) {
    return TellNotificationEvent.builder()
        .subject(SubjectReference.profileShare(change.share().shareId()))
        .recipients(accounts(told))
        .at(instantOf(change));
  }

  /** The target Household's HouseholdAdmins, held until the write commits. */
  private Set<UUID> householdSide(ChangedShare share) {
    return new HashSet<>(userAccountRepository.lockHouseholdAdminIds(share.householdId()));
  }

  /**
   * The Profile's ProfileManagers, direct and self-managing, and the requester while it may still
   * read the share, all held until the write commits. A requester that stopped managing the Profile
   * and is not a ServerAdmin is no longer on it.
   */
  private Map<UUID, ProfileShareReader> readersOnTheProfilesSide(ChangedShare share) {
    var side = new HashMap<UUID, ProfileShareReader>();
    profileManagerRepository
        .lockManagerIds(share.profileId())
        .forEach(manager -> side.put(manager, ProfileShareReader.PROFILE_MANAGER));
    userAccountRepository
        .lockSelfManagerId(share.profileId())
        .ifPresent(own -> side.put(own, ProfileShareReader.PROFILE_ACCOUNT));
    share
        .requestedByAccountId()
        .filter(this::isServerAdmin)
        .ifPresent(requester -> side.putIfAbsent(requester, ProfileShareReader.PROFILE_MANAGER));
    return side;
  }

  private boolean isServerAdmin(UUID accountId) {
    return userAccountRepository
        .lockAuthorityFacts(accountId)
        .map(AccountAuthorityFacts::serverAdmin)
        .orElse(false);
  }

  private String profileNameOf(ChangedShare share) {
    return profileRepository
        .findNameById(share.profileId())
        .orElseThrow(() ->
            new IllegalStateException(
                "The shared Profile %s does not exist".formatted(share.profileId())));
  }

  private String householdNameOf(ChangedShare share) {
    return householdRepository
        .findNameById(share.householdId())
        .orElseThrow(() ->
            new IllegalStateException(
                "The Household %s of a share does not exist".formatted(share.householdId())));
  }

  // A write that tells anyone took the instant it records on the share.
  private static Instant instantOf(ProfileShareChangedEvent change) {
    return change
        .changedAt()
        .orElseThrow(() ->
            new IllegalStateException(
                "Share change %s took no instant".formatted(change.share().shareId())));
  }

  private static Set<RecipientReference> accounts(Set<UUID> accountIds) {
    return accountIds.stream().map(RecipientReference::account).collect(Collectors.toSet());
  }

  /**
   * How a share request's Notification requests resolve from the write that stopped it waiting and
   * the status the write left it in.
   */
  private record Resolution(RequestResolution resolution, Optional<ProfileShareAnswer> answer) {

    static Optional<Resolution> of(ProfileShareChangedEvent change) {
      return switch (change.share().status()) {
        case ACTIVE -> activated(change.action());
        case DECLINED -> decided(ProfileShareAnswer.DECLINED);
        case CANCELED, INVALIDATED -> unanswered(RequestResolution.WITHDRAWN);
        case EXPIRED -> unanswered(RequestResolution.EXPIRED);
        case PENDING, ENDED -> Optional.empty();
      };
    }

    // Only an answer accepts a share request. When a link or a move turns a waiting share request
    // into the Profile's structural share, nobody answered it, so its Notification requests resolve
    // as WITHDRAWN (ADR 0024).
    private static Optional<Resolution> activated(ShareAction action) {
      if (action instanceof ShareAction.Answered) {
        return decided(ProfileShareAnswer.ACCEPTED);
      }

      return unanswered(RequestResolution.WITHDRAWN);
    }

    private static Optional<Resolution> decided(ProfileShareAnswer answer) {
      return Optional.of(new Resolution(RequestResolution.DECIDED, Optional.of(answer)));
    }

    private static Optional<Resolution> unanswered(RequestResolution resolution) {
      return Optional.of(new Resolution(resolution, Optional.empty()));
    }
  }
}
