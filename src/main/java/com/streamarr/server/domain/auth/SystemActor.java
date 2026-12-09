package com.streamarr.server.domain.auth;

import java.util.UUID;

/**
 * The identity recorded for work no user requested. Not an account: no {@code user_account} row can
 * take its id, so it cannot sign in, and a request without a signed-in account never acts as it.
 */
public final class SystemActor {

  /** The System actor's id. Audit columns and requesters name the System actor by this id. */
  public static final UUID ID = UUID.fromString("b634c755-3c6a-4ff1-a0a7-3e812d0ed1b9");

  private SystemActor() {}
}
