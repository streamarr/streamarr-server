package com.streamarr.server.services.nats;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** The random identifier that this server instance chose at startup to name its NATS messages. */
@Component
public class ServerInstance {

  private final UUID id = UUID.randomUUID();

  public UUID id() {
    return id;
  }

  public boolean isSelf(String serverInstanceId) {
    return id.toString().equals(serverInstanceId);
  }
}
