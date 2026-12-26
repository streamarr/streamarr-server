package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ChangedShare;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.ShareAction;
import com.streamarr.server.domain.auth.ShareCode;
import com.streamarr.server.domain.auth.ShareStatusFilter;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.SecurityAuditEventRepository;
import com.streamarr.server.repositories.auth.ShareCodeRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.DeviceRegistrationLifecycle;
import com.streamarr.server.services.auth.InvitationLifetime;
import com.streamarr.server.services.auth.ProfileShareLifecycle;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfileSafetyRule;
import com.streamarr.server.services.events.auth.ProfileShareChangedEvent;
import com.streamarr.server.services.mutation.MutationRejection;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.pagination.Pager;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Profile sharing (ADR 0024 §Profile sharing): one concurrent request completes each status
 * transition, and commit-time constraint violations roll back as typed errors. Ending a Personal
 * Profile's share returns the visitor's sessions to their membership Household.
 */
@Service
@RequiredArgsConstructor
public class ProfileSharingService {

  private static final String UQ_LIVE_SHARE = "uq_profile_household_share_live";
  private static final String CHK_HOSTING_ADMIN = "chk_hosting_household_retains_eligible_admin";
  private static final String CHK_NAMES_UNIQUE = "chk_household_profile_names_unique";
  private static final String CHK_STRUCTURAL = "chk_structural_share_persists";

  private final AuthorizationService authorizationService;
  private final ProfileAuthorityExplanation authorityExplanation;
  private final ProfileHouseholdShareRepository shareRepository;
  private final ProfileShareLifecycle shareLifecycle;
  private final ProfileRepository profileRepository;
  private final HouseholdRepository householdRepository;
  private final UserAccountRepository userAccountRepository;
  private final AuthSessionRepository authSessionRepository;
  private final DeviceRegistrationLifecycle registrationLifecycle;
  private final SecurityAuditEventRepository securityAuditEventRepository;
  private final MutationTransactions mutationTransactions;
  private final InvitationLifetime invitationLifetime;
  private final HouseholdSharesList householdSharesList;
  private final ProfileSharesList profileSharesList;
  private final ShareCodeService shareCodeService;
  private final ShareCodeRepository shareCodeRepository;
  private final Clock clock;

  /**
   * Requests to share the Profile with the Household that a share code names (ADR 0024 §Share
   * codes). A code that does not work is refused without naming any Household. A share request
   * spends its code in its own transaction: a refused one leaves it live, and it admits only one.
   */
  public Outcome<ProfileHouseholdShare, ShareRejections.Request> requestProfileShare(
      AuthenticatedIdentity identity, UUID profileId, ShareCodeCommand shareCode) {
    var presented = shareCodeService.presentedShareCode(identity, shareCode);
    if (presented.isEmpty()) {
      return Outcome.rejected(new ShareCodeRejections.ShareCodeRefused());
    }

    return mutationTransactions.write(
        () -> requestInTransaction(identity, profileId, presented.get()),
        constraint ->
            UQ_LIVE_SHARE.equals(constraint)
                ? Optional.of(new ShareRejections.AlreadyShared())
                : Optional.empty());
  }

