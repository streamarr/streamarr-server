package com.streamarr.server.services.authorization.cedar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cedarpolicy.AuthorizationEngine;
import com.cedarpolicy.BasicAuthorizationEngine;
import com.cedarpolicy.model.AuthorizationRequest;
import com.cedarpolicy.model.AuthorizationResponse;
import com.cedarpolicy.model.Context;
import com.cedarpolicy.model.EntityValidationRequest;
import com.cedarpolicy.model.LevelValidationRequest;
import com.cedarpolicy.model.PartialAuthorizationRequest;
import com.cedarpolicy.model.PartialAuthorizationResponse;
import com.cedarpolicy.model.ValidationRequest;
import com.cedarpolicy.model.ValidationResponse;
import com.cedarpolicy.model.entity.Entities;
import com.cedarpolicy.model.entity.Entity;
import com.cedarpolicy.model.exception.AuthException;
import com.cedarpolicy.model.policy.PolicySet;
import com.cedarpolicy.value.PrimBool;
import com.cedarpolicy.value.PrimString;
import com.streamarr.server.domain.auth.ProfileKind;
import com.streamarr.server.domain.auth.ProfilePolicySnapshot;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeUserAccountRepository;
import com.streamarr.server.fixtures.AccountFixture;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.SecurityContextAuthorizationService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Cedar Authorization Decider Tests")
class CedarAuthorizationDeciderTest {

  private static final AuthorizationEngine ENGINE = new BasicAuthorizationEngine();
  private static final CedarPolicyBundle BUNDLE =
      new CedarPolicyBundle(ENGINE, new PathMatchingResourcePatternResolver());

  private static final Duration THREAD_BOUND = Duration.ofSeconds(30);

  private final FakeUserAccountRepository accounts = new FakeUserAccountRepository();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final CedarAuthorizationDecider decider =
      decider(ENGINE, new LivePrincipalAuthorityContributor(accounts));
  private final AuthorizationService authorizationService =
      new SecurityContextAuthorizationService(decider, accounts);

  static Stream<Arguments> libraryAdministrationIntents() {
    var libraryId = UUID.randomUUID();
    return Stream.of(
        Arguments.of(new Intent.AddLibrary()),
        Arguments.of(new Intent.RemoveLibrary(libraryId)),
        Arguments.of(new Intent.ScanLibrary(libraryId)),
        Arguments.of(new Intent.RefreshLibrary(libraryId)),
        Arguments.of(new Intent.StopLibraryScan(libraryId)),
        Arguments.of(new Intent.StopLibraryRefresh(libraryId)),
        Arguments.of(new Intent.ViewLibraryAdministration()));
  }

  @ParameterizedTest
  @MethodSource("libraryAdministrationIntents")
  @DisplayName(
      "Should allow library administration through the facade when the live row is an enabled ServerAdmin")
  void shouldAllowLibraryAdministrationThroughFacadeWhenLiveRowIsEnabledServerAdmin(
      Intent.UnitIntent intent) {
    var identity = identityFor(liveAccount(true, true));

    assertThat(authorizationService.requireAllowed(identity, intent))
        .isEqualTo(AuthorizationUnit.INSTANCE);
  }

  @ParameterizedTest
  @MethodSource("libraryAdministrationIntents")
  @DisplayName(
      "Should deny library administration through the facade when the live row is not a ServerAdmin")
  void shouldDenyLibraryAdministrationThroughFacadeWhenLiveRowIsNotServerAdmin(
      Intent.UnitIntent intent) {
    var identity = identityFor(liveAccount(false, true));

    assertThatThrownBy(() -> authorizationService.requireAllowed(identity, intent))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessage("Not allowed.");
  }

  @Test
  @DisplayName("Should deny when the live ServerAdmin is disabled")
  void shouldDenyWhenLiveServerAdminIsDisabled() {
    var identity = identityFor(liveAccount(true, false));

    assertThat(decider.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Denied<>(Decision.DenialReason.POLICY));
  }

