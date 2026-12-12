package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;

import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.services.streaming.HlsStreamingService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;

public final class HlsStreamingServiceFixture {

  private HlsStreamingServiceFixture() {}

  /** A streaming service whose Profiles prefer no language and whose files have no subtitles. */
  public static HlsStreamingService.HlsStreamingServiceBuilder hlsStreamingServiceBuilder() {
    return HlsStreamingService.builder()
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none()));
  }
}
