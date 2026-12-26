package com.streamarr.server.support;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackTokenGrantFor;
import static com.streamarr.server.jooq.generated.tables.ServerBootstrap.SERVER_BOOTSTRAP;
import static com.streamarr.server.jooq.generated.tables.UserAccount.USER_ACCOUNT;

import com.streamarr.server.config.security.TokenCryptoConfig;
import com.streamarr.server.domain.auth.AuthSession;
import com.streamarr.server.domain.auth.Household;
import com.streamarr.server.domain.auth.HouseholdRole;
import com.streamarr.server.domain.auth.Profile;
import com.streamarr.server.domain.auth.ProfileHouseholdShare;
import com.streamarr.server.domain.auth.ProfileShareStatus;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.properties.AuthTokenProperties;
import com.streamarr.server.repositories.auth.HouseholdRepository;
import com.streamarr.server.repositories.auth.ProfileHouseholdShareRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.ServerBootstrapRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.services.auth.AccessTokenIssuer;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.CreateAuthSessionCommand;
import com.streamarr.server.services.auth.PlaybackTokenIssuer;
import com.streamarr.server.services.auth.RefreshTokenService;
import com.streamarr.server.services.auth.TokenContext;
import com.streamarr.server.services.identity.NewShareCode;
import com.streamarr.server.services.identity.ShareCodeService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.http.HttpHeaders;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates a complete ADR 0024 identity and mints tokens for it, in one transaction, because the
 * deferred invariant triggers check the complete identity at commit.
 */
@RequiredArgsConstructor
public class AuthTestSupport {

  private final String password = UUID.randomUUID().toString();

  private final DSLContext dsl;
  private final UserAccountRepository userAccountRepository;
  private final ServerBootstrapRepository serverBootstrapRepository;
  private final HouseholdRepository householdRepository;
  private final ProfileRepository profileRepository;
  private final ProfileHouseholdShareRepository shareRepository;
  private final RefreshTokenService refreshTokenService;
  private final AccessTokenIssuer accessTokenIssuer;
  private final AccessTokenIssuer expiredTokenIssuer;
  private final JwtDecoder jwtDecoder;
  private final PlaybackTokenIssuer playbackTokenIssuer;
  private final PasswordEncoder passwordEncoder;
  private final TransactionTemplate transactionTemplate;
  private final ShareCodeService shareCodeService;

  private TestIdentity bootstrapAdmin;

  /** Ensures the bootstrap claim and an enabled ServerAdmin exist. Repeated calls are safe. */
  public void claimBootstrap() {
    // Earlier tests may leave a bootstrap claim or enabled ServerAdmin independently. Ensure
    // both exist: the database requires an enabled ServerAdmin while a claim exists.
    if (bootstrapAdmin == null && !hasEnabledServerAdmin()) {
      bootstrapAdmin = createAdminIdentity();
    }

    var adminAccountId = bootstrapAdmin == null ? null : bootstrapAdmin.account().getId();
    transactionTemplate.executeWithoutResult(_ -> serverBootstrapRepository.claim(adminAccountId));
  }

  private boolean hasEnabledServerAdmin() {
    return dsl.fetchExists(
        dsl.selectFrom(USER_ACCOUNT)
            .where(USER_ACCOUNT.SERVER_ADMIN.isTrue().and(USER_ACCOUNT.ENABLED.isTrue())));
  }

  /**
   * Restores the shared database's unclaimed baseline. Call before deleting identities: cleanup can
   * remove the last enabled ServerAdmin, which the database forbids while a claim exists.
   */
  public void unclaimBootstrap() {
    dsl.deleteFrom(SERVER_BOOTSTRAP).execute();
    if (bootstrapAdmin != null) {
      deleteIdentity(bootstrapAdmin);
      bootstrapAdmin = null;
    }
  }

  public TestIdentity createIdentity() {
    return createIdentity(false);
  }

