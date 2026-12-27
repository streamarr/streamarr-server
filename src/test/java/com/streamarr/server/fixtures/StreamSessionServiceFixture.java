package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;

import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public final class StreamSessionServiceFixture {

  private StreamSessionServiceFixture() {}

  /**
   * A streaming service whose Profiles prefer no language, whose files have no subtitles, whose
   * server settings are at their defaults, whose upload budget is off, and which accepts every
   * stream URL. Nothing wakes a start that waits for room on a worker.
   */
  public static StreamSessionService.StreamSessionServiceBuilder streamSessionServiceBuilder() {
    return StreamSessionService.builder()
        .variantWakes(new HeldSegmentRequests(new SimpleMeterRegistry()))
        .serverSettings(ServerSettingsFixture.defaultServerSettings())
        .uploadBudget(UploadBudgetFixture.OFF)
        .streamUrlLimit(_ -> true)
        .sessionMedia(
            new SessionMediaChooser(
                noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none()));
  }
}
