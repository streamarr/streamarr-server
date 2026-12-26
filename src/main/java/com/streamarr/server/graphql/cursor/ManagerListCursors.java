package com.streamarr.server.graphql.cursor;

import com.streamarr.server.services.pagination.ListIdentity;
import java.util.UUID;

/**
 * The cursor identity of a Profile's managers and of its manager invitations, shared by the queries
 * and the edges that changes deliver.
 */
public final class ManagerListCursors {

  private ManagerListCursors() {}

  public static ListIdentity managersOf(UUID profileId) {
    return new ListIdentity("profile-managers", profileId);
  }

  public static ListIdentity invitationsOf(UUID profileId) {
    return new ListIdentity("profile-manager-invitations", profileId);
  }
}