  @ParameterizedTest
  @MethodSource("libraryAdministrationIntents")
  @DisplayName(
      "Should deny library administration when the enabled ServerAdmin's session is device-bound")
  void shouldDenyLibraryAdministrationWhenEnabledServerAdminsSessionIsDeviceBound(
      Intent.UnitIntent intent) {
    var identity =
        AuthenticatedIdentityFixture.profileScopedBuilder()
            .accountId(liveAccount(true, true))
            .registrationId(Optional.of(UUID.randomUUID()))
            .build();

    assertThat(decider.decide(identity, intent))
        .isEqualTo(new Decision.Denied<>(Decision.DenialReason.POLICY));
  }

  @ParameterizedTest
  @MethodSource("libraryAdministrationIntents")
  @DisplayName("Should deny library administration when the ServerAdmin is disabled")
  void shouldDenyLibraryAdministrationWhenServerAdminIsDisabled(Intent.UnitIntent intent) {
    var identity = identityFor(liveAccount(true, false));

    assertThat(decider.decide(identity, intent))
        .isEqualTo(new Decision.Denied<>(Decision.DenialReason.POLICY));
  }

  @Test
  @DisplayName(
      "Should decide each read on the live row as it would alone when reads are decided in a batch")
  void shouldDecideEachReadOnLiveRowAsItWouldAloneWhenReadsAreDecidedInBatch() {
    var serverAdmin = identityFor(liveAccount(true, true));
    var disabled = identityFor(liveAccount(true, false));
    var unknown = identityFor(UUID.randomUUID());
    var reads =
        Set.<Intent.UnitIntent>of(
            new Intent.ViewLibraryAdministration(), new Intent.ViewHouseholds());

    assertThat(decider.decideEach(serverAdmin, reads))
        .containsOnlyKeys(reads)
        .allSatisfy((_, decision) ->
            assertThat(decision).isEqualTo(new Decision.Allowed<>(AuthorizationUnit.INSTANCE)));
    assertThat(List.of(decider.decideEach(disabled, reads), decider.decideEach(unknown, reads)))
        .hasSize(2)
        .allSatisfy(decisions ->
            assertThat(decisions.values())
                .hasSize(2)
                .containsOnly(new Decision.Denied<>(Decision.DenialReason.POLICY)));
    assertThat(failClosedCount()).isZero();
  }

