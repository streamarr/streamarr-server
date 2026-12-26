package com.streamarr.server.domain.notification;

import java.util.UUID;
import lombok.NonNull;

/**
 * The record a Notification is about, by its type and its id (ADR 0063 §What a Notification is, and
 * is not). It is the Notification's link target, and nothing makes it a foreign key: the module
 * learns of a deleted subject from a dismissal, never from the database.
 */
public record SubjectReference(@NonNull String type, @NonNull UUID id) {

  /** One Profile share, from the pending share request to the ended share. */
  public static final String PROFILE_SHARE_TYPE = "PROFILE_SHARE";

  /** One Profile. */
  public static final String PROFILE_TYPE = "PROFILE";

  /** One Household. */
  public static final String HOUSEHOLD_TYPE = "HOUSEHOLD";

  /** One ProfileManager invitation. */
  public static final String PROFILE_MANAGER_INVITATION_TYPE = "PROFILE_MANAGER_INVITATION";

  /** One playback report. */
  public static final String PLAYBACK_REPORT_TYPE = "PLAYBACK_REPORT";

  public static SubjectReference profileShare(UUID shareId) {
    return new SubjectReference(PROFILE_SHARE_TYPE, shareId);
  }

  public static SubjectReference profile(UUID profileId) {
    return new SubjectReference(PROFILE_TYPE, profileId);
  }

  public static SubjectReference household(UUID householdId) {
    return new SubjectReference(HOUSEHOLD_TYPE, householdId);
  }

  public static SubjectReference profileManagerInvitation(UUID invitationId) {
    return new SubjectReference(PROFILE_MANAGER_INVITATION_TYPE, invitationId);
  }

  public static SubjectReference playbackReport(UUID playbackReportId) {
    return new SubjectReference(PLAYBACK_REPORT_TYPE, playbackReportId);
  }
}
