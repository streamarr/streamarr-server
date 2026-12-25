package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;

import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;

public final class StreamSessionServiceFixture {

  private StreamSessionServiceFixture() {}

  /**
   * A streaming service whose Profiles prefer no language, whose files have no subtitles, whose
   * server settings are at their defaults, whose upload budget is off, and which accepts every
   * stream URL.
   */
  public static StreamSessionService.StreamSessionServiceBuilder streamSessionServiceBuilder() {
    return StreamSessionService.builder()
        .serverSettings(ServerSettingsFixture.defaultServerSettings())
        .uploadBudget(UploadBudgetFixture.OFF)
        .streamUrlLimit(_ -> true)
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none()));
  }
}
