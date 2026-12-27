package com.streamarr.server.services.authorization.cedar;

import com.cedarpolicy.model.policy.PolicySet;
import java.lang.ref.Reference;

/** Leaves no room in Cedar's cache for another policy set, until it is closed. */
final class FullPolicyCache implements AutoCloseable {

  private static final int CEDAR_DEFAULT_LIMIT = 1024;

  private final PolicySet onlyEntry;

  FullPolicyCache() throws Exception {
    onlyEntry = PolicySet.parsePolicies("permit (principal, action, resource);");
    onlyEntry.cache();
    PolicySet.setCacheMaxPolicySets(1);
  }

  @Override
  public void close() {
    PolicySet.setCacheMaxPolicySets(CEDAR_DEFAULT_LIMIT);
    // Cedar removes the entry, and so makes room, once nothing refers to its policy set.
    Reference.reachabilityFence(onlyEntry);
  }
}
