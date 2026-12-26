package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Profile Share Lifecycle Tests")
class ProfileShareLifecycleTest {

  private static final Instant NOW = Instant.parse("2026-08-21T12:00:00Z");
  private static final String REASON = "requester lost authority";
  private static final UUID ACTOR = UUID.randomUUID();

  private final FakeProfileHouseholdShareRepository shares =
      new FakeProfileHouseholdShareRepository();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ProfileShareLifecycle lifecycle = new ProfileShareLifecycle(shares, events);

  @Test
  @DisplayName("Should announce the new share when a share is created")
  void shouldAnnounceTheNewShareWhenAShareIsCreated() {
    var created = lifecycle.create(pending(UUID.randomUUID()).build(), NOW);

    assertThat(announced()).containsExactly(ChangedShare.of(created));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("singleShareWrites")
  @DisplayName("Should announce the share when one write changes it")
  void shouldAnnounceTheShareWhenOneWriteChangesIt(
      String write,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    var share = shares.save(pending(UUID.randomUUID()).status(before).build());

    change.accept(lifecycle, share);

    assertThat(announced()).containsExactly(ChangedShare.of(share));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("singleShareWrites")
  @DisplayName("Should announce the change of a live share when one write changes it")
  void shouldAnnounceTheChangeOfALiveShareWhenOneWriteChangesIt(
      String write,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    var share = shares.save(pending(UUID.randomUUID()).status(before).build());

    change.accept(lifecycle, share);

    // The share was pending or active until this change, so its Household hears this one.
    assertThat(liveness()).containsExactly(Map.entry(ChangedShare.of(share), true));
  }

  @Test
  @DisplayName(
      "Should announce the change of a live share when a share is created or a share request"
          + " expires")
  void shouldAnnounceTheChangeOfALiveShareWhenAShareIsCreatedOrAShareRequestExpires() {
    var created = lifecycle.create(pending(UUID.randomUUID()).build(), NOW);
    var lapsed = shares.save(pending(UUID.randomUUID()).expiresAt(NOW.minusSeconds(1)).build());

    lifecycle.expirePendingShareRequests(NOW);

    assertThat(liveness())
        .containsOnly(
            Map.entry(ChangedShare.of(created), true), Map.entry(ChangedShare.of(lapsed), true));
  }

  @Test
  @DisplayName(
      "Should announce only the pending and active shares as live when the Profile is about to be"
          + " deleted")
  void shouldAnnounceOnlyPendingAndActiveSharesAsLiveWhenTheProfileIsAboutToBeDeleted() {
    var profileId = UUID.randomUUID();
    var expected = new HashMap<ChangedShare, Boolean>();
    for (var status : ProfileShareStatus.values()) {
      var share =
          shares.save(pending(UUID.randomUUID()).profileId(profileId).status(status).build());
      expected.put(ChangedShare.of(share), status.isLive());
    }

    // A share request past its expiry that the sweep has not reached is announced as the change
    // that ends it, the expiry the sweep would have stored.
    var lapsed =
        shares.save(
            pending(UUID.randomUUID()).profileId(profileId).expiresAt(NOW.minusSeconds(1)).build());
    expected.put(expiredAs(lapsed), true);

    lifecycle.announceDeletionWithProfile(profileId, NOW);

    assertThat(liveness()).containsExactlyInAnyOrderEntriesOf(expected);
  }

  @Test
  @DisplayName(
      "Should announce only the pending and active shares as live when the Household is about to"
          + " be deleted or a Profile moves")
  void
      shouldAnnounceOnlyPendingAndActiveSharesAsLiveWhenHouseholdIsAboutToBeDeletedOrProfileMoves() {
    var shareRequest = shares.save(pending(UUID.randomUUID()).build());
    var declined =
        shares.save(
            pending(UUID.randomUUID())
                .householdId(shareRequest.getHouseholdId())
                .status(ProfileShareStatus.DECLINED)
                .build());
    var lapsed =
        shares.save(
            pending(UUID.randomUUID())
                .householdId(shareRequest.getHouseholdId())
                .expiresAt(NOW.minusSeconds(1))
                .build());
    var left = shares.save(pending(UUID.randomUUID()).status(ProfileShareStatus.ACTIVE).build());
    var ended =
        shares.save(
            pending(UUID.randomUUID())
                .profileId(left.getProfileId())
                .status(ProfileShareStatus.ENDED)
                .build());

    lifecycle.announceDeletionWithHousehold(shareRequest.getHouseholdId(), NOW);
    lifecycle.announceMove(left.getProfileId(), left.getHouseholdId(), ended.getHouseholdId());

    assertThat(liveness())
        .containsOnly(
            Map.entry(ChangedShare.of(shareRequest), true),
            Map.entry(ChangedShare.of(declined), false),
            Map.entry(expiredAs(lapsed), true),
            Map.entry(ChangedShare.of(left), true),
            Map.entry(ChangedShare.of(ended), false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("timedWrites")
  @DisplayName(
      "Should announce the write's instant, the requester and the expiry when a share changes")
  void shouldAnnounceTheWritesInstantTheRequesterAndTheExpiryWhenAShareChanges(
      String write,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    var requester = UUID.randomUUID();
    var share = shares.save(pending(requester).status(before).build());

    change.accept(lifecycle, share);

    assertThat(events.getEventsOfType(ProfileShareChangedEvent.class))
        .singleElement()
        .satisfies(announced -> {
          assertThat(announced.changedAt()).contains(NOW);
          assertThat(announced.share().requestedByAccountId()).contains(requester);
          assertThat(announced.share().expiresAt()).contains(share.getExpiresAt());
        });
  }

  // Every write that took an instant, a share request included: a new one sent like the arranged
  // one.
  static Stream<Arguments> timedWrites() {
    return Stream.concat(
        singleShareWrites(),
        Stream.of(
            write(
                "share request",
                ProfileShareStatus.PENDING,
                (lifecycle, share) -> {
                  var shareRequest =
                      pending(share.getRequestedByAccountId()).expiresAt(share.getExpiresAt());
                  lifecycle.create(shareRequest.build(), NOW);
                })));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("singleShareWrites")
  @DisplayName("Should announce nothing when a write finds no share to change")
  void shouldAnnounceNothingWhenAWriteFindsNoShareToChange(
      String write,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    var share = shares.save(pending(UUID.randomUUID()).status(ProfileShareStatus.ENDED).build());

    change.accept(lifecycle, share);

    assertThat(announced()).isEmpty();
  }

  static Stream<Arguments> singleShareWrites() {
    return Stream.of(
        write(
            "accept",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryAcceptPending(share.getId(), ACTOR, NOW)),
        write(
            "decline",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryDeclinePending(share.getId(), ACTOR, NOW)),
        write(
            "cancel",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryCancelPending(share.getId(), NOW)),
        write(
            "invalidate",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryInvalidatePending(share.getId(), REASON, NOW)),
        write(
            "end",
            ProfileShareStatus.ACTIVE,
            (lifecycle, share) ->
                lifecycle.tryEndActive(share.getId(), new ShareAction.EndedBySide(ACTOR), NOW)),
        write(
            "supersede",
            ProfileShareStatus.PENDING,
            (lifecycle, share) ->
                lifecycle.supersedePending(share.getProfileId(), share.getHouseholdId(), NOW)),
        write(
            "invalidate the Profile's share requests",
            ProfileShareStatus.PENDING,
            (lifecycle, share) ->
                lifecycle.invalidatePendingByProfileId(share.getProfileId(), REASON, NOW)),
        write(
            "invalidate the share requests to the Household",
            ProfileShareStatus.PENDING,
            (lifecycle, share) ->
                lifecycle.invalidatePendingByHouseholdId(share.getHouseholdId(), REASON, NOW)),
        write(
            "invalidate the leaving manager's share requests",
            ProfileShareStatus.PENDING,
            (lifecycle, share) ->
                lifecycle.invalidatePendingByProfileIdAndRequesterAccountId(
                    share.getProfileId(), share.getRequestedByAccountId(), REASON, NOW)));
  }

  private static Arguments write(
      String write,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    return Arguments.of(write, before, change);
  }

  @Test
  @DisplayName(
      "Should announce every share request the Account sent when its share requests are withdrawn")
  void shouldAnnounceEveryShareRequestTheAccountSentWhenItsShareRequestsAreWithdrawn() {
    var requester = UUID.randomUUID();
    var first = shares.save(pending(requester).build());
    var second = shares.save(pending(requester).build());
    shares.save(pending(UUID.randomUUID()).build());

    var withdrawn = lifecycle.invalidatePendingRequestedBy(requester, REASON, NOW);

    assertThat(withdrawn).isEqualTo(2);
    assertThat(announced())
        .containsExactlyInAnyOrder(ChangedShare.of(first), ChangedShare.of(second));
  }

  @Test
  @DisplayName(
      "Should announce the expired share request and the membership share when a Profile is linked"
          + " home")
  void shouldAnnounceTheExpiredShareRequestAndTheMembershipShareWhenAProfileIsLinkedHome() {
    var lapsed = shares.save(pending(UUID.randomUUID()).expiresAt(NOW.minusSeconds(1)).build());

    lifecycle.ensureActiveMembershipShare(lapsed.getProfileId(), lapsed.getHouseholdId(), NOW);

    var membership =
        shares
            .findByProfileIdAndHouseholdIdAndStatus(
                lapsed.getProfileId(), lapsed.getHouseholdId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();
    assertThat(announced())
        .containsExactlyInAnyOrder(ChangedShare.of(lapsed), ChangedShare.of(membership));
  }

  @Test
  @DisplayName("Should announce the share when it stops being required by Account membership")
  void shouldAnnounceTheShareWhenItStopsBeingRequiredByAccountMembership() {
    var membership = shares.share(UUID.randomUUID(), UUID.randomUUID(), true);

    lifecycle.convertMembershipShareToVisitingProfileShare(
        membership.getProfileId(), membership.getHouseholdId());

    assertThat(announced()).containsExactly(ChangedShare.of(membership));
  }

  @Test
  @DisplayName("Should announce every share request whose time ran out when they are expired")
  void shouldAnnounceEveryShareRequestWhoseTimeRanOutWhenTheyAreExpired() {
    var lapsed = shares.save(pending(UUID.randomUUID()).expiresAt(NOW.minusSeconds(1)).build());
    var live = shares.save(pending(UUID.randomUUID()).build());

    var expired = lifecycle.expirePendingShareRequests(NOW);

    assertThat(expired).isEqualTo(1);
    assertThat(announced()).containsExactly(ChangedShare.of(lapsed));
    assertThat(shares.findById(live.getId()))
        .hasValueSatisfying(
            share -> assertThat(share.getStatus()).isEqualTo(ProfileShareStatus.PENDING));
  }

  @Test
  @DisplayName("Should announce every share of the Profile when the Profile is about to be deleted")
  void shouldAnnounceEveryShareOfTheProfileWhenTheProfileIsAboutToBeDeleted() {
    var shareRequest = shares.save(pending(UUID.randomUUID()).build());
    var ended =
        shares.save(
            pending(UUID.randomUUID())
                .profileId(shareRequest.getProfileId())
                .status(ProfileShareStatus.ENDED)
                .build());
    shares.save(pending(UUID.randomUUID()).build());

    lifecycle.announceDeletionWithProfile(shareRequest.getProfileId(), NOW);

    assertThat(announced())
        .containsExactlyInAnyOrder(ChangedShare.of(shareRequest), ChangedShare.of(ended));
  }

  @Test
  @DisplayName(
      "Should announce every share into the Household when the Household is about to be deleted")
  void shouldAnnounceEveryShareIntoTheHouseholdWhenTheHouseholdIsAboutToBeDeleted() {
    var shareRequest = shares.save(pending(UUID.randomUUID()).build());
    var declined =
        shares.save(
            pending(UUID.randomUUID())
                .householdId(shareRequest.getHouseholdId())
                .status(ProfileShareStatus.DECLINED)
                .build());
    shares.save(pending(UUID.randomUUID()).build());

    lifecycle.announceDeletionWithHousehold(shareRequest.getHouseholdId(), NOW);

    assertThat(announced())
        .containsExactlyInAnyOrder(ChangedShare.of(shareRequest), ChangedShare.of(declined));
  }

  @Test
  @DisplayName(
      "Should announce the Profile's shares into both Households when the Profile moves between"
          + " them")
  void shouldAnnounceTheProfilesSharesIntoBothHouseholdsWhenTheProfileMovesBetweenThem() {
    var left = shares.save(pending(UUID.randomUUID()).status(ProfileShareStatus.ACTIVE).build());
    var profileId = left.getProfileId();
    var joined =
        shares.save(
            pending(UUID.randomUUID())
                .profileId(profileId)
                .status(ProfileShareStatus.DECLINED)
                .build());
    shares.save(pending(UUID.randomUUID()).profileId(profileId).build());
    shares.save(pending(UUID.randomUUID()).householdId(joined.getHouseholdId()).build());

    lifecycle.announceMove(profileId, left.getHouseholdId(), joined.getHouseholdId());

    assertThat(announced())
        .containsExactlyInAnyOrder(ChangedShare.of(left), ChangedShare.of(joined));
  }

  @Test
  @DisplayName("Should announce a share request when a pending share is created")
  void shouldAnnounceAShareRequestWhenAPendingShareIsCreated() {
    lifecycle.create(pending(UUID.randomUUID()).build(), NOW);

    assertThat(actions()).containsExactly(new ShareAction.Requested());
  }

  @Test
  @DisplayName("Should announce no action to tell when an active share is created")
  void shouldAnnounceNoActionToTellWhenAnActiveShareIsCreated() {
    lifecycle.create(pending(UUID.randomUUID()).status(ProfileShareStatus.ACTIVE).build(), NOW);

    assertThat(actions()).containsExactly(new ShareAction.Other());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("answers")
  @DisplayName(
      "Should announce the Account that answered when a share request is accepted or declined")
  void shouldAnnounceTheAccountThatAnsweredWhenAShareRequestIsAcceptedOrDeclined(
      String answer,
      ProfileShareStatus before,
      BiConsumer<ProfileShareLifecycle, ProfileHouseholdShare> change) {
    var share = shares.save(pending(UUID.randomUUID()).status(before).build());

    change.accept(lifecycle, share);

    assertThat(actions()).containsExactly(new ShareAction.Answered(ACTOR));
  }

  static Stream<Arguments> answers() {
    return Stream.of(
        write(
            "accept",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryAcceptPending(share.getId(), ACTOR, NOW)),
        write(
            "decline",
            ProfileShareStatus.PENDING,
            (lifecycle, share) -> lifecycle.tryDeclinePending(share.getId(), ACTOR, NOW)));
  }

  @ParameterizedTest
  @MethodSource("endings")
  @DisplayName("Should announce how the share ended when an active share ends")
  void shouldAnnounceHowTheShareEndedWhenAnActiveShareEnds(ShareAction.Ending ending) {
    var share = shares.save(pending(UUID.randomUUID()).status(ProfileShareStatus.ACTIVE).build());

    lifecycle.tryEndActive(share.getId(), ending, NOW);

    assertThat(actions()).containsExactly(ending);
  }

  static Stream<ShareAction.Ending> endings() {
    return Stream.of(
        new ShareAction.EndedBySide(ACTOR),
        new ShareAction.EndedByServer(ACTOR),
        new ShareAction.EndedByConnectingProfile(),
        new ShareAction.EndedWithHousehold());
  }

  @Test
  @DisplayName(
      "Should announce that the share request stopped waiting when a share request is canceled,"
          + " withdrawn or expires")
  void
      shouldAnnounceThatTheShareRequestStoppedWaitingWhenAShareRequestIsCanceledWithdrawnOrExpires() {
    var requester = UUID.randomUUID();
    var canceled = shares.save(pending(UUID.randomUUID()).build());
    var invalidated = shares.save(pending(UUID.randomUUID()).build());
    var replaced = shares.save(pending(UUID.randomUUID()).build());
    var ofTheProfile = shares.save(pending(UUID.randomUUID()).build());
    var ofTheLeavingManager = shares.save(pending(UUID.randomUUID()).build());
    var intoTheHousehold = shares.save(pending(UUID.randomUUID()).build());
    shares.save(pending(requester).build());
    shares.save(pending(UUID.randomUUID()).expiresAt(NOW.minusSeconds(1)).build());

    lifecycle.tryCancelPending(canceled.getId(), NOW);
    lifecycle.tryInvalidatePending(invalidated.getId(), REASON, NOW);
    lifecycle.supersedePending(replaced.getProfileId(), replaced.getHouseholdId(), NOW);
    lifecycle.invalidatePendingByProfileId(ofTheProfile.getProfileId(), REASON, NOW);
    lifecycle.invalidatePendingByHouseholdId(intoTheHousehold.getHouseholdId(), REASON, NOW);
    lifecycle.invalidatePendingByProfileIdAndRequesterAccountId(
        ofTheLeavingManager.getProfileId(),
        ofTheLeavingManager.getRequestedByAccountId(),
        REASON,
        NOW);
    lifecycle.invalidatePendingRequestedBy(requester, REASON, NOW);
    lifecycle.expirePendingShareRequests(NOW);

    assertThat(actions()).hasSize(8).containsOnly(new ShareAction.StoppedWaiting());
  }

  @Test
  @DisplayName(
      "Should announce once that the share request stopped waiting when a Profile is linked home"
          + " while its share request to that Household waits")
  void
      shouldAnnounceOnceThatTheShareRequestStoppedWaitingWhenAProfileIsLinkedHomeWhileItsShareRequestWaits() {
    var waiting = shares.save(pending(UUID.randomUUID()).build());

    lifecycle.ensureActiveMembershipShare(waiting.getProfileId(), waiting.getHouseholdId(), NOW);

    assertThat(actionsByShare())
        .containsExactly(
            Map.entry(ChangedShare.of(waiting), List.of(new ShareAction.StoppedWaiting())));
    assertThat(shares.findById(waiting.getId()))
        .hasValueSatisfying(
            share -> assertThat(share.getStatus()).isEqualTo(ProfileShareStatus.ACTIVE));
  }

  @Test
  @DisplayName(
      "Should announce that the expired share request stopped waiting and no action to tell for the"
          + " membership share when a Profile is linked home")
  void
      shouldAnnounceThatTheExpiredShareRequestStoppedWaitingAndNoActionToTellForTheMembershipShareWhenAProfileIsLinkedHome() {
    var lapsed = shares.save(pending(UUID.randomUUID()).expiresAt(NOW.minusSeconds(1)).build());

    lifecycle.ensureActiveMembershipShare(lapsed.getProfileId(), lapsed.getHouseholdId(), NOW);

    var membership =
        shares
            .findByProfileIdAndHouseholdIdAndStatus(
                lapsed.getProfileId(), lapsed.getHouseholdId(), ProfileShareStatus.ACTIVE)
            .orElseThrow();
    assertThat(actionsByShare())
        .containsOnly(
            Map.entry(ChangedShare.of(lapsed), List.of(new ShareAction.StoppedWaiting())),
            Map.entry(ChangedShare.of(membership), List.of(new ShareAction.Other())));
  }

  private Map<ChangedShare, List<ShareAction>> actionsByShare() {
    return events.getEventsOfType(ProfileShareChangedEvent.class).stream()
        .collect(
            Collectors.groupingBy(
                ProfileShareChangedEvent::share,
                Collectors.mapping(ProfileShareChangedEvent::action, Collectors.toList())));
  }

  private List<ShareAction> actions() {
    return events.getEventsOfType(ProfileShareChangedEvent.class).stream()
        .map(ProfileShareChangedEvent::action)
        .toList();
  }

  private Map<ChangedShare, Boolean> liveness() {
    return events.getEventsOfType(ProfileShareChangedEvent.class).stream()
        .collect(
            Collectors.toMap(
                ProfileShareChangedEvent::share, ProfileShareChangedEvent::liveBefore));
  }

  private List<ChangedShare> announced() {
    return events.getEventsOfType(ProfileShareChangedEvent.class).stream()
        .map(ProfileShareChangedEvent::share)
        .toList();
  }

  private static ChangedShare expiredAs(ProfileHouseholdShare lapsed) {
    return ChangedShare.of(lapsed).toBuilder().status(ProfileShareStatus.EXPIRED).build();
  }

  private static ProfileHouseholdShare.ProfileHouseholdShareBuilder<?, ?> pending(UUID requester) {
    return ProfileHouseholdShare.builder()
        .profileId(UUID.randomUUID())
        .householdId(UUID.randomUUID())
        .status(ProfileShareStatus.PENDING)
        .requestedByAccountId(requester)
        .expiresAt(NOW.plusSeconds(3600));
  }
}
