package com.streamarr.server.services.events.notification;

import com.streamarr.server.domain.notification.NotificationSnapshot;
import com.streamarr.server.domain.notification.RequestResolution;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import java.util.Optional;
import lombok.NonNull;

/**
 * What a ServerAdmin was told when a viewer shared a playback report: the Profile's name, and what
 * the report is about unless its media file had no matched title.
 */
public record PlaybackReportSharedSnapshot(
    @NonNull String profileName, @NonNull Optional<ReportedMedia> media)
    implements NotificationSnapshot {

  @Override
  public String line(Optional<RequestResolution> resolution) {
    var sharer = NotificationLines.quoted(profileName);
    return media
        .map(about -> "%s shared a playback report about %s.".formatted(sharer, named(about)))
        .orElseGet(() -> "%s shared a playback report.".formatted(sharer));
  }

  // An episode reads as in the apps: “Northern Line” S2 E5.
  private static String named(ReportedMedia media) {
    var title = NotificationLines.quoted(media.title());
    return media
        .episode()
        .map(place -> title + " S" + place.seasonNumber() + " E" + place.episodeNumber())
        .orElse(title);
  }
}
