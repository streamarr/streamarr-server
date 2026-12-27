package com.streamarr.server.services.authorization.cedar;

import com.cedarpolicy.AuthorizationEngine;
import com.cedarpolicy.BasicAuthorizationEngine;
import com.cedarpolicy.model.AuthorizationRequest;
import com.cedarpolicy.model.AuthorizationResponse;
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
import com.cedarpolicy.model.schema.Schema;
import java.util.Set;

/**
 * The real engine, except that it throws where Cedar would parse the schema or the policies again:
 * for a decision when either is not cached, and for every validation after startup.
 */
final class ParsedOnceEngine implements AuthorizationEngine {

  private final AuthorizationEngine engine = new BasicAuthorizationEngine();

  @Override
  public AuthorizationResponse isAuthorized(
      AuthorizationRequest request, PolicySet policySet, Set<Entity> entities)
      throws AuthException {
    requireParsed(request, policySet);
    return engine.isAuthorized(request, policySet, entities);
  }

  @Override
  public AuthorizationResponse isAuthorized(
      AuthorizationRequest request, PolicySet policySet, Entities entities) throws AuthException {
    requireParsed(request, policySet);
    return engine.isAuthorized(request, policySet, entities);
  }

  /** Startup validates the policies before it caches them, so a cached one was validated before. */
  @Override
  public ValidationResponse validate(ValidationRequest request) throws AuthException {
    var schemaKey = request.getSchema().cacheKey();
    if (schemaKey.isPresent() || request.getPolicySet().cacheKey().isPresent()) {
      throw parsesAgain();
    }

    return engine.validate(request);
  }

  @Override
  public void validateEntities(EntityValidationRequest request) throws AuthException {
    throw parsesAgain();
  }

  @Override
  public ValidationResponse validateWithLevel(LevelValidationRequest request) throws AuthException {
    throw parsesAgain();
  }

  @Override
  public PartialAuthorizationResponse isAuthorizedPartial(
      PartialAuthorizationRequest request, PolicySet policySet, Set<Entity> entities)
      throws AuthException {
    throw parsesAgain();
  }

  @Override
  public PartialAuthorizationResponse isAuthorizedPartial(
      PartialAuthorizationRequest request, PolicySet policySet, Entities entities)
      throws AuthException {
    throw parsesAgain();
  }

  private static void requireParsed(AuthorizationRequest request, PolicySet policySet)
      throws AuthException {
    var schemaKey = request.schema.flatMap(Schema::cacheKey);
    if (schemaKey.isEmpty() || policySet.cacheKey().isEmpty()) {
      throw parsesAgain();
    }
  }

  private static AuthException parsesAgain() {
    return new AuthException("Cedar would parse the schema or the policies again");
  }
}
