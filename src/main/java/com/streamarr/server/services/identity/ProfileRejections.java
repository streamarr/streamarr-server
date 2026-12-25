package com.streamarr.server.services.identity;

import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * Every expected reason a Profile administration mutation refuses (ADR 0026): one sealed union per
 * mutation, members shared where mutations refuse for the same reason. Hidden resources refuse as
 * not-found to conceal their existence.
 */
public final class ProfileRejections {

  private ProfileRejections() {}

  public sealed interface CreateProfile
      permits HouseholdNotFound,
          ProfileNameRequired,
          ProfileNameTaken,
          EligibleManagerRequired,
          ManagerNotEligible,
          ProfileManagerNotEligible,
          MaximumAllowedRatingAgeInvalid,
          MaximumAllowedRatingAgeRequired {}

  public sealed interface RenameProfile
      permits ProfileNotFound, ProfileNameRequired, ProfileNameTaken {}

  public sealed interface SetProfilePicture permits ProfileNotFound {}

  public sealed interface ChangeProfilePolicy
      permits ProfileNotFound,
          ReauthenticationRequired,
          EligibleManagerRequired,
          RestrictedAccountAuthority,
          HostingHouseholdLacksEligibleAdmin,
          MaximumAllowedRatingAgeInvalid,
          MaximumAllowedRatingAgeRequired {}

  public sealed interface SetProfilePin permits ProfileNotFound, PinMalformed {}

  public sealed interface RemoveProfilePin permits ProfileNotFound, WouldLockProfile {}

  public sealed interface AdministrativelyResetProfilePin
      permits ProfileNotFound, PinMalformed, ReasonRequired, ReauthenticationRequired {}

  public sealed interface DeleteProfile
      permits ProfileNotFound, ProfileNotDeletable, ReauthenticationRequired {}

  public record ProfileNotFound()
      implements RenameProfile,
          SetProfilePicture,
          ChangeProfilePolicy,
          SetProfilePin,
          RemoveProfilePin,
          AdministrativelyResetProfilePin,
          DeleteProfile {}

  public record HouseholdNotFound() implements CreateProfile {}

  public record ProfileNameRequired() implements CreateProfile, RenameProfile {}

  public record ProfileNameTaken() implements CreateProfile, RenameProfile {}

  public record EligibleManagerRequired() implements CreateProfile, ChangeProfilePolicy {}

  public record ManagerNotEligible() implements CreateProfile {}

  public record RestrictedAccountAuthority() implements ChangeProfilePolicy {}

  /** Every Household hosting the Profile must keep an eligible HouseholdAdmin once restricted. */
  public record HostingHouseholdLacksEligibleAdmin() implements ChangeProfilePolicy {}

  public record MaximumAllowedRatingAgeInvalid() implements CreateProfile, ChangeProfilePolicy {}

  /** A Kid Profile always has a Content Ceiling (ADR 0024). */
  public record MaximumAllowedRatingAgeRequired() implements CreateProfile, ChangeProfilePolicy {}

  public record ProfileManagerNotEligible() implements CreateProfile {}

  public record ReauthenticationRequired()
      implements ChangeProfilePolicy, AdministrativelyResetProfilePin, DeleteProfile {}

  public record PinMalformed() implements SetProfilePin, AdministrativelyResetProfilePin {}

  public record ReasonRequired() implements AdministrativelyResetProfilePin {}

  /**
   * Removing the PIN would lock the Profile where it is available. The Household is named only for
   * a caller who may view that Household's administration; everyone else learns just that some
   * Household's safety policy requires the PIN.
   */
  public record WouldLockProfile(@NonNull UUID householdId, @NonNull Optional<String> householdName)
      implements RemoveProfilePin {}

  /** Deletion needs an unlinked, unshared Profile and the caller as sole remaining manager. */
  public record ProfileNotDeletable() implements DeleteProfile {}
}
