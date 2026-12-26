package com.streamarr.server.services.playbackreport;

import com.streamarr.server.domain.notification.DismissalSelector;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.playbackreport.PlaybackReportRepository;
import com.streamarr.server.services.events.notification.DismissNotificationsEvent;
import com.streamarr.server.services.events.notification.PlaybackReportNotificationKinds;
import com.streamarr.server.services.events.notification.PlaybackReportSharedSnapshot;
import com.streamarr.server.services.events.notification.TellNotificationEvent;
import java.util.Collection;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * Tells the ServerAdmins about a shared playback report, and dismisses what they were told once the
 * report is deleted (ADR 0063), inside the transaction of the share or the deletion.
 */
@Component
@RequiredArgsConstructor
public class PlaybackReportNotifications {

  private final UserAccountRepository userAccountRepository;
  private final ProfileRepository profileRepository;
  private final PlaybackReportRepository playbackReportRepository;
  private final ApplicationEventPublisher events;

  /**
   * Leaves out only the Account whose Personal Profile shared the report. The session's Account may
   * be another person's: on a shared TV, it is the one that linked the TV.
   */
  void reportShared(UUID playbackReportId, NewPlaybackReport report) {
    var recipients =
        userAccountRepository.lockServerAdminIdsExceptOwnerOf(report.profileId()).stream()
            .map(RecipientReference::account)
            .collect(Collectors.toSet());
    events.publishEvent(
        TellNotificationEvent.builder()
            .kind(PlaybackReportNotificationKinds.PLAYBACK_REPORT_SHARED)
            .subject(SubjectReference.playbackReport(playbackReportId))
            .recipients(recipients)
            .snapshot(
                new PlaybackReportSharedSnapshot(
                    profileNameOf(report.profileId()),
                    playbackReportRepository.findMediaOf(report.mediaFileId())))
            .at(report.sharedAt())
            .build());
  }

  /** The caller holds the reports, so two deletions of one report take turns. */
  void reportsDeleted(Collection<UUID> playbackReportIds) {
    var subjects =
        playbackReportIds.stream()
            .map(SubjectReference::playbackReport)
            .collect(Collectors.toSet());
    events.publishEvent(
        new DismissNotificationsEvent(DismissalSelector.bySubject(subjects).build()));
  }

  private String profileNameOf(UUID profileId) {
    return profileRepository
        .findNameById(profileId)
        .orElseThrow(
            () -> new IllegalStateException("The Profile %s does not exist".formatted(profileId)));
  }
}
