package com.streamarr.server.services.identity;

import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.DeviceRegistration;
import com.streamarr.server.domain.auth.SourceHouseholdAccess;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguageOverrideChange;
import com.streamarr.server.domain.language.OverrideFieldChange;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.exceptions.ProfileAccessDeniedException;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.AuthSessionRepository;
import com.streamarr.server.repositories.auth.DeviceRegistrationRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.identity.AccountLifecycleService.TransferAccountCommand;
import com.streamarr.server.services.language.LanguagePreferenceService;
import com.streamarr.server.services.language.SetLanguageOverrideCommand;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.PostgresLockTestSupport.RowLockTarget;
import com.streamarr.server.support.WriterRace;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Account transfer against itself and against the writers of the Profile and the session. */
@Tag("IntegrationTest")
@DisplayName("Account Removal Lock Order Integration Tests")
class AccountRemovalLockOrderIT extends AbstractIntegrationTest {

  @Autowired private AccountLifecycleService accountLifecycle;
  @Autowired private SessionContextService sessionContext;
  @Autowired private LanguagePreferenceService languagePreferences;
  @Autowired private AuthSessionRepository sessions;
  @Autowired private UserAccountRepository accounts;
  @Autowired private ProfileHouseholdShareRepository shares;
  @Autowired private DeviceRegistrationRepository registrations;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcTemplate jdbc;

  private TestIdentity administrator;
  private TestIdentity resident;
  private TestIdentity leaver;

  @BeforeEach
  void createHouseholds() {
    administrator = authTestSupport.createAdminIdentity();
    resident = authTestSupport.createIdentity();
    leaver = authTestSupport.createHouseholdMemberIdentity(resident);
  }

  @AfterEach
  void deleteHouseholds() {
    authTestSupport.deleteIdentity(resident);
    authTestSupport.deleteIdentity(administrator);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SourceHouseholdAccess.class)
  @DisplayName("Should transfer an Account when it selects a housemate's Profile first")
  void shouldTransferAccountWhenItSelectsHousematesProfileFirst(SourceHouseholdAccess access)
      throws Exception {
    var ended =
        race(
            guardOf(resident),
            () -> select(leaver, resident.profile().getId()),
            transferOf(leaver, access));

    ended.first().get();
    ended.second().get();
    assertThat(storedAccountOf(leaver).getHouseholdId())
        .isEqualTo(administrator.household().getId());
    assertThat(storedSessionOf(leaver).getSelectedProfileId())
        .isEqualTo(access == SourceHouseholdAccess.END ? null : resident.profile().getId());
  }

  @Test
  @DisplayName(
      "Should refuse a selection in the old Household when the Account's transfer came first")
  void shouldRefuseSelectionInOldHouseholdWhenAccountsTransferCameFirst() throws Exception {
    var registration = registrationAuthorizedBy(leaver);
    try {
      var ended =
          race(
              rowOf("device_registration", registration.getId()),
              transferOf(leaver, SourceHouseholdAccess.END),
              () -> select(leaver, resident.profile().getId()));

      ended.first().get();
      assertFailedWith(ended.second(), ProfileAccessDeniedException.class);
      assertThat(storedSessionOf(leaver).getContextHouseholdId()).isNull();
    } finally {
      registrations.deleteById(registration.getId());
    }
  }

  @Test
  @DisplayName("Should transfer two Accounts when each has selected the other's Profile")
  void shouldTransferTwoAccountsWhenEachHasSelectedTheOthersProfile() throws Exception {
    var other = authTestSupport.createHouseholdMemberIdentity(resident);
    var otherDestination = authTestSupport.createIdentity();
    select(leaver, resident.profile().getId());
    var laterSession =
        authTestSupport.signInAgain(leaver.toBuilder().profile(other.profile()).build());
    select(other, leaver.profile().getId());
    try {
      var ended =
          race(
              rowOf("auth_session", leaver.session().getId()),
              transferOf(leaver, SourceHouseholdAccess.END),
              transferTo(otherDestination, other));

      ended.first().get();
      ended.second().get();
      assertThat(storedAccountOf(leaver).getHouseholdId())
          .isEqualTo(administrator.household().getId());
      assertThat(storedAccountOf(other).getHouseholdId())
          .isEqualTo(otherDestination.household().getId());
      assertThat(storedSessionOf(laterSession).getSelectedProfileId()).isNull();
      assertThat(storedSessionOf(other).getSelectedProfileId()).isNull();
    } finally {
      authTestSupport.deleteIdentity(otherDestination);
    }
  }

