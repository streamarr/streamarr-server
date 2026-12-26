package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.ProfileReaderRelation;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Why a caller that may still read a Profile's administration is refused what only its managers may
 * do (ADR 0024 §HouseholdAdmin). Only a caller that may read the Profile asks, so the reason tells
 * it nothing new. It explains no refusal of a manager or a ServerAdmin.
 */
@Component
@RequiredArgsConstructor
class ProfileAuthorityExplanation {

  private final AuthorizationService authorizationService;
  private final ProfileRepository profileRepository;
  private final UserAccountRepository userAccountRepository;

  Optional<ProfileRejections.ManagersOnly> managersOnly(
      AuthenticatedIdentity caller, UUID profileId) {
    if (authorizationService.isAllowed(caller, new Intent.ViewHouseholds())) {
      return Optional.empty();
    }

    return profileRepository.relationsTo(caller.accountId(), List.of(profileId)).stream()
        .findFirst()
        .flatMap(relation -> reasonFor(caller, relation))
        .map(ProfileRejections.ManagersOnly::new);
  }

  private Optional<ProfileRejections.ManagersOnlyReason> reasonFor(
      AuthenticatedIdentity caller, ProfileReaderRelation relation) {
    if (relation.authority().isPresent()) {
      return switch (relation.authority().get()) {
        case SUPERVISES -> Optional.of(ProfileRejections.ManagersOnlyReason.NOT_MANAGER);
        case MANAGES -> Optional.empty();
      };
    }

    if (noLongerAdministersTokensHousehold(caller)) {
      return Optional.of(ProfileRejections.ManagersOnlyReason.NOT_HOUSEHOLD_ADMIN);
    }

    return profileRepository
        .findById(relation.profileId())
        .filter(profile -> !profile.isRestricted())
        .map(_ -> ProfileRejections.ManagersOnlyReason.NOT_RESTRICTED);
  }

  // The token signs the role and the Household, so a session issued before the Account was demoted
  // or moved still reads the Profile as that Household's admin until the token is renewed.
  private boolean noLongerAdministersTokensHousehold(AuthenticatedIdentity caller) {
    return caller.householdRole() == HouseholdRole.ADMIN
        && userAccountRepository
            .findById(caller.accountId())
            .filter(account -> account.getHouseholdRole() == HouseholdRole.ADMIN)
            .filter(account -> caller.householdId().equals(account.getHouseholdId()))
            .isEmpty();
  }
}