  @Test
  @DisplayName("Should fail every intent of a batch closed once when a write is among them")
  void shouldFailEveryIntentOfBatchClosedOnceWhenWriteIsAmongThem() {
    var identity = identityFor(liveAccount(true, true));
    var batch =
        Set.<Intent.UnitIntent>of(new Intent.ViewLibraryAdministration(), new Intent.AddLibrary());

    assertThat(decider.decideEach(identity, batch))
        .containsOnlyKeys(batch)
        .allSatisfy((_, decision) ->
            assertThat(decision)
                .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE)));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should deny when no authority facts exist for the Account")
  void shouldDenyWhenNoAuthorityFactsExistForAccount() {
    var identity = identityFor(UUID.randomUUID());

    assertThat(decider.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Denied<>(Decision.DenialReason.POLICY));
    assertThat(failClosedCount()).isZero();
  }

  @Test
  @DisplayName("Should fail closed when the slice does not conform to the schema")
  void shouldFailClosedWhenSliceDoesNotConformToSchema() {
    var malformed =
        decider(
            ENGINE,
            contributor(slice ->
                slice.principalAttribute(
                    LivePrincipalAuthorityContributor.ENABLED, new PrimString("yes"))));
    var identity = identityFor(liveAccount(true, true));

    assertThat(malformed.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    assertThat(failClosedCount(Decision.FailureCause.INVALID_SLICE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when a fact has a name that the schema does not know")
  void shouldFailClosedWhenFactHasNameThatSchemaDoesNotKnow() {
    var misnamed =
        decider(
            ENGINE, contributor(slice -> slice.principalAttribute("enable", new PrimBool(true))));
    var identity = identityFor(liveAccount(true, true));

    assertThat(misnamed.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    assertThat(failClosedCount(Decision.FailureCause.INVALID_SLICE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should name the facts as the cause when the facts and the request are both invalid")
  void shouldNameFactsAsCauseWhenFactsAndRequestAreBothInvalid() {
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            decider(engineWithUnknownContext(), malformedFacts())
                .decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    assertThat(failClosedCount()).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed once when the facts of a step-up action are invalid")
  void shouldFailClosedOnceWhenFactsOfStepUpActionAreInvalid() {
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            decider(ENGINE, malformedFacts())
                .decide(identity, new Intent.GrantServerAdmin(UUID.randomUUID())))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE));
    assertThat(failClosedCount()).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail each read of a batch closed when its facts are invalid")
  void shouldFailEachReadOfBatchClosedWhenItsFactsAreInvalid() {
    var identity = identityFor(liveAccount(true, true));
    var reads =
        Set.<Intent.UnitIntent>of(
            new Intent.ViewLibraryAdministration(), new Intent.ViewHouseholds());

    assertThat(decider(ENGINE, malformedFacts()).decideEach(identity, reads))
        .containsOnlyKeys(reads)
        .allSatisfy((_, decision) ->
            assertThat(decision)
                .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_SLICE)));
    assertThat(failClosedCount(Decision.FailureCause.INVALID_SLICE)).isEqualTo(2.0);
  }

  @Test
  @DisplayName("Should fail closed when Cedar refuses to decide and the cause cannot be found")
  void shouldFailClosedWhenCedarRefusesToDecideAndCauseCannotBeFound() {
    var identity = identityFor(liveAccount(true, true));
    var unableToValidateFacts = new ParsedOnceEngine();

    assertThat(
            decider(unableToValidateFacts, malformedFacts())
                .decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount()).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should decide without parsing the schema or the policies again when the facts are valid")
  void shouldDecideWithoutParsingSchemaOrPoliciesAgainWhenFactsAreValid() {
    var parsedOnce =
        decider(new ParsedOnceEngine(), new LivePrincipalAuthorityContributor(accounts));
    var serverAdmin = identityFor(liveAccount(true, true));
    var read = new Intent.ViewHouseholds();

    assertThat(parsedOnce.decide(serverAdmin, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Allowed<>(AuthorizationUnit.INSTANCE));
    assertThat(parsedOnce.decide(identityFor(liveAccount(false, true)), new Intent.AddLibrary()))
        .isEqualTo(new Decision.Denied<>(Decision.DenialReason.POLICY));
    assertThat(parsedOnce.decideEach(serverAdmin, Set.of(read)))
        .containsExactly(Map.entry(read, new Decision.Allowed<>(AuthorizationUnit.INSTANCE)));
  }

  @Test
  @DisplayName("Should give each thread its own answer when many threads decide at the same time")
  void shouldGiveEachThreadItsOwnAnswerWhenManyThreadsDecideAtSameTime() throws Exception {
    var callers =
        List.of(
            new Caller(
                identityFor(liveAccount(true, true)),
                new Intent.AddLibrary(),
                new Decision.Allowed<>(AuthorizationUnit.INSTANCE)),
            new Caller(
                identityFor(liveAccount(false, true)),
                new Intent.AddLibrary(),
                new Decision.Denied<>(Decision.DenialReason.POLICY)),
            new Caller(
                identityFor(liveAccount(true, true)),
                new Intent.GrantServerAdmin(UUID.randomUUID()),
                new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED)));
    var threadsPerCaller = 16;
    var allReady = new CyclicBarrier(callers.size() * threadsPerCaller);
    var deciding = new HashMap<BoundedTask<Set<Decision<AuthorizationUnit>>>, Caller>();

    try {
      // Neighboring threads expect different answers, so that a mixed-up answer shows on few cores.
      for (var thread = 0; thread < threadsPerCaller; thread++) {
        for (var caller : callers) {
          deciding.put(BoundedTask.start(() -> decideRepeatedly(caller, allReady)), caller);
        }
      }

      for (var decided : deciding.entrySet()) {
        assertThat(decided.getKey().await(THREAD_BOUND))
            .as("answers to %s", decided.getValue())
            .containsExactly(decided.getValue().expected());
      }
    } finally {
      deciding.keySet().forEach(BoundedTask::close);
    }

    assertThat(failClosedCount()).isZero();
  }

  @Test
  @DisplayName("Should fail closed when the request does not conform to the schema")
  void shouldFailClosedWhenRequestDoesNotConformToSchema() {
    var badContext =
        new RewritingEngine(
            ENGINE,
            request ->
                new AuthorizationRequest(
                    request.principalEUID,
                    request.actionEUID,
                    request.resourceEUID,
                    new Context(Map.of("unknownKey", new PrimBool(true))),
                    request.schema,
                    request.enableRequestValidation));
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            decider(badContext, new LivePrincipalAuthorityContributor(accounts))
                .decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_REQUEST));
    assertThat(failClosedCount(Decision.FailureCause.INVALID_REQUEST)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when the action does not apply to the type of the resource")
  void shouldFailClosedWhenActionDoesNotApplyToTypeOfResource() {
    var wrongResource =
        new RewritingEngine(
            ENGINE,
            request ->
                new AuthorizationRequest(
                    request.principalEUID,
                    request.actionEUID,
                    CedarIds.household(UUID.randomUUID()),
                    request.context,
                    request.schema,
                    request.enableRequestValidation));
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            decider(wrongResource, new LivePrincipalAuthorityContributor(accounts))
                .decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.INVALID_REQUEST));
    assertThat(failClosedCount(Decision.FailureCause.INVALID_REQUEST)).isEqualTo(1.0);
  }

  @Test
  @DisplayName(
      "Should fail closed when parsed policies allow but one of them could not be evaluated")
  void shouldFailClosedWhenParsedPoliciesAllowButOneOfThemCouldNotBeEvaluated() throws Exception {
    var erroringPolicies =
        PolicySet.parsePolicies(
            """
            @id("permit-everything")
            permit (principal, action, resource);
            @id("erroring-forbid")
            forbid (principal, action, resource) when { principal.serverAdmin == false };
            """);
    erroringPolicies.cache();
    var engine = new RewritingEngine(new ParsedOnceEngine(), Function.identity(), erroringPolicies);
    var identity = identityFor(liveAccount(true, true));

    assertThat(decider(engine, contributor(_ -> {})).decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.EVALUATION_ERROR));
    assertThat(failClosedCount(Decision.FailureCause.EVALUATION_ERROR)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when evaluation reports a diagnostic even though it also allows")
  void shouldFailClosedWhenEvaluationReportsDiagnosticEvenThoughItAlsoAllows() throws Exception {
    var erroringPolicies =
        PolicySet.parsePolicies(
            """
            @id("permit-everything")
            permit (principal, action, resource);
            @id("erroring-forbid")
            forbid (principal, action, resource) when { principal.serverAdmin == false };
            """);
    var engine = new RewritingEngine(ENGINE, Function.identity(), erroringPolicies);
    var identity = identityFor(liveAccount(true, true));
    var noFacts = decider(engine, contributor(_ -> {}));

    assertThat(noFacts.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.EVALUATION_ERROR));
    assertThat(failClosedCount(Decision.FailureCause.EVALUATION_ERROR)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when the intent is null")
  void shouldFailClosedWhenIntentIsNull() {
    var identity = identityFor(UUID.randomUUID());
    Intent.UnitIntent intent = null;

    assertThat(decider.decide(identity, intent))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when the authenticated identity is null")
  void shouldFailClosedWhenAuthenticatedIdentityIsNull() {
    AuthenticatedIdentity identity = null;

    assertThat(decider.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when the policy-change intent is null")
  void shouldFailClosedWhenPolicyChangeIntentIsNull() {
    var identity = identityFor(UUID.randomUUID());
    Intent.ProfilePolicyChange intent = null;

    assertThat(decider.decide(identity, intent))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed without a step-up retry when a group evaluation errors")
  void shouldFailClosedWithoutStepUpRetryWhenGroupEvaluationErrors() throws Exception {
    var erroringPolicies =
        PolicySet.parsePolicies(
            """
            @id("erroring-forbid")
             forbid (principal, action, resource) when { principal.serverAdmin == false };
            """);
    var engine = new RewritingEngine(ENGINE, Function.identity(), erroringPolicies);
    var identity = identityFor(liveAccount(true, true));
    var noFacts = decider(engine, contributor(_ -> {}));

    assertThat(noFacts.decide(identity, new Intent.GrantServerAdmin(UUID.randomUUID())))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.EVALUATION_ERROR));
  }

  @Test
  @DisplayName("Should fail closed when a contributor throws")
  void shouldFailClosedWhenContributorThrows() {
    var failing =
        decider(
            ENGINE,
            contributor(_ -> {
              throw new IllegalStateException("database unavailable");
            }));
    var identity = identityFor(liveAccount(true, true));

    assertThat(failing.decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when policy-change planning throws")
  void shouldFailClosedWhenPolicyChangePlanningThrows() {
    var unavailableProfiles =
        new FakeProfileRepository() {
          @Override
          public Optional<ProfilePolicySnapshot> lockPolicyById(UUID profileId) {
            throw new IllegalStateException("database unavailable");
          }
        };
    var failing =
        new CedarAuthorizationDecider(
            ENGINE,
            BUNDLE,
            new SliceAssembler(
                ContributorStubs.allWith(new LivePrincipalAuthorityContributor(accounts))),
            new IntentPlanner(new ProfilePolicyPlanner(unavailableProfiles)),
            ContributorStubs.systemClockFreshness(),
            meters);
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            failing.decide(
                identity, new Intent.ChangeProfileKind(UUID.randomUUID(), ProfileKind.ADULT)))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  @Test
  @DisplayName("Should fail closed when the engine throws")
  void shouldFailClosedWhenEngineThrows() {
    var throwing =
        new RewritingEngine(
            ENGINE,
            _ -> {
              throw new IllegalStateException("native bridge lost");
            });
    var identity = identityFor(liveAccount(true, true));

    assertThat(
            decider(throwing, new LivePrincipalAuthorityContributor(accounts))
                .decide(identity, new Intent.AddLibrary()))
        .isEqualTo(new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));
    assertThat(failClosedCount(Decision.FailureCause.ENGINE_FAILURE)).isEqualTo(1.0);
  }

  private Set<Decision<AuthorizationUnit>> decideRepeatedly(Caller caller, CyclicBarrier allReady)
      throws Exception {
    allReady.await(THREAD_BOUND.toSeconds(), TimeUnit.SECONDS);
    return IntStream.range(0, 50)
        .mapToObj(_ -> authorizationService.decide(caller.identity(), caller.intent()))
        .collect(Collectors.toSet());
  }

  private CedarAuthorizationDecider decider(
      AuthorizationEngine engine, FactContributor contributor) {
    return new CedarAuthorizationDecider(
        engine,
        BUNDLE,
        new SliceAssembler(ContributorStubs.allWith(contributor)),
        new IntentPlanner(new ProfilePolicyPlanner(new FakeProfileRepository())),
        ContributorStubs.systemClockFreshness(),
        meters);
  }

  private static FactContributor malformedFacts() {
    return contributor(slice ->
        slice.principalAttribute(LivePrincipalAuthorityContributor.ENABLED, new PrimString("yes")));
  }

  private static AuthorizationEngine engineWithUnknownContext() {
    return new RewritingEngine(
        ENGINE,
        request ->
            new AuthorizationRequest(
                request.principalEUID,
                request.actionEUID,
                request.resourceEUID,
                new Context(Map.of("unknownKey", new PrimBool(true))),
                request.schema,
                request.enableRequestValidation));
  }

  private static FactContributor contributor(Consumer<EntitySlice> contribution) {
    return new FactContributor() {
      @Override
      public FactRequirement provides() {
        return FactRequirement.LIVE_PRINCIPAL_AUTHORITY;
      }

      @Override
      public void contribute(
          AuthenticatedIdentity identity, AuthorizationCheck check, EntitySlice slice) {
        contribution.accept(slice);
      }
    };
  }

  private UUID liveAccount(boolean serverAdmin, boolean enabled) {
    return accounts
        .save(
            AccountFixture.defaultAccountBuilder()
                .serverAdmin(serverAdmin)
                .enabled(enabled)
                .build())
        .getId();
  }

  private static AuthenticatedIdentity identityFor(UUID accountId) {
    return AuthenticatedIdentityFixture.profileScopedBuilder().accountId(accountId).build();
  }

  private double failClosedCount() {
    return meters.find(CedarAuthorizationDecider.FAIL_CLOSED_METRIC).counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }

  private double failClosedCount(Decision.FailureCause cause) {
    return meters
        .counter(CedarAuthorizationDecider.FAIL_CLOSED_METRIC, "cause", cause.name())
        .count();
  }

  /** Someone who asks for a decision, and the answer that only they should get. */
  private record Caller(
      AuthenticatedIdentity identity,
      Intent.UnitIntent intent,
      Decision<AuthorizationUnit> expected) {}

  /** Delegates to the real engine but lets a test rewrite the request or swap the policy set. */
  private static final class RewritingEngine implements AuthorizationEngine {

    private final AuthorizationEngine delegate;
    private final Function<AuthorizationRequest, AuthorizationRequest> rewrite;
    private final PolicySet policyOverride;

    private RewritingEngine(
        AuthorizationEngine delegate,
        Function<AuthorizationRequest, AuthorizationRequest> rewrite) {
      this(delegate, rewrite, null);
    }

    private RewritingEngine(
        AuthorizationEngine delegate,
        Function<AuthorizationRequest, AuthorizationRequest> rewrite,
        PolicySet policyOverride) {
      this.delegate = delegate;
      this.rewrite = rewrite;
      this.policyOverride = policyOverride;
    }

    @Override
    public AuthorizationResponse isAuthorized(
        AuthorizationRequest request, PolicySet policySet, Set<Entity> entities)
        throws AuthException {
      return delegate.isAuthorized(rewrite.apply(request), policies(policySet), entities);
    }

    @Override
    public AuthorizationResponse isAuthorized(
        AuthorizationRequest request, PolicySet policySet, Entities entities) throws AuthException {
      return delegate.isAuthorized(rewrite.apply(request), policies(policySet), entities);
    }

    @Override
    public PartialAuthorizationResponse isAuthorizedPartial(
        PartialAuthorizationRequest request, PolicySet policySet, Set<Entity> entities)
        throws AuthException {
      return delegate.isAuthorizedPartial(request, policySet, entities);
    }

    @Override
    public PartialAuthorizationResponse isAuthorizedPartial(
        PartialAuthorizationRequest request, PolicySet policySet, Entities entities)
        throws AuthException {
      return delegate.isAuthorizedPartial(request, policySet, entities);
    }

    @Override
    public ValidationResponse validate(ValidationRequest request) throws AuthException {
      return delegate.validate(request);
    }

    @Override
    public ValidationResponse validateWithLevel(LevelValidationRequest request)
        throws AuthException {
      return delegate.validateWithLevel(request);
    }

    @Override
    public void validateEntities(EntityValidationRequest request) throws AuthException {
      delegate.validateEntities(request);
    }

    private PolicySet policies(PolicySet requested) {
      return policyOverride == null ? requested : policyOverride;
    }
  }
}