  private ProfileHouseholdShare requestInTransaction(
      AuthenticatedIdentity identity, UUID profileId, ShareCode shareCode) {
    if (!profileRepository.lockById(profileId)) {
      throw new MutationRejection(new ShareRejections.ProfileNotFound());
    }

    Optional<ShareRejections.Request> refusal =
        refusalOf(
            identity,
            new Intent.RequestProfileShare(profileId),
            AuthorizationRefusal.Response.<ShareRejections.Request>hiddenUnless(
                    () -> mayViewProfile(identity, profileId), ShareRejections.ProfileNotFound::new)
                .visibleAs(() -> authorityExplanation.managersOnly(identity, profileId)));
    refusal.ifPresent(rejection -> {
      throw new MutationRejection(rejection);
    });
    var householdId = shareCode.getHouseholdId();
    // The share request holds the HouseholdAdmins it tells from before it holds the code: a change
    // to an issuer's authority holds the issuer's Account and then its codes, and the opposite
    // order would deadlock with it.
    userAccountRepository.lockHouseholdAdminIds(householdId);
    // The time is read once the share request holds the code, so a code that expires while another
    // transaction holds it is refused.
    shareCodeRepository.lockById(shareCode.getId());
    var now = clock.instant();
    // The code may have been spent, withdrawn or invalidated since it was presented.
    if (!shareCodeRepository.trySpend(shareCode.getId(), now)) {
      throw new MutationRejection(new ShareCodeRejections.ShareCodeRefused());
    }

    shareLifecycle.supersedePending(profileId, householdId, now);
    return shareLifecycle.create(
        ProfileHouseholdShare.builder()
            .profileId(profileId)
            .householdId(householdId)
            .status(ProfileShareStatus.PENDING)
            .requestedByAccountId(identity.accountId())
            .expiresAt(now.plus(invitationLifetime.invitationLifetime()))
            .build(),
        now);
  }

  public Outcome<ProfileHouseholdShare, ShareRejections.Accept> acceptProfileShare(
      AuthenticatedIdentity identity, UUID shareId) {
    var attempt =
        mutationTransactions.<ProfileHouseholdShare, ShareRejections.Accept>write(
            () -> acceptInTransaction(identity, shareId),
            constraint ->
                switch (constraint) {
                  case CHK_HOSTING_ADMIN -> Optional.of(new ShareRejections.NoEligibleAdmin());
                  case CHK_NAMES_UNIQUE -> Optional.of(new ShareRejections.NameConflict());
                  default -> Optional.empty();
                });
    // A share request that this very acceptance invalidates commits its withdrawal and explains it.
    return attempt.fold(
        share ->
            withdrawal(share)
                .<Outcome<ProfileHouseholdShare, ShareRejections.Accept>>map(Outcome::rejected)
                .orElseGet(() -> Outcome.accepted(share)),
        Outcome::rejected);
  }

  public Outcome<ProfileHouseholdShare, ShareRejections.Decline> declineProfileShare(
      AuthenticatedIdentity identity, UUID shareId) {
    return mutationTransactions.write(
        () -> declineInTransaction(identity, shareId), _ -> Optional.empty());
  }

  public Outcome<ProfileHouseholdShare, ShareRejections.Cancel> cancelProfileShare(
      AuthenticatedIdentity identity, UUID shareId) {
    return mutationTransactions.write(
        () -> cancelInTransaction(identity, shareId), _ -> Optional.empty());
  }

  public Outcome<ProfileHouseholdShare, ShareRejections.End> endProfileShare(
      AuthenticatedIdentity identity, UUID shareId) {
    return endInTransaction(
        identity,
        shareId,
        EndSteps.<ShareRejections.End>builder()
            .authorize(() -> {
              Optional<ShareRejections.End> refusal =
                  refusalOf(
                      identity,
                      new Intent.EndProfileShare(shareId),
                      AuthorizationRefusal.Response.<ShareRejections.End>hiddenUnless(
                              () -> mayViewShare(identity, shareId),
                              ShareRejections.ShareNotFound::new)
                          .visibleAs(() ->
                              structuralRefusal(
                                  shareId, ShareRejections.MembershipShareCannotEnd::new)));
              refusal.ifPresent(rejection -> {
                throw new MutationRejection(rejection);
              });
            })
            .ending(new ShareAction.EndedBySide(identity.accountId()))
            .afterEnd(_ -> {})
            .notActive(ShareRejections.ShareNotActive::new)
            .structural(ShareRejections.MembershipShareCannotEnd::new)
            .build());
  }