  @Test
  @DisplayName(
      "Should save a language override when the Profile's Account transfers at the same time")
  void shouldSaveLanguageOverrideWhenProfilesAccountTransfersAtTheSameTime() throws Exception {
    var movie = savedMovie();

    var ended =
        race(
            rowOf("profile", leaver.profile().getId()),
            transferOf(leaver, SourceHouseholdAccess.KEEP_AS_VISITOR),
            () -> overrideAudioLanguage(leaver, movie));

    ended.first().get();
    assertThat(ended.second().get()).isEqualTo(movie.getId());
  }

  private <A, B> WriterRace.Ended<A, B> race(
      RowLockTarget heldRow, Callable<A> first, Callable<B> second) throws Exception {
    return WriterRace.<A, B>builder()
        .jdbc(jdbc)
        .heldRow(heldRow)
        .first(first)
        .second(second)
        .build()
        .run();
  }

  private UUID select(TestIdentity identity, UUID profileId) {
    sessionContext.saveProfileSelection(authTestSupport.identityOf(identity), profileId);
    return profileId;
  }

  private Callable<UserAccount> transferOf(TestIdentity identity, SourceHouseholdAccess access) {
    return () ->
        accepted(
            transfer(
                transferBuilder(identity)
                    .destinationHouseholdId(administrator.household().getId())
                    .sourceHouseholdAccess(access)
                    .build()));
  }

  private Callable<UserAccount> transferTo(TestIdentity destination, TestIdentity identity) {
    return () -> accepted(tryTransfer(identity, destination));
  }

  private Outcome<UserAccount, TransferRejections.TransferAccount> tryTransfer(
      TestIdentity identity, TestIdentity destination) {
    return transfer(
        transferBuilder(identity)
            .destinationHouseholdId(destination.household().getId())
            .sourceHouseholdAccess(SourceHouseholdAccess.END)
            .build());
  }

  private static TransferAccountCommand.TransferAccountCommandBuilder transferBuilder(
      TestIdentity identity) {
    return TransferAccountCommand.builder()
        .accountId(identity.account().getId())
        .reason("relocated");
  }

  private Outcome<UserAccount, TransferRejections.TransferAccount> transfer(
      TransferAccountCommand command) {
    return accountLifecycle.transferAccount(
        authTestSupport.freshIdentityOf(administrator), command);
  }

  private UUID overrideAudioLanguage(TestIdentity identity, Movie movie) {
    var change =
        LanguageOverrideChange.builder()
            .audioLanguage(OverrideFieldChange.replaceWith(Optional.of(Language.JA)))
            .build();
    return accepted(
            languagePreferences.setLanguageOverride(
                authTestSupport.profileIdentityOf(identity),
                SetLanguageOverrideCommand.builder().itemId(movie.getId()).change(change).build()))
        .getId();
  }

  private Movie savedMovie() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    return movies.saveAndFlush(
        Movie.builder().title("Movie").titleSort("Movie").library(library).build());
  }

  private DeviceRegistration registrationAuthorizedBy(TestIdentity identity) {
    return registrations.saveAndFlush(
        DeviceRegistration.builder()
            .esn(UUID.randomUUID().toString())
            .displayName("Living room TV")
            .householdId(identity.household().getId())
            .authorizingAccountId(identity.account().getId())
            .build());
  }

  private UserAccount storedAccountOf(TestIdentity identity) {
    return accounts.findById(identity.account().getId()).orElseThrow();
  }

  private AuthSession storedSessionOf(TestIdentity identity) {
    return sessions.findById(identity.session().getId()).orElseThrow();
  }

  private static void assertFailedWith(Future<?> writer, Class<? extends Throwable> cause) {
    assertThatThrownBy(writer::get)
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(cause);
  }

  private RowLockTarget guardOf(TestIdentity identity) {
    return rowOf("household_guard", identity.household().getId()).toBuilder()
        .keyColumn("household_id")
        .build();
  }

  private RowLockTarget rowOf(String table, UUID rowId) {
    return RowLockTarget.builder().dataSource(dataSource).table(table).rowId(rowId).build();
  }
}
