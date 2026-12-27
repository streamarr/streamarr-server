package com.streamarr.server.graphql.mutation.profile;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.graphql.mutation.InputMutationError;
import com.streamarr.server.graphql.mutation.MutationError;
import com.streamarr.server.services.identity.ProfileRejections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Every service rejection maps to exactly its schema error type and field-specific input path. */
@Tag("UnitTest")
@DisplayName("Profile Errors Tests")
class ProfileErrorsTest {

  @Test
  @DisplayName("Should map every creation rejection when the service refuses creation")
  void shouldMapEveryCreationRejectionWhenServiceRefusesCreation() {
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.HouseholdNotFound()),
        HouseholdNotFoundError.class,
        "householdId");
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.ProfileNameRequired()),
        ProfileNameRequiredError.class,
        "name");
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.ProfileNameTaken()),
        ProfileNameTakenError.class,
        "name");
    assertThat(ProfileErrors.toCreateProfileError(new ProfileRejections.EligibleManagerRequired()))
        .isInstanceOf(ProfileRequiresEligibleManagerError.class)
        .isNotInstanceOf(InputMutationError.class);
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.ManagerNotEligible()),
        ProfileManagerNotEligibleError.class,
        "profileManagerAccountId");
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.ProfileManagerNotEligible()),
        AccountNotFoundError.class,
        "profileManagerAccountId");
    assertInputError(
        ProfileErrors.toCreateProfileError(new ProfileRejections.MaximumAllowedRatingAgeInvalid()),
        MaximumAllowedRatingAgeInvalidError.class,
        "maximumAllowedRatingAge");
  }

  @Test
  @DisplayName("Should map every rename rejection when the service refuses a rename")
  void shouldMapEveryRenameRejectionWhenServiceRefusesRename() {
    assertInputError(
        ProfileErrors.toRenameProfileError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    var nameRequired =
        ProfileErrors.toRenameProfileError(new ProfileRejections.ProfileNameRequired());

    assertInputError(nameRequired, ProfileNameRequiredError.class, "name");
    assertThat(nameRequired.message()).isEqualTo("Enter a profile name of at most 100 characters.");
    var nameTaken = ProfileErrors.toRenameProfileError(new ProfileRejections.ProfileNameTaken());

    assertInputError(nameTaken, ProfileNameTakenError.class, "name");
    assertThat(nameTaken.message())
        .isEqualTo("Another Profile in that Household already uses that name.");
  }

  @Test
  @DisplayName("Should map not found when the service refuses a picture change")
  void shouldMapNotFoundWhenServiceRefusesPictureChange() {
    assertInputError(
        ProfileErrors.toSetProfilePictureError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
  }

  @Test
  @DisplayName("Should map every policy rejection when the service refuses a kind change")
  void shouldMapEveryPolicyRejectionWhenServiceRefusesKindChange() {
    assertInputError(
        ProfileErrors.toChangeProfileKindError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertThat(
            ProfileErrors.toChangeProfileKindError(
                new ProfileRejections.ReauthenticationRequired()))
        .isInstanceOf(ReauthenticationRequiredError.class);
    assertThat(
            ProfileErrors.toChangeProfileKindError(new ProfileRejections.EligibleManagerRequired()))
        .isInstanceOf(ProfileRequiresEligibleManagerError.class);
    assertThat(
            ProfileErrors.toChangeProfileKindError(
                new ProfileRejections.HostingHouseholdLacksEligibleAdmin()))
        .isInstanceOf(RestrictedProfileRequiresHouseholdAdminError.class);
    assertInputError(
        ProfileErrors.toChangeProfileKindError(new ProfileRejections.RestrictedAccountAuthority()),
        RestrictedAccountCannotAdministerError.class,
        "kind");
    assertInputError(
        ProfileErrors.toChangeProfileKindError(
            new ProfileRejections.MaximumAllowedRatingAgeInvalid()),
        MaximumAllowedRatingAgeInvalidError.class,
        "kind");
  }

  @Test
  @DisplayName("Should map every policy rejection when setting the maximum allowed rating age")
  void shouldMapEveryPolicyRejectionWhenSettingMaximumAllowedRatingAge() {
    assertInputError(
        ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertThat(
            ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.ReauthenticationRequired()))
        .isInstanceOf(ReauthenticationRequiredError.class);
    assertThat(
            ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.EligibleManagerRequired()))
        .isInstanceOf(ProfileRequiresEligibleManagerError.class);
    assertThat(
            ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.HostingHouseholdLacksEligibleAdmin()))
        .isInstanceOf(RestrictedProfileRequiresHouseholdAdminError.class);
    assertInputError(
        ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.RestrictedAccountAuthority()),
        RestrictedAccountCannotAdministerError.class,
        "maximumAllowedRatingAge");
    assertInputError(
        ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.MaximumAllowedRatingAgeInvalid()),
        MaximumAllowedRatingAgeInvalidError.class,
        "maximumAllowedRatingAge");
  }

  @Test
  @DisplayName("Should map every policy rejection when removing the maximum allowed rating age")
  void shouldMapEveryPolicyRejectionWhenRemovingMaximumAllowedRatingAge() {
    assertInputError(
        ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertThat(
            ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.ReauthenticationRequired()))
        .isInstanceOf(ReauthenticationRequiredError.class);
    assertThat(
            ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.EligibleManagerRequired()))
        .isInstanceOf(ProfileRequiresEligibleManagerError.class);
    assertThat(
            ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
                new ProfileRejections.HostingHouseholdLacksEligibleAdmin()))
        .isInstanceOf(RestrictedProfileRequiresHouseholdAdminError.class);
    assertInputError(
        ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.RestrictedAccountAuthority()),
        RestrictedAccountCannotAdministerError.class,
        "profileId");
    assertInputError(
        ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(
            new ProfileRejections.MaximumAllowedRatingAgeInvalid()),
        MaximumAllowedRatingAgeInvalidError.class,
        "profileId");
  }

  @Test
  @DisplayName("Should name the Household in the lock error when it may be seen")
  void shouldNameHouseholdInLockErrorWhenItMayBeSeen() {
    var beachHouse =
        HouseholdFixture.defaultHouseholdBuilder()
            .id(UUID.randomUUID())
            .name("Beach House")
            .build();
    var named =
        ProfileErrors.toRemoveProfilePinError(
            new ProfileRejections.WouldLockProfile(Optional.of(beachHouse)));
    var unnamed =
        ProfileErrors.toRemoveProfilePinError(
            new ProfileRejections.WouldLockProfile(Optional.empty()));

    assertThat(named)
        .isInstanceOf(ProfilePinRequiredError.class)
        .satisfies(error -> {
          assertThat(((ProfilePinRequiredError) error).message()).contains("Beach House");
          assertThat(((ProfilePinRequiredError) error).householdId()).isEqualTo(beachHouse.getId());
        });
    assertThat(((ProfilePinRequiredError) unnamed).message()).doesNotContain("Beach House");
    assertThat(((ProfilePinRequiredError) unnamed).householdId()).isNull();
  }

  @Test
  @DisplayName("Should map every set-PIN rejection when the service refuses the mutation")
  void shouldMapEverySetPinRejectionWhenServiceRefusesMutation() {
    assertInputError(
        ProfileErrors.toSetProfilePinError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertInputError(
        ProfileErrors.toSetProfilePinError(new ProfileRejections.PinMalformed()),
        InvalidProfilePinError.class,
        "pin");
  }

  @Test
  @DisplayName("Should map every remove-PIN rejection when the service refuses the mutation")
  void shouldMapEveryRemovePinRejectionWhenServiceRefusesMutation() {
    assertInputError(
        ProfileErrors.toRemoveProfilePinError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
  }

  @Test
  @DisplayName(
      "Should map every administrative PIN reset rejection when the service refuses the mutation")
  void shouldMapEveryAdministrativePinResetRejectionWhenServiceRefusesMutation() {
    assertInputError(
        ProfileErrors.toAdministrativelyResetProfilePinError(
            new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertInputError(
        ProfileErrors.toAdministrativelyResetProfilePinError(new ProfileRejections.PinMalformed()),
        InvalidProfilePinError.class,
        "pin");
    assertInputError(
        ProfileErrors.toAdministrativelyResetProfilePinError(
            new ProfileRejections.ReasonRequired()),
        ReasonRequiredError.class,
        "reason");
    assertThat(
            ProfileErrors.toAdministrativelyResetProfilePinError(
                new ProfileRejections.ReauthenticationRequired()))
        .isInstanceOf(ReauthenticationRequiredError.class);
  }

  @Test
  @DisplayName("Should map every deletion rejection when the service refuses deletion")
  void shouldMapEveryDeletionRejectionWhenServiceRefusesDeletion() {
    assertInputError(
        ProfileErrors.toDeleteProfileError(new ProfileRejections.ProfileNotFound()),
        ProfileNotFoundError.class,
        "profileId");
    assertThat(ProfileErrors.toDeleteProfileError(new ProfileRejections.ProfileNotDeletable()))
        .isInstanceOf(ProfileNotDeletableError.class);
    assertThat(ProfileErrors.toDeleteProfileError(new ProfileRejections.ReauthenticationRequired()))
        .isInstanceOf(ReauthenticationRequiredError.class);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ProfileRejections.ManagersOnlyReason.class)
  @DisplayName("Should say only managers may do it when the service refuses a reader that sees it")
  void shouldSayOnlyManagersMayDoItWhenServiceRefusesReaderThatSeesIt(
      ProfileRejections.ManagersOnlyReason reason) {
    var refusal = new ProfileRejections.ManagersOnly(reason);

    assertThat(
            List.<MutationError>of(
                ProfileErrors.toRenameProfileError(refusal),
                ProfileErrors.toSetProfilePictureError(refusal),
                ProfileErrors.toChangeProfileKindError(refusal),
                ProfileErrors.toSetProfileMaximumAllowedRatingAgeError(refusal),
                ProfileErrors.toRemoveProfileMaximumAllowedRatingAgeError(refusal),
                ProfileErrors.toSetProfilePinError(refusal),
                ProfileErrors.toRemoveProfilePinError(refusal),
                ProfileErrors.toDeleteProfileError(refusal)))
        .hasSize(8)
        .allSatisfy(error ->
            assertThat(error)
                .isInstanceOfSatisfying(
                    ProfileManagersOnlyError.class,
                    managersOnly -> assertThat(managersOnly.reason()).isEqualTo(reason))
                .isNotInstanceOf(InputMutationError.class));
  }

  private static <T extends InputMutationError> void assertInputError(
      MutationError actual, Class<T> expectedType, String expectedPath) {
    assertThat(actual).isInstanceOf(expectedType);
    assertThat(expectedType.cast(actual).inputPath()).containsExactly(expectedPath);
  }
}