  public Outcome<ProfileHouseholdShare, ShareRejections.AdministrativelyEnd>
      administrativelyEndProfileShare(AuthenticatedIdentity identity, UUID shareId, String reason) {
    return endInTransaction(
        identity,
        shareId,
        EndSteps.<ShareRejections.AdministrativelyEnd>builder()
            .authorize(() -> {
              Optional<ShareRejections.AdministrativelyEnd> refusal =
                  refusalOf(
                      identity,
                      new Intent.AdministrativelyEndProfileShare(shareId),
                      AuthorizationRefusal.Response
                          .<ShareRejections.AdministrativelyEnd>hiddenUnless(
                              () -> mayViewShare(identity, shareId),
                              ShareRejections.ShareNotFound::new)
                          .visibleAs(() ->
                              structuralRefusal(
                                  shareId, ShareRejections.MembershipShareCannotEnd::new))
                          .reauthenticatedAs(ShareRejections.ReauthenticationRequired::new));
              refusal.ifPresent(rejection -> {
                throw new MutationRejection(rejection);
              });
              // Authority first, input second: an unauthorized caller learns nothing from the
              // reason.
              if (reason == null || reason.isBlank()) {
                throw new MutationRejection(new ShareRejections.ReasonRequired());
              }
            })
            .ending(new ShareAction.EndedByServer(identity.accountId()))
            .afterEnd(share ->
                securityAuditEventRepository.append(
                    SecurityAuditEntry.builder()
                        .operation("administrativelyEndProfileShare")
                        .actorAccountId(identity.accountId())
                        .reason(reason)
                        .resource("profileId", share.getProfileId())
                        .resource("householdId", share.getHouseholdId())
                        .build()))
            .notActive(ShareRejections.ShareNotActive::new)
            .structural(ShareRejections.MembershipShareCannotEnd::new)
            .build());
  }

  /**
   * The requester learns only whether their Profile would lock in the code's Household and whether
   * its name conflicts there (ADR 0024 §Share codes). A code that does not work, a missing Profile
   * and one that the caller may not request to share give an empty answer. The code stays live.
   */
  public Optional<SharePreview> sharePreview(
      AuthenticatedIdentity identity, UUID profileId, ShareCodeCommand shareCode) {
    var target = shareCodeService.presentedShareCode(identity, shareCode);
    var profile = profileRepository.findById(profileId);
    if (target.isEmpty() || profile.isEmpty()) {
      return Optional.empty();
    }

    var decision = authorizationService.decide(identity, new Intent.RequestProfileShare(profileId));
    if (decision instanceof Decision.Failed<AuthorizationUnit>) {
      throw new AuthorizationUnavailableException();
    }

    if (decision instanceof Decision.Denied<AuthorizationUnit>) {
      return Optional.empty();
    }

    var available =
        new ArrayList<>(profileRepository.findAvailableInHousehold(target.get().getHouseholdId()));
    available.removeIf(other -> other.getId().equals(profileId));
    var nameConflict =
        available.stream()
            .anyMatch(other -> other.getName().equalsIgnoreCase(profile.get().getName()));
    available.add(profile.get());
    var wouldLock = ProfileSafetyRule.lockedProfiles(available).contains(profileId);
    return Optional.of(new SharePreview(wouldLock, nameConflict));
  }

  private ProfileHouseholdShare acceptInTransaction(AuthenticatedIdentity identity, UUID shareId) {
    var shareRequest = requireShare(identity, shareId);
    // A share whose Profile was deleted while this waited is gone, for every caller alike; nobody
    // has been authorized yet.
    if (!profileRepository.lockByShareId(shareId)) {
      throw new MutationRejection(new ShareRejections.ShareNotFound());
    }

    requireAllowed(identity, new Intent.AcceptProfileShare(shareId), shareId);
    var stillAuthorized =
        shareRequest.getRequestedByAccountId() != null
            && switch (authorizationService.decideForAccount(
                shareRequest.getRequestedByAccountId(),
                new Intent.RequestProfileShare(shareRequest.getProfileId()))) {
              case Decision.Allowed<AuthorizationUnit> _ -> true;
              case Decision.Denied<AuthorizationUnit> _ -> false;
              case Decision.Failed<AuthorizationUnit> _ ->
                  throw new AuthorizationUnavailableException();
            };
    if (!stillAuthorized) {
      return invalidateUnauthorizedShareRequest(identity, shareId);
    }

    if (!shareLifecycle.tryAcceptPending(shareId, identity.accountId(), clock.instant())) {
      throw lifecycleRefusal(identity, shareId, () -> notPending(shareId));
    }

    return shareRepository.findByIdAndReloadFromDatabase(shareId).orElseThrow();
  }

