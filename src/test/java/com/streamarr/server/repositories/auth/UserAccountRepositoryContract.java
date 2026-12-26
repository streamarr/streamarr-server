package com.streamarr.server.repositories.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.auth.UserAccount;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The rules that every {@link UserAccountRepository} keeps, so the fake that unit tests use behaves
 * as the PostgreSQL repository does.
 */
public interface UserAccountRepositoryContract {

  UserAccountRepository repository();

  /** Creates a Household whose first Account is its HouseholdAdmin, and answers that Account. */
  UserAccount createHouseholdAdmin();

  /** Creates a ServerAdmin, enabled or disabled, and answers its Account. */
  UserAccount createServerAdmin(boolean enabled);

  /** Creates a HouseholdMember of the Account's Household, and answers the member. */
  UserAccount createHouseholdMemberBeside(UserAccount account);

  @Test
  @DisplayName(
      "Should answer only the Household's HouseholdAdmins when locking its HouseholdAdmins")
  default void shouldAnswerOnlyTheHouseholdsHouseholdAdminsWhenLockingItsHouseholdAdmins() {
    var admin = createHouseholdAdmin();
    createHouseholdMemberBeside(admin);
    createHouseholdAdmin();

    assertThat(repository().lockHouseholdAdminIds(admin.getHouseholdId()))
        .containsExactly(admin.getId());
  }

  @Test
  @DisplayName(
      "Should answer the ServerAdmins, enabled or not, without the Personal Profile's own Account"
          + " when locking them")
  default void shouldAnswerTheServerAdminsWithoutThePersonalProfilesOwnAccountWhenLockingThem() {
    var own = createServerAdmin(true);
    var enabled = createServerAdmin(true);
    var disabled = createServerAdmin(false);
    var householdAdmin = createHouseholdAdmin();

    assertThat(repository().lockServerAdminIdsExceptOwnerOf(own.getPersonalProfileId()))
        .contains(enabled.getId(), disabled.getId())
        .doesNotContain(own.getId(), householdAdmin.getId());
  }
}
