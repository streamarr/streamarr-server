package com.streamarr.server.services.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.config.security.PasswordEncoderConfig;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.SecurityAuditEntry;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.exceptions.InvalidEmailAddressException;
import com.streamarr.server.exceptions.SetupAlreadyCompletedException;
import com.streamarr.server.fakes.FakeHouseholdRepository;
import com.streamarr.server.fakes.FakeProfileHouseholdShareRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeSecurityAuditEventRepository;
import com.streamarr.server.fakes.FakeServerBootstrapRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fakes.FakeWatchHistoryRepository;
import com.streamarr.server.fixtures.SessionProgressFixture;
import com.streamarr.server.properties.Argon2Properties;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;

@Tag("UnitTest")
@DisplayName("Setup Service Tests")
class SetupServiceTest {

  private static final UUID PLACEHOLDER_PROFILE_ID =
      UUID.fromString("00000000-0000-0000-0000-000000000001");

  private final FakeProfileHouseholdShareRepository shareRepository =
      new FakeProfileHouseholdShareRepository();
  private final FakeUserAccountRepository userAccountRepository =
      new FakeUserAccountRepository(shareRepository);
  private final FakeHouseholdRepository householdRepository = new FakeHouseholdRepository();
  private final FakeProfileRepository profileRepository =
      new FakeProfileRepository(shareRepository);
  private final FakeServerBootstrapRepository bootstrapRepository =
      new FakeServerBootstrapRepository();
  private final FakeSessionProgressRepository sessionProgressRepository =
      new FakeSessionProgressRepository();
  private final FakeWatchHistoryRepository watchHistoryRepository =
      new FakeWatchHistoryRepository();
  private final CountingPasswordEncoder passwordEncoder =
      new CountingPasswordEncoder(
          new PasswordEncoderConfig()
              .passwordEncoder(
                  Argon2Properties.builder().memoryKib(4096).iterations(1).parallelism(1).build()));

  private final FakeSecurityAuditEventRepository audit = new FakeSecurityAuditEventRepository();
  private final OpaqueOneTimeCodes codes = new OpaqueOneTimeCodes();
  private final SetupService setupService =
      new SetupService(
          userAccountRepository,
          householdRepository,
          profileRepository,
          shareRepository,
          bootstrapRepository,
          sessionProgressRepository,
          watchHistoryRepository,
          new RecoveryCodeIssuer(userAccountRepository, audit, codes),
          passwordEncoder);

  @Test
  @DisplayName("Should create admin household and profile when bootstrap unclaimed")
  void shouldCreateAdminHouseholdAndProfileWhenBootstrapUnclaimed() {
    sessionProgressRepository.save(
        SessionProgressFixture.progressBuilder(PLACEHOLDER_PROFILE_ID, UUID.randomUUID())
            .durationSeconds(3600)
            .build());
    watchHistoryRepository.save(
        WatchHistory.builder()
            .profileId(PLACEHOLDER_PROFILE_ID)
            .collectableId(UUID.randomUUID())
            .watchedAt(Instant.now())
            .durationSeconds(7200)
            .build());

    var result = setupService.setup(defaultCommandBuilder().build());

    var admin = userAccountRepository.findById(result.admin().getId()).orElseThrow();
    assertThat(admin.isServerAdmin()).isTrue();
    assertThat(admin.getHouseholdRole()).isEqualTo(HouseholdRole.ADMIN);
    assertThat(admin.isEnabled()).isTrue();
    assertThat(admin.getEmail()).isEqualTo("admin@example.com");
    assertThat(admin.getPasswordHash()).startsWith("{argon2id}");

    var household = householdRepository.findById(result.household().getId()).orElseThrow();
    assertThat(household.getName()).isEqualTo("Home");
    assertThat(household.getDefaultRatingRegion()).isEqualTo("US");

    assertThat(admin.getHouseholdId()).isEqualTo(household.getId());

    var profile = profileRepository.findById(result.profile().getId()).orElseThrow();
    assertThat(profile.getHouseholdId()).isEqualTo(household.getId());
    assertThat(profile.getName()).isEqualTo("Andrew");
    assertThat(profile.isRestricted()).isFalse();
    assertThat(admin.getPersonalProfileId()).isEqualTo(profile.getId());

    // The structural share: the Personal Profile is available in the Account's own Household.
    assertThat(shareRepository.findAll())
        .singleElement()
        .satisfies(share -> {
          assertThat(share.getProfileId()).isEqualTo(profile.getId());
          assertThat(share.getHouseholdId()).isEqualTo(household.getId());
          assertThat(share.isStructural()).isTrue();
        });
    assertThat(userAccountRepository.mayUseHousehold(admin.getId(), household.getId())).isTrue();

    assertThat(sessionProgressRepository.findAll())
        .allSatisfy(progress -> assertThat(progress.getProfileId()).isEqualTo(profile.getId()));
    assertThat(watchHistoryRepository.findAll())
        .allSatisfy(history -> assertThat(history.getProfileId()).isEqualTo(profile.getId()));
  }