  private ProfileHouseholdShare declineInTransaction(AuthenticatedIdentity identity, UUID shareId) {
    requireShare(identity, shareId);
    // The answer locks the Profile's managers after the share, to tell them. Whoever removes a
    // manager locks them in the other order, so both hold the Profile first.
    profileRepository.lockSharedByShareId(shareId);
    requireAllowed(identity, new Intent.DeclineProfileShare(shareId), shareId);
    if (!shareLifecycle.tryDeclinePending(shareId, identity.accountId(), clock.instant())) {
      throw lifecycleRefusal(identity, shareId, ShareRejections.ShareRequestNotPending::new);
    }

    return shareRepository.findByIdAndReloadFromDatabase(shareId).orElseThrow();
  }

  private ProfileHouseholdShare cancelInTransaction(AuthenticatedIdentity identity, UUID shareId) {
    requireShare(identity, shareId);
    // The decision locks the caller's management before the share changes. A deletion of the
    // Profile locks them in the other order, so both hold the Profile first.
    profileRepository.lockSharedByShareId(shareId);
    requireAllowed(identity, new Intent.CancelProfileShare(shareId), shareId);
    if (!shareLifecycle.tryCancelPending(shareId, clock.instant())) {
      throw lifecycleRefusal(identity, shareId, ShareRejections.ShareRequestNotPending::new);
    }

    return shareRepository.findByIdAndReloadFromDatabase(shareId).orElseThrow();
  }

  private ProfileHouseholdShare invalidateUnauthorizedShareRequest(
      AuthenticatedIdentity identity, UUID shareId) {
    if (!shareLifecycle.tryInvalidatePending(
        shareId, ProfileShareLifecycle.REQUESTER_NO_LONGER_AUTHORIZED, clock.instant())) {
      throw lifecycleRefusal(identity, shareId, () -> notPending(shareId));
    }

    return shareRepository.findByIdAndReloadFromDatabase(shareId).orElseThrow();
  }

  private ShareRejections.Accept notPending(UUID shareId) {
    return shareRepository
        .findByIdAndReloadFromDatabase(shareId)
        .flatMap(ProfileSharingService::withdrawal)
        .<ShareRejections.Accept>map(withdrawn -> withdrawn)
        .orElseGet(ShareRejections.ShareRequestNotPending::new);
  }

  private static Optional<ShareRejections.ShareRequestInvalidated> withdrawal(
      ProfileHouseholdShare share) {
    if (share.getStatus() != ProfileShareStatus.INVALIDATED) {
      return Optional.empty();
    }

    return Optional.of(new ShareRejections.ShareRequestInvalidated());
  }

  /**
   * What one way of ending a share does around the end itself: its authorization, how the share's
   * sides are told it ended, its work after the end, and the lifecycle refusals it can meet, typed
   * for the verb that asked.
   */
  @Builder
  private record EndSteps<R>(
      Runnable authorize,
      ShareAction.Ending ending,
      Consumer<ProfileHouseholdShare> afterEnd,
      Supplier<? extends R> notActive,
      Supplier<? extends R> structural) {}

