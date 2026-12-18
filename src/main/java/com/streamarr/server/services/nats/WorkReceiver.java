package com.streamarr.server.services.nats;

import com.google.protobuf.Message;
import java.util.List;

/** Handles each message of a JetStream work queue on one server instance. */
@FunctionalInterface
public interface WorkReceiver<T extends Message> {

  /** Receives a message and the tokens of its subject below the work queue's prefix. */
  WorkOutcome receive(List<String> subjectTokens, T message);
}
