package com.streamarr.server.graphql.subscriptions;

/**
 * Subscription operations that receive other server instances' changes through NATS. {@link
 * NatsFedSubscriptions} ends the operations of every bean of this type.
 */
interface NatsFedOperations {

  /** Ends every operation with an overflow, because it may have missed changes. */
  void endForMissedChanges();
}
