package com.streamarr.server.services.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeHouseholdRepository;
import com.streamarr.server.fakes.FakeTransactionManager;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.HouseholdFixture;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.mutation.ConstraintViolationTranslator;
import com.streamarr.server.services.mutation.MutationTransactions;
import com.streamarr.server.services.mutation.Outcome;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Household Administration Service Tests")
class HouseholdAdministrationServiceTest {

  private final FakeHouseholdRepository households = new FakeHouseholdRepository();
  private final FakeAuthorizationService authorization =
      new FakeAuthorizationService(AuthenticatedIdentityFixture.accountScopedBuilder().build());

  private final HouseholdAdministrationService service =
      new HouseholdAdministrationService(
          authorization,
          households,
          new MutationTransactions(
              new FakeTransactionManager(), new ConstraintViolationTranslator()));

  @Test
  @DisplayName("Should strip the name when creating a Household")
  void shouldStripNameWhenCreatingHousehold() {
    var outcome = service.createHousehold(authorization.currentIdentity(), "  Beach House  ");

    var created =
        outcome.fold(
            household -> household,
            _ -> {
              throw new AssertionError("expected acceptance");
            });
    assertThat(created.getName()).isEqualTo("Beach House");
    assertThat(households.findById(created.getId())).isPresent();
  }

  @Test
  @DisplayName("Should reject creation when the Household name is blank")
  void shouldRejectCreationWhenHouseholdNameBlank() {
    var outcome = service.createHousehold(authorization.currentIdentity(), "  ");

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should require a Household name when the create value is null")
  void shouldRequireHouseholdNameWhenCreateValueIsNull() {
    var outcome = service.createHousehold(authorization.currentIdentity(), null);

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should reject creation when the Household name is longer than 100 characters")
  void shouldRejectCreationWhenTheHouseholdNameIsLongerThan100Characters() {
    var outcome = service.createHousehold(authorization.currentIdentity(), "N".repeat(101));

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findAll()).isEmpty();
  }

  @Test
  @DisplayName("Should forbid creation when the whole-surface gate denies")
  void shouldForbidCreationWhenWholeSurfaceGateDenies() {
    var identity = authorization.currentIdentity();
    authorization.denyAll();

    assertThatThrownBy(() -> service.createHousehold(identity, "Beach House"))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should rename a Household when the caller administers it")
  void shouldRenameHouseholdWhenCallerAdministersIt() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());

    var outcome =
        service.renameHousehold(authorization.currentIdentity(), household.getId(), "New Name");

    assertThat(outcome).isInstanceOf(Outcome.Accepted.class);
    assertThat(households.findById(household.getId()).orElseThrow().getName())
        .isEqualTo("New Name");
  }

  @Test
  @DisplayName("Should return not found when the Household is hidden")
  void shouldReturnNotFoundWhenHouseholdHidden() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var identity = authorization.currentIdentity();
    var householdId = household.getId();
    var originalName = household.getName();

    authorization.denyAll();
    var outcome = service.renameHousehold(identity, householdId, "New Name");

    assertThat(rejectionOf(outcome)).isInstanceOf(AdministrationRejections.HouseholdNotFound.class);
    assertThat(households.findById(householdId).orElseThrow().getName()).isEqualTo(originalName);
  }

  @Test
  @DisplayName("Should forbid rename when the Household is visible but authority is missing")
  void shouldForbidRenameWhenHouseholdVisibleButAuthorityMissing() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var identity = authorization.currentIdentity();
    var householdId = household.getId();
    var originalName = household.getName();

    authorization.decideUnitWith(intent ->
        intent instanceof Intent.RenameHousehold
            ? new Decision.Denied<>(Decision.DenialReason.POLICY)
            : new Decision.Allowed<>(AuthorizationUnit.INSTANCE));
    assertThatThrownBy(() -> service.renameHousehold(identity, householdId, "New Name"))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(households.findById(householdId).orElseThrow().getName()).isEqualTo(originalName);
  }

  @Test
  @DisplayName("Should fail closed when Household visibility cannot be decided")
  void shouldFailClosedWhenHouseholdVisibilityCannotBeDecided() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var identity = authorization.currentIdentity();
    var householdId = household.getId();
    var originalName = household.getName();
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.RenameHousehold
            ? new Decision.Denied<>(Decision.DenialReason.POLICY)
            : new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE));

    assertThatThrownBy(() -> service.renameHousehold(identity, householdId, "New Name"))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(households.findById(householdId).orElseThrow().getName()).isEqualTo(originalName);
  }

  @Test
  @DisplayName("Should reject rename when the Household name is blank")
  void shouldRejectRenameWhenHouseholdNameBlank() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var originalName = household.getName();

    var outcome = service.renameHousehold(authorization.currentIdentity(), household.getId(), " ");

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findById(household.getId()).orElseThrow().getName())
        .isEqualTo(originalName);
  }

  @Test
  @DisplayName("Should require a Household name when the rename value is null")
  void shouldRequireHouseholdNameWhenRenameValueIsNull() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());

    var outcome = service.renameHousehold(authorization.currentIdentity(), household.getId(), null);

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findById(household.getId()).orElseThrow().getName())
        .isEqualTo(household.getName());
  }

  @Test
  @DisplayName("Should keep the Household name when the rename value is longer than 100 characters")
  void shouldKeepTheHouseholdNameWhenTheRenameValueIsLongerThan100Characters() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var longestName = "N".repeat(100);
    service.renameHousehold(authorization.currentIdentity(), household.getId(), longestName);

    var outcome =
        service.renameHousehold(
            authorization.currentIdentity(), household.getId(), longestName + "N");

    assertThat(rejectionOf(outcome))
        .isInstanceOf(AdministrationRejections.HouseholdNameRequired.class);
    assertThat(households.findById(household.getId()).orElseThrow().getName())
        .isEqualTo(longestName);
  }

  @Test
  @DisplayName("Should fail closed when Household rename authority cannot be decided")
  void shouldFailClosedWhenHouseholdRenameAuthorityCannotBeDecided() {
    var household = households.save(HouseholdFixture.defaultHouseholdBuilder().build());
    var identity = authorization.currentIdentity();
    var householdId = household.getId();
    authorization.decideUnitWith(intent ->
        intent instanceof Intent.RenameHousehold
            ? new Decision.Failed<>(Decision.FailureCause.ENGINE_FAILURE)
            : new Decision.Allowed<>(AuthorizationUnit.INSTANCE));

    assertThatThrownBy(() -> service.renameHousehold(identity, householdId, "New Name"))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(households.findById(household.getId()).orElseThrow().getName())
        .isEqualTo(household.getName());
  }

  @Test
  @DisplayName("Should return not found when the Household is unknown to an allowed caller")
  void shouldReturnNotFoundWhenHouseholdUnknownToAllowedCaller() {
    var outcome =
        service.renameHousehold(authorization.currentIdentity(), UUID.randomUUID(), "New Name");

    assertThat(rejectionOf(outcome)).isInstanceOf(AdministrationRejections.HouseholdNotFound.class);
  }

  private static Object rejectionOf(Outcome<?, ?> outcome) {
    return switch (outcome) {
      case Outcome.Rejected<?, ?>(var rejections) -> rejections.getFirst();
      case Outcome.Accepted<?, ?> accepted ->
          throw new AssertionError("expected a rejection but got " + accepted);
    };
  }
}
