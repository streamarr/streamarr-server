package com.streamarr.server.services.nats;

import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.streamarr.library.v1.LibraryEvent;

/**
 * A NATS subject and the one protobuf message type that it carries. Each subject is defined here
 * once, so a message published or received on a subject must have the subject's type.
 */
public final class NatsSubject<T extends Message> {

  public static final NatsSubject<LibraryEvent> LIBRARY_EVENTS =
      new NatsSubject<>("streamarr.library.events", LibraryEvent.parser());

  private final String name;
  private final Parser<T> parser;

  private NatsSubject(String name, Parser<T> parser) {
    this.name = name;
    this.parser = parser;
  }

  String name() {
    return name;
  }

  Parser<T> parser() {
    return parser;
  }

  @Override
  public String toString() {
    return name;
  }
}