  /** An identity like {@link #createIdentity()} whose Account has the given email address. */
  public TestIdentity createIdentityWithEmail(String email) {
    return transactionTemplate.execute(_ ->
        saveIdentityIn(
            householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build()),
            account -> account.householdRole(HouseholdRole.ADMIN).email(email)));
  }

  /** A ServerAdmin (live row) who is also a HouseholdAdmin of its own Household. */
  public TestIdentity createAdminIdentity() {
    return createIdentity(true);
  }

  /**
   * A HouseholdMember of the given identity's Household, with its own Personal Profile and session.
   * Deleting either identity deletes the whole Household.
   */
  public TestIdentity createHouseholdMemberIdentity(TestIdentity householdOf) {
    return transactionTemplate.execute(_ ->
        saveIdentityIn(
            householdOf.household(), account -> account.householdRole(HouseholdRole.MEMBER)));
  }

  /** The same Account and Profile signed in once more, as on a second device: a new session. */
  public TestIdentity signInAgain(TestIdentity identity) {
    var issued =
        transactionTemplate.execute(_ ->
            refreshTokenService.createSession(
                CreateAuthSessionCommand.builder()
                    .accountId(identity.account().getId())
                    .deviceName("auth-test-support-second-sign-in")
                    .contextHouseholdId(identity.household().getId())
                    .selectedProfileId(identity.profile().getId())
                    .build()));
    return identity.toBuilder()
        .session(issued.session())
        .rawRefreshToken(issued.rawToken())
        .build();
  }

  public String password() {
    return password;
  }

  /**
   * A complete Account (Household, unrestricted Adult Personal Profile, structural share) with no
   * session, customized by the caller. Deleting it again goes through {@link #deleteAccount}.
   */
  public UserAccount createAccount(UnaryOperator<UserAccount.UserAccountBuilder<?, ?>> customize) {
    return transactionTemplate.execute(_ -> {
      var household =
          householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build());
      var profile =
          profileRepository.saveAndFlush(
              ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
      var account =
          userAccountRepository.saveAndFlush(
              customize
                  .apply(
                      AccountFixture.defaultAccountBuilder()
                          .householdId(household.getId())
                          .householdRole(HouseholdRole.ADMIN)
                          .personalProfileId(profile.getId())
                          .passwordHash(passwordEncoder.encode(password)))
                  .build());
      shareRepository.saveAndFlush(
          ProfileHouseholdShare.builder()
              .profileId(profile.getId())
              .householdId(household.getId())
              .status(ProfileShareStatus.ACTIVE)
              .structural(true)
              .build());
      return account;
    });
  }

  public UserAccount createAccount() {
    return createAccount(UnaryOperator.identity());
  }

  /**
   * Deletes an Account's Household and all of its Accounts and Profiles in one transaction. The
   * database permits removing a Household's final Account only when deleting the Household itself.
   * Foreign key cascades delete manager relationships, shares, and coordination rows.
   */
  public void deleteAccount(UUID accountId) {
    transactionTemplate.executeWithoutResult(_ ->
        userAccountRepository
            .findById(accountId)
            .ifPresent(account -> {
              var householdId = account.getHouseholdId();
              userAccountRepository.deleteAll(userAccountRepository.findByHouseholdId(householdId));
              userAccountRepository.flush();
              profileRepository.deleteAll(profileRepository.findByHouseholdId(householdId));
              profileRepository.flush();
              householdRepository.deleteById(householdId);
            }));
  }

  private TestIdentity createIdentity(boolean serverAdmin) {
    return transactionTemplate.execute(_ ->
        saveIdentityIn(
            householdRepository.saveAndFlush(HouseholdFixture.defaultHouseholdBuilder().build()),
            account -> account.serverAdmin(serverAdmin).householdRole(HouseholdRole.ADMIN)));
  }

  // Saves a Personal Profile, its structural share, an Account and a session in the household, in
  // the caller's transaction.
  private TestIdentity saveIdentityIn(
      Household household, UnaryOperator<UserAccount.UserAccountBuilder<?, ?>> customize) {
    var profile =
        profileRepository.saveAndFlush(
            ProfileFixture.defaultProfileBuilder().householdId(household.getId()).build());
    var account =
        userAccountRepository.saveAndFlush(
            customize
                .apply(
                    AccountFixture.defaultAccountBuilder()
                        .householdId(household.getId())
                        .personalProfileId(profile.getId())
                        .passwordHash(passwordEncoder.encode(password)))
                .build());
    shareRepository.saveAndFlush(
        ProfileHouseholdShare.builder()
            .profileId(profile.getId())
            .householdId(household.getId())
            .status(ProfileShareStatus.ACTIVE)
            .structural(true)
            .build());

    var issued =
        refreshTokenService.createSession(
            CreateAuthSessionCommand.builder()
                .accountId(account.getId())
                .deviceName("auth-test-support")
                .contextHouseholdId(household.getId())
                .selectedProfileId(profile.getId())
                .build());

    return TestIdentity.builder()
        .account(account)
        .household(household)
        .profile(profile)
        .session(issued.session())
        .rawRefreshToken(issued.rawToken())
        .build();
  }

  /** An Account-scoped token: at the Profile picker of the membership Household. */
  public String accountBearer(TestIdentity identity) {
    return accessTokenIssuer
        .issue(contextBuilder(identity).profileId(Optional.empty()).build())
        .value();
  }

  /**
   * Like {@link #accountBearer}, but recently reauthenticated, and capped by an Account token
   * issued on the same clock, so it stays fresh for a test that moves the clock.
   */
  public String freshAccountBearer(TestIdentity identity) {
    var context = contextBuilder(identity).profileId(Optional.empty()).build();
    var source = accessTokenIssuer.issue(context);
    return accessTokenIssuer.issueReauthenticated(context, source.expiresAt()).value();
  }

  /** The identity a request bearing {@link #accountBearer} resolves to at the service boundary. */
  public AuthenticatedIdentity identityOf(TestIdentity identity) {
    return AuthenticatedIdentity.fromJwt(jwtDecoder.decode(accountBearer(identity)));
  }

  /** The identity a request bearing {@link #profileBearer} resolves to at the service boundary. */
  public AuthenticatedIdentity profileIdentityOf(TestIdentity identity) {
    return AuthenticatedIdentity.fromJwt(jwtDecoder.decode(profileBearer(identity)));
  }

  /** Like {@link #identityOf}, but recently reauthenticated. */
  public AuthenticatedIdentity freshIdentityOf(TestIdentity identity) {
    return AuthenticatedIdentity.fromJwt(jwtDecoder.decode(freshAccountBearer(identity)));
  }

  public String profileBearer(TestIdentity identity) {
    return accessTokenIssuer.issue(contextBuilder(identity).build()).value();
  }

  /** A Profile token whose session has the given Profile selected in the identity's Household. */
  public String profileBearer(TestIdentity identity, Profile selected) {
    return accessTokenIssuer
        .issue(contextBuilder(identity).profileId(Optional.of(selected.getId())).build())
        .value();
  }

  /** The identity a request bearing that Profile token resolves to at the service boundary. */
  public AuthenticatedIdentity profileIdentityOf(TestIdentity identity, Profile selected) {
    return AuthenticatedIdentity.fromJwt(jwtDecoder.decode(profileBearer(identity, selected)));
  }

  /** A Profile token from a session born of a Device registration (ADR 0024 §Devices). */
  public String deviceBoundProfileBearer(TestIdentity identity) {
    var deviceSession = identity.session().toBuilder().registrationId(UUID.randomUUID()).build();
    return accessTokenIssuer.issue(contextBuilder(identity).session(deviceSession).build()).value();
  }

  /** Like {@link #profileIdentityOf(TestIdentity, Profile)}, but bound to a linked Device. */
  public AuthenticatedIdentity deviceBoundIdentityOf(TestIdentity identity, Profile selected) {
    var withSelection = identity.toBuilder().profile(selected).build();
    return AuthenticatedIdentity.fromJwt(
        jwtDecoder.decode(deviceBoundProfileBearer(withSelection)));
  }

  /** A Profile token that expires at the given instant, or earlier at the configured lifetime. */
  public String profileBearerExpiringAt(TestIdentity identity, Instant expiresAt) {
    return accessTokenIssuer.issueDerived(contextBuilder(identity).build(), expiresAt).value();
  }

  public String playbackBearer(TestIdentity identity, UUID streamSessionId) {
    var authenticatedIdentity =
        AuthenticatedIdentity.fromJwt(jwtDecoder.decode(profileBearer(identity)));
    var ownedSession =
        StreamSessionFixture.defaultSessionBuilder()
            .registration(reg(streamSessionId))
            .authority(authenticatedIdentity.playbackAuthority())
            .build();
    return playbackTokenIssuer
        .issue(authenticatedIdentity, playbackTokenGrantFor(ownedSession).build())
        .value();
  }

  /** A well-formed profile token whose lifetime already elapsed — minted on a fixed past clock. */
  public String expiredProfileBearer(TestIdentity identity) {
    return expiredTokenIssuer.issue(contextBuilder(identity).build()).value();
  }

  /**
   * Deletes everything createIdentity made. Delete the Account before its Personal Profile to
   * satisfy the foreign key. Deleting the Household in the same transaction also satisfies the
   * deferred checks for a remaining Account and its Personal Profile's structural share.
   */
  public void deleteIdentity(TestIdentity identity) {
    deleteAccount(identity.account().getId());
  }

  /** A live share code for the HouseholdAdmin's own Household, issued as they would issue it. */
  public String shareCodeFor(TestIdentity householdAdmin) {
    return shareCodeFor(householdAdmin, householdAdmin.household().getId());
  }

  /** A live share code for the Household, issued by an Account that may issue one for it. */
  public String shareCodeFor(TestIdentity issuer, UUID householdId) {
    return shareCodeService
        .issueShareCode(identityOf(issuer), householdId)
        .fold(
            NewShareCode::code,
            rejections -> {
              throw new IllegalStateException("No share code issued: " + rejections);
            });
  }

  public static RequestPostProcessor bearer(String token) {
    return request -> {
      request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
      return request;
    };
  }

  public static RequestPostProcessor remoteAddr(String address) {
    return request -> {
      request.setRemoteAddr(address);
      return request;
    };
  }

  static AccessTokenIssuer expiredIssuer(AuthTokenProperties properties) {
    var cryptoConfig = new TokenCryptoConfig();
    // Rewind past the configured TTL so the minted token is expired even when
    // AUTH_ACCESS_TOKEN_TTL is raised in the environment running the tests.
    var pastClock =
        Clock.fixed(
            Instant.now().minus(properties.accessTokenTtl()).minus(Duration.ofMinutes(5)),
            ZoneOffset.UTC);
    return new AccessTokenIssuer(
        cryptoConfig.jwtEncoder(cryptoConfig.tokenSigningKeys(properties)), properties, pastClock);
  }

  private TokenContext.TokenContextBuilder contextBuilder(TestIdentity identity) {
    return TokenContext.builder()
        .account(identity.account())
        .session(identity.session())
        .contextHouseholdId(identity.household().getId())
        .profileId(Optional.of(identity.profile().getId()));
  }

  @Builder(toBuilder = true)
  public record TestIdentity(
      UserAccount account,
      Household household,
      Profile profile,
      AuthSession session,
      String rawRefreshToken) {}
}
