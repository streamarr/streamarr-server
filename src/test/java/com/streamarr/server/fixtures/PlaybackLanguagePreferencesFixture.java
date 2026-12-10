package com.streamarr.server.fixtures;

import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.PreferenceSource;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import java.util.List;
import java.util.Optional;

public final class PlaybackLanguagePreferencesFixture {

  private PlaybackLanguagePreferencesFixture() {}

  /** Preferences that name no language, so a stream session plays the file's default audio. */
  public static PlaybackLanguagePreferences noLanguagePreferences() {
    var preference = noLanguagePreferenceBuilder().build();
    return (profileId, file) -> preference;
  }

  /** The default preference: no language, and the subtitle mode {@code FORCED}, also once off. */
  public static LanguagePreference.LanguagePreferenceBuilder noLanguagePreferenceBuilder() {
    return LanguagePreference.builder()
        .audioLanguages(List.of())
        .subtitleLanguage(Optional.empty())
        .subtitleLanguages(List.of())
        .subtitleMode(SubtitlePreferenceMode.FORCED)
        .subtitleModeAfterOff(SubtitlePreferenceMode.FORCED)
        .audioSource(PreferenceSource.PROFILE)
        .subtitleSource(PreferenceSource.PROFILE);
  }
}