  private <R> Outcome<ProfileHouseholdShare, R> endInTransaction(
      AuthenticatedIdentity identity, UUID shareId, EndSteps<R> steps) {
    return mutationTransactions.write(
        () -> {
          requireShare(identity, shareId);
          profileRepository.lockSharedByShareId(shareId);
          steps.authorize().run();
          var now = clock.instant();
          if (!shareLifecycle.tryEndActive(shareId, steps.ending(), now)) {
            throw lifecycleRefusal(identity, shareId, steps.notActive());
          }

          var share = shareRepository.findByIdAndReloadFromDatabase(shareId).orElseThrow();
          // Unsharing returns affected sessions to the picker; a visitor whose Personal
          // Profile's share ended also loses the Household context itself.
          authSessionRepository.clearProfileSelectionFromLiveSessions(
              share.getProfileId(), share.getHouseholdId());
          userAccountRepository
              .findByPersonalProfileId(share.getProfileId())
              .ifPresent(visitor -> {
                authSessionRepository.clearHouseholdContextFromAccountSessions(
                    visitor.getId(), share.getHouseholdId());
                registrationLifecycle.revokeAllByAccountAndHousehold(
                    visitor.getId(), share.getHouseholdId(), "share ended", now);
              });
          steps.afterEnd().accept(share);
          return share;
        },
        constraint -> {
          if (CHK_STRUCTURAL.equals(constraint)) {
            return Optional.of(steps.structural().get());
          }

          return Optional.empty();
        });
  }

  /**
   * A share that is over is found only by those who may still read it, so its Household's
   * HouseholdAdmins cannot tell it from a share deleted with its Profile.
   */
  private ProfileHouseholdShare requireShare(AuthenticatedIdentity identity, UUID shareId) {
    return shareRepository
        .findById(shareId)
        .filter(share -> share.statusAt(clock.instant()).isLive() || maySeeOver(identity, share))
        .orElseThrow(() -> new MutationRejection(new ShareRejections.ShareNotFound()));
  }

  private boolean maySeeOver(AuthenticatedIdentity identity, ProfileHouseholdShare share) {
    return mayViewHouseholdShareHistory(identity, share.getHouseholdId())
        || mayViewProfileShares(identity, share.getProfileId());
  }

  private <R> Optional<R> refusalOf(
      AuthenticatedIdentity identity,
      Intent.UnitIntent intent,
      AuthorizationRefusal.Response<R> response) {
    return AuthorizationRefusal.from(authorizationService.decide(identity, intent), response);
  }

  /** Explains to an authorized viewer that a share required by Account membership cannot end. */
  private <R> Optional<R> structuralRefusal(UUID shareId, Supplier<? extends R> structural) {
    return shareRepository
        .findById(shareId)
        .filter(ProfileHouseholdShare::isStructural)
        .map(_ -> structural.get());
  }

  private void requireAllowed(
      AuthenticatedIdentity identity, Intent.UnitIntent intent, UUID shareId) {
    Optional<ShareRejections.ShareNotFound> refusal =
        refusalOf(
            identity,
            intent,
            AuthorizationRefusal.Response.hiddenUnless(
                () -> mayViewShare(identity, shareId), ShareRejections.ShareNotFound::new));
    refusal.ifPresent(rejection -> {
      throw new MutationRejection(rejection);
    });
  }

  // A refusal names a share only to those who may read it as it stands now, as the share queries
  // decide. The share is read again, past the copy this request read first, since another request
  // may have ended or deleted it since.
  private boolean mayViewShare(AuthenticatedIdentity identity, UUID shareId) {
    return shareRepository
        .findByIdAndReloadFromDatabase(shareId)
        .map(share ->
            maySeeOver(identity, share)
                || (share.statusAt(clock.instant()).isLive()
                    && mayViewHousehold(identity, share.getHouseholdId())))
        .orElse(false);
  }

  // What became of a share is told only to a caller who may read it, even one Cedar allowed: a
  // requester may still cancel its pending share request after it stops managing the Profile, and
  // must not learn from the refusal whether the share it requested is active.
  private MutationRejection lifecycleRefusal(
      AuthenticatedIdentity identity, UUID shareId, Supplier<?> refusal) {
    return new MutationRejection(
        mayViewShare(identity, shareId) ? refusal.get() : new ShareRejections.ShareNotFound());
  }

