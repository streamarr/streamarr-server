package com.streamarr.server.services.authorization.cedar;

import com.cedarpolicy.AuthorizationEngine;
import com.cedarpolicy.model.AuthorizationRequest;
import com.cedarpolicy.model.AuthorizationResponse;
import com.cedarpolicy.model.AuthorizationSuccessResponse;
import com.cedarpolicy.model.EntityValidationRequest;
import com.cedarpolicy.model.entity.Entities;
import com.cedarpolicy.model.entity.Entity;
import com.cedarpolicy.model.exception.AuthException;
import com.cedarpolicy.model.exception.BadRequestException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.ReauthenticationFreshness;
import com.streamarr.server.services.authorization.AuthorizationDecider;
import com.streamarr.server.services.authorization.AuthorizationUnit;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Decision.FailureCause;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.authorization.ProfilePolicyTransition;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Cedar behind the facade (ADR 0025): requests are validated against the schema, and any diagnostic
 * or exception fails closed, logged and counted, even when Cedar also reports allow.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class CedarAuthorizationDecider implements AuthorizationDecider {

  static final String FAIL_CLOSED_METRIC = "streamarr.authorization.fail_closed";

  private final AuthorizationEngine engine;
  private final CedarPolicyBundle bundle;
  private final SliceAssembler sliceAssembler;
  private final IntentPlanner intentPlanner;
  private final ReauthenticationFreshness reauthenticationFreshness;
  private final MeterRegistry meterRegistry;

  @Override
  public Decision<AuthorizationUnit> decide(
      AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    return decide(identity, () -> intentPlanner.plan(identity, intent));
  }

  @Override
  public Decision<ProfilePolicyTransition> decide(
      AuthenticatedIdentity identity, Intent.ProfilePolicyChange intent) {
    return decide(identity, () -> intentPlanner.plan(intent));
  }

  @Override
  public Map<Intent.UnitIntent, Decision<AuthorizationUnit>> decideEach(
      AuthenticatedIdentity identity, Set<Intent.UnitIntent> intents) {
    try {
      var plans = new HashMap<Intent.UnitIntent, IntentPlan<AuthorizationUnit>>();
      intents.forEach(intent -> plans.put(intent, readPlan(identity, intent)));
      var slices =
          sliceAssembler.assembleEach(
              identity, plans.values().stream().map(IntentPlan::check).toList());
      var decisions = new HashMap<Intent.UnitIntent, Decision<AuthorizationUnit>>();
      for (var planned : plans.entrySet()) {
        var plan = planned.getValue();
        decisions.put(planned.getKey(), decideOn(identity, plan, slices.get(plan.check())));
      }

      return decisions;
    } catch (Exception e) {
      Decision<AuthorizationUnit> failed = failClosedOn(e, "a batch of reads");
      return intents.stream().collect(Collectors.toMap(Function.identity(), _ -> failed));
    }
  }

  // A write is decided on facts it locks, one decision at a time; a batch reads its facts unlocked.
  private IntentPlan<AuthorizationUnit> readPlan(
      AuthenticatedIdentity identity, Intent.UnitIntent intent) {
    var plan = intentPlanner.plan(identity, intent);
    if (plan.check().action().authorizesWrite()) {
      throw new IllegalArgumentException("A batch decides reads only: " + plan.check().action());
    }

    return plan;
  }

  private <T> Decision<T> decide(AuthenticatedIdentity identity, Supplier<IntentPlan<T>> planning) {
    var authorizationContext = "unplanned intent";
    try {
      var plan = planning.get();
      authorizationContext = plan.check().action().toString();
      return decideOn(identity, plan, sliceAssembler.assemble(identity, plan.check()));
    } catch (Exception e) {
      return failClosedOn(e, authorizationContext);
    }
  }

  private <T> Decision<T> decideOn(
      AuthenticatedIdentity identity, IntentPlan<T> plan, EntitySlice slice) throws AuthException {
    var check = plan.check();
    var entities = slice.entities();
    if (!check.action().requiresFreshReauthentication()) {
      return evaluate(check, slice, entities, plan.value());
    }

    return decideWithFreshness(identity, check, slice, entities, plan.value());
  }

  private <T> Decision<T> failClosedOn(Exception failure, String authorizationContext) {
    if (failure instanceof InvalidEntitySliceException) {
      log.error(
          "Authorization failed closed for {} ({}): {}",
          authorizationContext,
          FailureCause.INVALID_SLICE,
          failure.getMessage());
      return countFailClosed(FailureCause.INVALID_SLICE);
    }

    log.error("Authorization failed closed for {} (ENGINE_FAILURE)", authorizationContext, failure);
    return countFailClosed(FailureCause.ENGINE_FAILURE);
  }

  /** The schema violations of an assembled slice, or empty when it validates. */
  private Optional<String> sliceViolation(List<Entity> entities) throws AuthException {
    try {
      engine.validateEntities(new EntityValidationRequest(bundle.schema(), entities));
      return Optional.empty();
    } catch (BadRequestException e) {
      return Optional.of(e.getErrors().toString());
    }
  }

  // Recheck a denial with fresh reauthentication when the original reauthentication is stale.
  // Report REAUTHENTICATION_REQUIRED only if the fresh evaluation allows the request.
  // Preserve the original denial for other outcomes (ADR 0025).
  private <T> Decision<T> decideWithFreshness(
      AuthenticatedIdentity identity,
      AuthorizationCheck check,
      EntitySlice slice,
      List<Entity> entities,
      T value)
      throws AuthException {
    var fresh = reauthenticationFreshness.isFresh(identity);
    var decision = evaluate(check.withFreshReauthentication(fresh), slice, entities, value);
    if (fresh || !(decision instanceof Decision.Denied<T>)) {
      return decision;
    }

    var stepUp = evaluate(check.withFreshReauthentication(true), slice, entities, value);
    if (stepUp instanceof Decision.Allowed<T>) {
      return new Decision.Denied<>(Decision.DenialReason.REAUTHENTICATION_REQUIRED);
    }

    return decision;
  }

  private <T> Decision<T> evaluate(
      AuthorizationCheck check, EntitySlice slice, List<Entity> entities, T value)
      throws AuthException {
    var request =
        new AuthorizationRequest(
            slice.principal(),
            check.action().uid(),
            check.resource(),
            check.cedarContext(),
            Optional.of(bundle.schema()),
            true);
    var response =
        engine.isAuthorized(request, bundle.policies(), new Entities(new HashSet<>(entities)));
    if (response.success.isEmpty()) {
      return failClosedOnRefusal(response, check, entities);
    }

    return interpret(response.success.get(), check, value);
  }

  // Cedar's refusal does not name the invalid fact when the schema is cached. Validating the facts
  // parses the schema again, so only a refusal pays for it.
  private <T> Decision<T> failClosedOnRefusal(
      AuthorizationResponse refusal, AuthorizationCheck check, List<Entity> entities)
      throws AuthException {
    var sliceViolation = sliceViolation(entities);
    if (sliceViolation.isPresent()) {
      return failClosed(FailureCause.INVALID_SLICE, check, sliceViolation.get());
    }

    return failClosed(FailureCause.INVALID_REQUEST, check, String.valueOf(refusal.errors));
  }

  private <T> Decision<T> interpret(
      AuthorizationSuccessResponse success, AuthorizationCheck check, T value) {
    if (!success.getErrors().isEmpty()) {
      return failClosed(FailureCause.EVALUATION_ERROR, check, success.getErrors().toString());
    }

    if (success.isAllowed()) {
      return new Decision.Allowed<>(value);
    }

    return new Decision.Denied<>(Decision.DenialReason.POLICY);
  }

  private <T> Decision<T> failClosed(
      FailureCause cause, AuthorizationCheck check, String diagnostics) {
    log.error("Authorization failed closed for {} ({}): {}", check.action(), cause, diagnostics);
    return countFailClosed(cause);
  }

  private <T> Decision<T> countFailClosed(FailureCause cause) {
    meterRegistry.counter(FAIL_CLOSED_METRIC, "cause", cause.name()).increment();
    return new Decision.Failed<>(cause);
  }
}
