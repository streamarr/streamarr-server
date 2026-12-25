package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.HouseholdProfilesFilter;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileManagerSource;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.pagination.Row;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfileSafetyRule;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.services.pagination.Pager;
import java.util.LinkedHashMap;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The reads behind the Profile management pages of Household settings and Profile settings (ADR
 * 0024 §Read authorization). A reader who may not read a list gets it empty.
 */
@Service
@RequiredArgsConstructor
public class ProfileManagementQueryService {

  private final AuthorizationService authorizationService;
  private final AdministrationQueryService administrationQueryService;
  private final ManagedProfilesList managedProfilesList;
  private final HouseholdProfilesList householdProfilesList;
  private final ProfileManagersList profileManagersList;
  private final ProfileRepository profileRepository;

  /**
   * A page of the Profiles the Account manages, in every Household, by name, then ID, each with
   * whether it is available in the Household it belongs to. Empty for a device-bound session and
   * for a disabled Account.
   */
  @Transactional(readOnly = true)
  public ListPage<ManagedProfileDetails> managedProfiles(
      AuthenticatedIdentity identity, PageRequest request) {
    if (!authorizationService.isAllowed(identity, new Intent.ViewManagedProfiles())) {
      return ListPage.empty();
    }

    var page = Pager.page(managedProfilesList, identity.accountId(), request);
    var available =
        profileRepository.availableWhereTheyBelong(
            page.rows().stream().map(row -> row.item().getId()).toList());
    return administrationQueryService
        .profileAdministrationDetails(page)
        .map(details ->
            new ManagedProfileDetails(details, available.contains(details.profile().getId())));
  }

  /**
   * A page of a Household's Profiles by name, then ID. HouseholdAdmins and ServerAdmins get every
   * Profile available there and those they manage that belong there; other Accounts get only the
   * latter. Each row says whether the Profile is a visiting Profile, and never where it comes from.
   */
  @Transactional(readOnly = true)
  public ListPage<HouseholdProfileDetails> householdProfiles(
      AuthenticatedIdentity identity, UUID householdId, PageRequest request) {
    var administers =
        authorizationService.isAllowed(
            identity, new Intent.ViewHouseholdAdministration(householdId));
    if (!administers
        && !authorizationService.isAllowed(identity, new Intent.ViewManagedProfiles())) {
      return ListPage.empty();
    }

    var filter = new HouseholdProfilesFilter(householdId, identity.accountId(), administers);
    return describedIn(householdId, Pager.page(householdProfilesList, filter, request));
  }

  /**
   * A page of the Accounts that manage the Profile: the Account whose own Personal Profile it is,
   * then its direct managers by display name, then ID. Only the Profile's managers and ServerAdmins
   * read it; everyone else gets an empty list, as for a Profile that does not exist.
   */
  @Transactional(readOnly = true)
  public ListPage<ManagingAccountDetails> profileManagers(
      AuthenticatedIdentity identity, UUID profileId, PageRequest request) {
    // A decision about a Profile that does not exist fails rather than denies.
    if (!profileRepository.existsById(profileId)
        || !authorizationService.isAllowed(identity, new Intent.ViewProfileManagers(profileId))) {
      return ListPage.empty();
    }

    return Pager.page(profileManagersList, profileId, request)
        .map(account -> managerDetails(identity, profileId, account));
  }

  private static ManagingAccountDetails managerDetails(
      AuthenticatedIdentity reader, UUID profileId, UserAccount account) {
    var source =
        profileId.equals(account.getPersonalProfileId())
            ? ProfileManagerSource.DERIVED
            : ProfileManagerSource.DIRECT;
    return new ManagingAccountDetails(account, source, reader.accountId().equals(account.getId()));
  }

  private ListPage<HouseholdProfileDetails> describedIn(UUID householdId, ListPage<Profile> page) {
    var profiles = page.rows().stream().map(Row::item).toList();
    var available =
        profileRepository.availableAmong(
            householdId, profiles.stream().map(Profile::getId).toList());
    // A Profile's lock depends only on itself and the Household's Kid Profiles.
    var ruleInputs = new LinkedHashMap<UUID, Profile>();
    profileRepository
        .findAvailableKidsInHousehold(householdId)
        .forEach(kid -> ruleInputs.put(kid.getId(), kid));
    profiles.stream()
        .filter(profile -> available.contains(profile.getId()))
        .forEach(profile -> ruleInputs.put(profile.getId(), profile));
    var locked = ProfileSafetyRule.lockedProfiles(ruleInputs.values());
    return administrationQueryService
        .profileAdministrationDetails(page)
        .map(details ->
            new HouseholdProfileDetails(
                details,
                !householdId.equals(details.profile().getHouseholdId()),
                locked.contains(details.profile().getId()),
                available.contains(details.profile().getId())));
  }
}