  private boolean mayViewProfile(AuthenticatedIdentity identity, UUID profileId) {
    return isAllowed(
        authorizationService.decide(identity, new Intent.ViewProfileAdministration(profileId)));
  }

  // Every share of a Profile is for the Profile's side; a HouseholdAdmin who only hosts it reads
  // the share into their own Household from that Household's side. A Profile that no longer exists
  // has no shares to read and no facts to decide on.
  private boolean mayViewProfileShares(AuthenticatedIdentity identity, UUID profileId) {
    return profileRepository.findById(profileId).isPresent()
        && isAllowed(
            authorizationService.decide(identity, new Intent.ViewProfileShares(profileId)));
  }

  private boolean mayViewHousehold(AuthenticatedIdentity identity, UUID householdId) {
    return isAllowed(
        authorizationService.decide(identity, new Intent.ViewHouseholdAdministration(householdId)));
  }

  private boolean householdSideFollows(
      AuthenticatedIdentity identity, ProfileShareChangedEvent change) {
    var householdId = change.share().householdId();
    return change.liveBefore()
        ? mayViewHousehold(identity, householdId)
        : mayViewHouseholdShareHistory(identity, householdId);
  }

  private boolean mayViewHouseholdShareHistory(AuthenticatedIdentity identity, UUID householdId) {
    return isAllowed(
        authorizationService.decide(identity, new Intent.ViewHouseholdShareHistory(householdId)));
  }

  private static boolean isAllowed(Decision<AuthorizationUnit> decision) {
    return switch (decision) {
      case Decision.Allowed<AuthorizationUnit> _ -> true;
      case Decision.Denied<AuthorizationUnit> _ -> false;
      case Decision.Failed<AuthorizationUnit> _ -> throw new AuthorizationUnavailableException();
    };
  }

  /**
   * A page of the shares into one Household that the scope keeps, newest first; hidden reads as
   * empty. Its HouseholdAdmins get only the share requests still pending and the active shares; a
   * reader of the Household's share history, a ServerAdmin, gets every status the scope keeps.
   */
  public ListPage<ProfileHouseholdShare> householdShares(
      AuthenticatedIdentity identity, HouseholdSharesScope household, PageRequest request) {
    return readableScope(identity, household)
        .map(readable -> Pager.page(householdSharesList, readable, request))
        .orElseGet(ListPage::empty);
  }

  // The part of the scope that the reader may list: all of it for a reader of the Household's
  // share history, its live shares for the Household's HouseholdAdmins, and nothing for others.
  private Optional<HouseholdSharesScope> readableScope(
      AuthenticatedIdentity identity, HouseholdSharesScope household) {
    if (!mayViewHousehold(identity, household.householdId())) {
      return Optional.empty();
    }

    if (mayViewHouseholdShareHistory(identity, household.householdId())) {
      return Optional.of(household);
    }

    return household.keptToLive();
  }

  /**
   * How many share requests wait for each Household's answer, counted from the share requests that
   * {@link #householdShares} lists kept to PENDING; a Household whose shares the reader may not
   * list counts none.
   */
  public Map<UUID, Integer> pendingShareRequestCounts(
      AuthenticatedIdentity identity, Set<UUID> householdIds) {
    var listed = householdsWhoseSharesReaderLists(identity, householdIds);
    var counts =
        listed.isEmpty()
            ? Map.<UUID, Integer>of()
            : shareRepository.countIntoHouseholds(
                listed, new ShareStatusFilter(Set.of(ProfileShareStatus.PENDING), clock.instant()));
    return householdIds.stream()
        .collect(Collectors.toMap(Function.identity(), id -> counts.getOrDefault(id, 0)));
  }

  // A reader of the server's Households lists the shares into each of them, so one decision
  // covers a page of Households; anyone else is decided Household by Household.
  private Set<UUID> householdsWhoseSharesReaderLists(
      AuthenticatedIdentity identity, Set<UUID> householdIds) {
    if (isAllowed(authorizationService.decide(identity, new Intent.ViewHouseholds()))) {
      return householdIds;
    }

    return householdIds.stream()
        .filter(householdId -> mayViewHousehold(identity, householdId))
        .collect(Collectors.toSet());
  }

