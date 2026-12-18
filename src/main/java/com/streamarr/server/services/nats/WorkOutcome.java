package com.streamarr.server.services.nats;

/** What a server instance did with a message from a JetStream work queue. */
public enum WorkOutcome {
  /** The work committed, so JetStream removes the message. */
  DONE,
  /** A later attempt can succeed, so JetStream delivers the message again after its ack wait. */
  RETRY,
  /** No attempt can succeed, so JetStream stops delivering the message. */
  REJECTED
}
