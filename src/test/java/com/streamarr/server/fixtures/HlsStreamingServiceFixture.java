package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;

import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.services.streaming.streamsession.HlsStreamingService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;

public final class HlsStreamingServiceFixture {

  private HlsStreamingServiceFixture() {}

  /**
   * A streaming service whose Profiles prefer no language, whose files have no subtitles, and whose
   * server settings are at their defaults.
   */
  public static HlsStreamingService.HlsStreamingServiceBuilder hlsStreamingServiceBuilder() {
    return HlsStreamingService.builder()
        .serverSettings(ServerSettingsFixture.defaultServerSettings())
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none()));
  }
}
