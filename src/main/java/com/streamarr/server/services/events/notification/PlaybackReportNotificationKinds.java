package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationForm;
import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.SubjectReference;
import java.util.List;

/** The kind that tells about playback reports (ADR 0063, ADR 0088). */
public final class PlaybackReportNotificationKinds {

  /** Report shared: a viewer shared a playback report with the ServerAdmins. */
  public static final NotificationKind PLAYBACK_REPORT_SHARED =
      NotificationKind.builder()
          .name("PLAYBACK_REPORT_SHARED")
          .form(NotificationForm.NEWS)
          .subjectType(SubjectReference.PLAYBACK_REPORT_TYPE)
          .snapshotType(PlaybackReportSharedSnapshot.class)
          .build();

  public static final List<NotificationKind> ALL = List.of(PLAYBACK_REPORT_SHARED);

  private PlaybackReportNotificationKinds() {}
}