  @Test
  @DisplayName("Should keep other profiles watch rows when setup remaps placeholder rows")
  void shouldKeepOtherProfilesWatchRowsWhenSetupRemapsPlaceholderRows() {
    var otherProfileId = UUID.randomUUID();
    sessionProgressRepository.save(
        SessionProgressFixture.progressBuilder(otherProfileId, UUID.randomUUID())
            .durationSeconds(1800)
            .build());
    watchHistoryRepository.save(
        WatchHistory.builder()
            .profileId(otherProfileId)
            .collectableId(UUID.randomUUID())
            .watchedAt(Instant.now())
            .durationSeconds(2400)
            .build());

    setupService.setup(defaultCommandBuilder().build());

    assertThat(sessionProgressRepository.findAll())
        .allSatisfy(progress -> assertThat(progress.getProfileId()).isEqualTo(otherProfileId));
    assertThat(watchHistoryRepository.findAll())
        .allSatisfy(history -> assertThat(history.getProfileId()).isEqualTo(otherProfileId));
  }

  @Test
  @DisplayName("Should reject setup when bootstrap claimed")
  void shouldRejectSetupWhenBootstrapClaimed() {
    bootstrapRepository.claim(UUID.randomUUID());

    var command = defaultCommandBuilder().build();

    assertThatThrownBy(() -> setupService.setup(command))
        .isInstanceOf(SetupAlreadyCompletedException.class);
  }

  @Test
  @DisplayName("Should report setup completed when a competing setup already inserted the email")
  void shouldReportSetupCompletedWhenCompetingSetupAlreadyInsertedTheEmail() {
    userAccountRepository.save(
        UserAccount.builder()
            .email("admin@example.com")
            .displayName("Competing Setup Winner")
            .passwordHash("{argon2id}competing")
            .serverAdmin(true)
            .householdId(UUID.randomUUID())
            .personalProfileId(UUID.randomUUID())
            .enabled(true)
            .build());
    var command = defaultCommandBuilder().build();

    assertThatThrownBy(() -> setupService.setup(command))
        .isInstanceOf(SetupAlreadyCompletedException.class);
  }

  @Test
  @DisplayName("Should surface integrity violation when constraint is not the admin email")
  void shouldSurfaceIntegrityViolationWhenConstraintIsNotTheAdminEmail() {
    var message = "duplicate key value violates unique constraint \"uq_other_constraint\"";
    var foreignViolation =
        new DataIntegrityViolationException(
            message,
            new ConstraintViolationException(
                message, new SQLException(message, "23505"), "uq_other_constraint"));
    var throwingRepository =
        new FakeUserAccountRepository() {
          @Override
          public <S extends UserAccount> S saveAndFlush(S entity) {
            throw foreignViolation;
          }
        };
    var service =
        new SetupService(
            throwingRepository,
            householdRepository,
            profileRepository,
            shareRepository,
            bootstrapRepository,
            sessionProgressRepository,
            watchHistoryRepository,
            new RecoveryCodeIssuer(
                userAccountRepository,
                new FakeSecurityAuditEventRepository(),
                new OpaqueOneTimeCodes()),
            passwordEncoder);

    var command = defaultCommandBuilder().build();

    assertThatThrownBy(() -> service.setup(command)).isSameAs(foreignViolation);
  }

