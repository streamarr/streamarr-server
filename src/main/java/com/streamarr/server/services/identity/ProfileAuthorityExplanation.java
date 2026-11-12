package com.streamarr.server.services.identity;

import com.streamarr.server.domain.auth.ProfileReaderRelation;
import com.streamarr.server.repositories.auth.ProfileRepository;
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

  Optional<ProfileRejections.ManagersOnly> managersOnly(
      AuthenticatedIdentity caller, UUID profileId) {
    if (authorizationService.isAllowed(caller, new Intent.ViewHouseholds())) {
      return Optional.empty();
    }

    return profileRepository.relationsTo(caller.accountId(), List.of(profileId)).stream()
        .findFirst()
        .flatMap(this::reasonFor)
        .map(ProfileRejections.ManagersOnly::new);
  }

  private Optional<ProfileRejections.ManagersOnlyReason> reasonFor(ProfileReaderRelation relation) {
    if (relation.authority().isPresent()) {
      return switch (relation.authority().get()) {
        case SUPERVISES -> Optional.of(ProfileRejections.ManagersOnlyReason.NOT_MANAGER);
        case MANAGES -> Optional.empty();
      };
    }

    return profileRepository
        .findById(relation.profileId())
        .filter(profile -> !profile.isRestricted())
        .map(_ -> ProfileRejections.ManagersOnlyReason.NOT_RESTRICTED);
  }
}
