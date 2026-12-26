package com.streamarr.server.graphql.dto;

import com.streamarr.server.domain.notification.NotificationKind;
import com.streamarr.server.domain.notification.RequestAnswer;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.notification.StoredNotification;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.ReportedMedia.EpisodePlace;
import com.streamarr.server.services.events.notification.PlaybackReportSharedSnapshot;
import com.streamarr.server.services.events.notification.ProfileManagementRemovedSnapshot;
import com.streamarr.server.services.events.notification.ProfileManagerInvitationAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileManagerInvitationReceivedSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareAnsweredSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareEndedBy;
import com.streamarr.server.services.events.notification.ProfileShareEndedSnapshot;
import com.streamarr.server.services.events.notification.ProfileShareRequestedSnapshot;
import java.time.Instant;
import java.util.UUID;
import lombok.Builder;

/**
 * A Notification as the schema shows it, read at one instant from what its recipient was told and
 * its stored state. {@code kind} picks the concrete type; the other fields are the type's.
 */
@Builder
public record NotificationDetails(
    UUID id,
    NotificationKind kind,
    String message,
    String createdAt,
    String latestEventAt,
    boolean unread,
    String expiresAt,
    RequestResolution resolution,
    String resolvedAt,
    UUID shareId,
    UUID invitationId,
    UUID profileId,
    UUID playbackReportId,
    String profileName,
    String mediaTitle,
    Integer seasonNumber,
    Integer episodeNumber,
    RequestAnswer answer,
    ProfileShareEndedBy endedBy) {

  public static NotificationDetails from(StoredNotification notification, Instant now) {
    var details =
        NotificationDetails.builder()
            .id(notification.id())
            .kind(notification.kind())
            .message(notification.lineAt(now))
            .createdAt(notification.createdAt().toString())
            .latestEventAt(notification.latestEventAt().toString())
            .unread(notification.unreadAt(now))
            .expiresAt(notification.expiresAt().map(Instant::toString).orElse(null))
            .resolution(notification.resolutionAt(now).orElse(null))
            .resolvedAt(notification.resolutionTimeAt(now).map(Instant::toString).orElse(null))
            .shareId(idOf(notification.subject(), SubjectReference.PROFILE_SHARE_TYPE))
            .invitationId(
                idOf(notification.subject(), SubjectReference.PROFILE_MANAGER_INVITATION_TYPE))
            .profileId(idOf(notification.subject(), SubjectReference.PROFILE_TYPE))
            .playbackReportId(idOf(notification.subject(), SubjectReference.PLAYBACK_REPORT_TYPE));
    return switch (notification.snapshot()) {
      case ProfileShareRequestedSnapshot(var profileName, var answer) ->
          details.profileName(profileName).answer(answer.orElse(null)).build();
      case ProfileShareAnsweredSnapshot(var profileName, _, _, var answer) ->
          details.profileName(profileName).answer(answer).build();
      case ProfileShareEndedSnapshot(var profileName, _, _, var endedBy) ->
          details.profileName(profileName).endedBy(endedBy).build();
      case ProfileManagerInvitationReceivedSnapshot(var profileName, var answer) ->
          details.profileName(profileName).answer(answer.orElse(null)).build();
      case ProfileManagerInvitationAnsweredSnapshot(var profileName, var answer) ->
          details.profileName(profileName).answer(answer).build();
      case ProfileManagementRemovedSnapshot(var profileName) ->
          details.profileName(profileName).build();
      case PlaybackReportSharedSnapshot(var profileName, var media) -> {
        var episode = media.flatMap(ReportedMedia::episode);
        yield details
            .profileName(profileName)
            .mediaTitle(media.map(ReportedMedia::title).orElse(null))
            .seasonNumber(episode.map(EpisodePlace::seasonNumber).orElse(null))
            .episodeNumber(episode.map(EpisodePlace::episodeNumber).orElse(null))
            .build();
      }
      default -> details.build();
    };
  }

  // The subject's id, in the field named for its type; the other subject fields stay null.
  private static UUID idOf(SubjectReference subject, String type) {
    if (!type.equals(subject.type())) {
      return null;
    }

    return subject.id();
  }
}