  @Test
  @DisplayName("Should skip password encoding when bootstrap already claimed")
  void shouldSkipPasswordEncodingWhenBootstrapAlreadyClaimed() {
    bootstrapRepository.claim(UUID.randomUUID());

    var command = defaultCommandBuilder().build();

    assertThatThrownBy(() -> setupService.setup(command))
        .isInstanceOf(SetupAlreadyCompletedException.class);
    assertThat(passwordEncoder.encodeInvocations()).isZero();
  }

  @ParameterizedTest(name = "Should reject \"{0}\" as the admin email")
  @ValueSource(strings = {" ", "admin", "admin@example"})
  @DisplayName("Should reject setup when the admin email is not shaped like an address")
  void shouldRejectSetupWhenAdminEmailIsNotShapedLikeAnAddress(String email) {
    var command = defaultCommandBuilder().email(email).build();

    assertThatThrownBy(() -> setupService.setup(command))
        .isInstanceOf(InvalidEmailAddressException.class);
    assertThat(bootstrapRepository.isClaimed()).isFalse();
    assertThat(passwordEncoder.encodeInvocations()).isZero();
  }

  @Test
  @DisplayName("Should store the stripped admin email when setup succeeds")
  void shouldStoreStrippedAdminEmailWhenSetupSucceeds() {
    var result = setupService.setup(defaultCommandBuilder().email(" Admin@Example.com\n").build());

    assertThat(result.admin().getEmail()).isEqualTo("Admin@Example.com");
    assertThat(userAccountRepository.findByEmailIgnoreCase("admin@example.com"))
        .map(UserAccount::getId)
        .contains(result.admin().getId());
  }

  private SetupCommand.SetupCommandBuilder defaultCommandBuilder() {
    return SetupCommand.builder()
        .email("admin@example.com")
        .displayName("Admin")
        .password("correct horse battery staple")
        .householdName("Home")
        .profileName("Andrew");
  }

  private static final class CountingPasswordEncoder implements PasswordEncoder {

    private final PasswordEncoder delegate;
    private final AtomicInteger encodeInvocations = new AtomicInteger();

    private CountingPasswordEncoder(PasswordEncoder delegate) {
      this.delegate = delegate;
    }

    @Override
    public String encode(CharSequence rawPassword) {
      encodeInvocations.incrementAndGet();
      return delegate.encode(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
      return delegate.matches(rawPassword, encodedPassword);
    }

    @Override
    public boolean upgradeEncoding(String encodedPassword) {
      return delegate.upgradeEncoding(encodedPassword);
    }

    private int encodeInvocations() {
      return encodeInvocations.get();
    }
  }

  @Test
  @DisplayName(
      "Should issue and audit a usable saved code when setup creates the first ServerAdmin")
  void shouldIssueAndAuditUsableSavedCodeWhenSetupCreatesFirstServerAdmin() {
    var result = setupService.setup(defaultCommandBuilder().build());

    var presented = codes.parse(result.recoveryCode()).orElseThrow();
    var saved = userAccountRepository.findRecoveryCode(presented.publicId()).orElseThrow();
    assertThat(saved.accountId()).isEqualTo(result.admin().getId());
    assertThat(codes.matches(presented, saved.digest())).isTrue();
    assertThat(audit.entries())
        .containsExactly(
            SecurityAuditEntry.builder()
                .operation("issueRecoveryCode")
                .actorAccountId(result.admin().getId())
                .resource("accountId", result.admin().getId())
                .build());
  }
}