  /**
   * A page of one Profile's shares in the scope's statuses, newest first, for the Profile's side;
   * hidden reads as empty.
   */
  public ListPage<ProfileHouseholdShare> profileShares(
      AuthenticatedIdentity identity, ShareListScope profile, PageRequest request) {
    if (!mayViewProfileShares(identity, profile.id())) {
      return ListPage.empty();
    }

    return Pager.page(profileSharesList, profile, request);
  }

  /**
   * Where {@link #householdShares} lists the share for the reader, so a share change can say where
   * the share goes; nothing when that list does not hold the share for them.
   */
  public Optional<Row<ProfileHouseholdShare>> householdShareRow(
      AuthenticatedIdentity identity, HouseholdSharesScope household, UUID shareId) {
    return readableScope(identity, household)
        .flatMap(readable -> householdSharesList.rowOf(readable, shareId));
  }

  /**
   * Where {@link #profileShares} lists the share for the reader, so a share change can say where
   * the share goes; nothing when that list does not hold the share for them.
   */
  public Optional<Row<ProfileHouseholdShare>> profileShareRow(
      AuthenticatedIdentity identity, ShareListScope profile, UUID shareId) {
    if (!mayViewProfileShares(identity, profile.id())) {
      return Optional.empty();
    }

    return profileSharesList.rowOf(profile, shareId);
  }

  /**
   * Refuses a session that may not follow share changes, such as a session on a TV, with FORBIDDEN,
   * or with AUTHORIZATION_UNAVAILABLE when no decision could be made.
   */
  public void requireViewProfileShareChanges(AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewProfileShareChanges());
  }

  /**
   * One committed share change as the reader may read it, decided as it is delivered. A
   * HouseholdAdmin who reads the share only from its Household's side gets the change that ends it
   * as it was made, and none after. Refuses a reader who may no longer follow share changes at all.
   */
  // Every read of one decision sees one snapshot. A Profile deleted after the read that finds it
  // would otherwise be missing when authorization reads its facts, and the failed decision would
  // end the reader's operation.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Optional<ShareChange> shareChange(
      AuthenticatedIdentity identity, ProfileShareChangedEvent change) {
    requireViewProfileShareChanges(identity);
    var changed = change.share();
    if (householdSideFollows(identity, change)) {
      var shown =
          change.stoppedBeingLive() && !followsEveryChange(identity, changed)
              ? ShareChange.endedAs(changed)
              : asItStands(changed);
      return Optional.of(shown).filter(_ -> stillShown(identity, change, shown));
    }

    if (mayViewProfileShares(identity, changed.profileId())) {
      return Optional.of(asItStands(changed));
    }

    return Optional.empty();
  }

  // A change that waited while its share ended or was deleted would show the HouseholdAdmins what
  // came after. A deleted Household has none left to tell, but a session still carrying its admin
  // claims could hear a Profile deletion that commits beside the Household deletion.
  private boolean stillShown(
      AuthenticatedIdentity identity, ProfileShareChangedEvent change, ShareChange shown) {
    return change.stoppedBeingLive()
        || (change.removal() && householdRepository.existsById(change.share().householdId()))
        || shown.share().filter(share -> share.statusAt(clock.instant()).isLive()).isPresent()
        || followsEveryChange(identity, change.share());
  }

  private boolean followsEveryChange(AuthenticatedIdentity identity, ChangedShare changed) {
    return mayViewHouseholdShareHistory(identity, changed.householdId())
        || mayViewProfileShares(identity, changed.profileId());
  }

  private ShareChange asItStands(ChangedShare changed) {
    return new ShareChange(changed.shareId(), shareRepository.findById(changed.shareId()));
  }

  /** The requester's whole preview: nothing else about the target Household leaks. */
  @Builder
  public record SharePreview(boolean wouldLock, boolean nameConflict) {}
}
