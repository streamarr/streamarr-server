package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;

import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;

public final class StreamSessionServiceFixture {

  private StreamSessionServiceFixture() {}

  /**
   * A streaming service whose Profiles prefer no language, whose files have no subtitles, and whose
   * server settings are at their defaults.
   */
  public static StreamSessionService.StreamSessionServiceBuilder streamSessionServiceBuilder() {
    return StreamSessionService.builder()
        .serverSettings(ServerSettingsFixture.defaultServerSettings())
        .titleVisibility(everyTitleVisible())
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none()));
  }
}
