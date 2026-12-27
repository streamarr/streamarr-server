package com.streamarr.server.domain.auth;

import java.util.Optional;
import java.util.UUID;
import lombok.NonNull;

/**
 * A write that changed which invitations wait to manage a Profile, as some readers of that list
 * read it (ADR 0024).
 */
public record WaitingInvitationChange(
    @NonNull UUID profileId, @NonNull UUID invitationId, @NonNull Readers readers) {

  /** Whose list the write changed. */
  public enum Readers {
    MANAGERS_AND_SERVER_ADMINS,
    /** The invitation still waits to the Profile's managers, who must not learn of the write. */
    SERVER_ADMINS;

    /** Whether the write changed the list as this reader reads it. */
    public boolean include(@NonNull InvitationListReader reader) {
      return switch (this) {
        case MANAGERS_AND_SERVER_ADMINS -> true;
        case SERVER_ADMINS -> reader == InvitationListReader.SERVER_ADMIN;
      };
    }
  }

  /**
   * Empty once the invitation's time ran out: it left every list at its expiresAt. The server may
   * store that because of what became of the invited Account, so telling anyone would reveal it.
   */
  public static Optional<WaitingInvitationChange> of(
      ChangedManagerInvitation invitation, ManagerInvitationAction action) {
    if (invitation.status() == ProfileManagerInvitationStatus.EXPIRED) {
      return Optional.empty();
    }

    return Optional.of(
        new WaitingInvitationChange(
            invitation.profileId(), invitation.invitationId(), readersOf(action)));
  }

  private static Readers readersOf(ManagerInvitationAction action) {
    return switch (action) {
      case ManagerInvitationAction.InvalidatedForItsAccount _ -> Readers.SERVER_ADMINS;
      case ManagerInvitationAction.Issued _,
          ManagerInvitationAction.Answered _,
          ManagerInvitationAction.Canceled _,
          ManagerInvitationAction.StoppedWaiting _ ->
          Readers.MANAGERS_AND_SERVER_ADMINS;
    };
  }
}
