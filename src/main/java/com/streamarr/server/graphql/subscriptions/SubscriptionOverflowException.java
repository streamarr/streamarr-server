package com.streamarr.server.graphql.subscriptions;

/** An operation fell behind its subscription field, or the server may have missed its changes. */
public class SubscriptionOverflowException extends RuntimeException {

  public SubscriptionOverflowException(String field) {
    this(field, "fell behind");
  }

  private SubscriptionOverflowException(String field, String reason) {
    super("The " + field + " subscription " + reason + " and was ended; subscribe again.");
  }

  /** Ends an operation whose changes the server may have missed, such as during a NATS outage. */
  public static SubscriptionOverflowException missedChanges(String field) {
    return new SubscriptionOverflowException(field, "may have missed changes");
  }
}
