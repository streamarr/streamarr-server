package com.streamarr.server.domain.playbackreport;

import java.util.Optional;
import lombok.NonNull;

/**
 * What people call the movie or episode that a playback report is about. An episode goes by its
 * series' title and its place in the series.
 */
public record ReportedMedia(@NonNull String title, @NonNull Optional<EpisodePlace> episode) {

  public record EpisodePlace(int seasonNumber, int episodeNumber) {}
}
