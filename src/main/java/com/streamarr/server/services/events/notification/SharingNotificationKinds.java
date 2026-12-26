package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationForm;
import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.SubjectReference;
import java.util.List;

/**
 * The kinds the identity domain tells about one Profile share (ADR 0063 §The sharing kinds). Each
 * takes the share as its subject, from the pending share request to the ended share.
 */
public final class SharingNotificationKinds {

  /** Share request waiting: someone sent one to the recipient's Household. */
  public static final NotificationKind PROFILE_SHARE_REQUESTED =
      NotificationKind.builder()
          .name("PROFILE_SHARE_REQUESTED")
          .form(NotificationForm.REQUEST)
          .subjectType(SubjectReference.PROFILE_SHARE_TYPE)
          .snapshotType(ProfileShareRequestedSnapshot.class)
          .build();

  /** Share request answered: a Household accepted or declined one that the Profile's side sent. */
  public static final NotificationKind PROFILE_SHARE_ANSWERED =
      NotificationKind.builder()
          .name("PROFILE_SHARE_ANSWERED")
          .form(NotificationForm.NEWS)
          .subjectType(SubjectReference.PROFILE_SHARE_TYPE)
          .snapshotType(ProfileShareAnsweredSnapshot.class)
          .build();

  /** Share ended: an active share ended, and the recipient's side did not end it. */
  public static final NotificationKind PROFILE_SHARE_ENDED =
      NotificationKind.builder()
          .name("PROFILE_SHARE_ENDED")
          .form(NotificationForm.NEWS)
          .subjectType(SubjectReference.PROFILE_SHARE_TYPE)
          .snapshotType(ProfileShareEndedSnapshot.class)
          .build();

  public static final List<NotificationKind> ALL =
      List.of(PROFILE_SHARE_REQUESTED, PROFILE_SHARE_ANSWERED, PROFILE_SHARE_ENDED);

  private SharingNotificationKinds() {}
}
