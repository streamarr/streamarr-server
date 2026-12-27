package com.streamarr.server.domain.auth;

/** As whom a reader reads the invitations that wait to manage a Profile (ADR 0024). */
public enum InvitationListReader {
  /** Never learns that the server invalidated an invitation because of the Account it names. */
  MANAGER,
  SERVER_ADMIN
}
