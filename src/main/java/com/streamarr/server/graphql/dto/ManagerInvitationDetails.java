package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.auth.ProfileManagerInvitation;
import com.streamarr.server.domain.auth.ProfileManagerInvitationStatus;
import com.streamarr.server.services.identity.ListedManagerInvitation;
import com.streamarr.server.services.identity.ManagerInvitationNames;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * A manager invitation as its readers see it: never its secret, and never whether an Account can
 * answer it. Only its named Account reads it as addressed to itself. The names that were already
 * read with it are its current names; without them, whoever shows a name reads it.
 */
@Builder
public record ManagerInvitationDetails(
    UUID id,
    UUID profileId,
    String profileName,
    UUID inviterAccountId,
    String inviterDisplayName,
    String recipientEmail,
    ProfileManagerInvitationStatus status,
    String expiresAt,
    boolean addressedToReader,
    @NonNull Optional<ManagerInvitationNames> currentNames) {

  /** The invitation as the Profile's managers read it, for the reader with the Account id. */
  public static ManagerInvitationDetails from(
      ProfileManagerInvitation invitation, Instant now, UUID readerAccountId) {
    return from(invitation, invitation.statusAt(now), readerAccountId);
  }

  /** The invitation with the status that the reader with the Account id reads. */
  public static ManagerInvitationDetails from(
      ProfileManagerInvitation invitation,
      ProfileManagerInvitationStatus status,
      UUID readerAccountId) {
    return shownTo(readerAccountId, invitation, status).currentNames(Optional.empty()).build();
  }

  /**
   * The invitation as the list holds it for the reader with the Account id: waiting, however soon
   * after the read it expires.
   */
  public static ManagerInvitationDetails from(
      ListedManagerInvitation listed, UUID readerAccountId) {
    return shownTo(readerAccountId, listed.invitation(), ProfileManagerInvitationStatus.PENDING)
        .currentNames(Optional.of(listed.names()))
        .build();
  }

  private static ManagerInvitationDetailsBuilder shownTo(
      UUID readerAccountId,
      ProfileManagerInvitation invitation,
      ProfileManagerInvitationStatus status) {
    return ManagerInvitationDetails.builder()
        .id(invitation.getId())
        .profileId(invitation.getProfileId())
        .profileName(invitation.getProfileName())
        .inviterAccountId(invitation.getInviterAccountId())
        .inviterDisplayName(invitation.getInviterDisplayName())
        .recipientEmail(invitation.getRecipientEmail())
        .status(status)
        .expiresAt(invitation.getExpiresAt().toString())
        .addressedToReader(invitation.isAddressedTo(readerAccountId));
  }
}
