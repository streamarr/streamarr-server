package com.streamarr.server.services.nats;

/** A listen on one NATS subject, which ends when it closes. Closing it again does nothing. */
public interface NatsListen extends AutoCloseable {

  @Override
  void close();
}
