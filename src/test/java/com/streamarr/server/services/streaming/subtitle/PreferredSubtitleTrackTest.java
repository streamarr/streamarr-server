package com.streamarr.server.services.streaming.subtitle;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeStreamingService;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Issue #508: once a stream session's replacement subtitle tracks are listed, the server marks the
 * one that the Profile's preferences would start on (ADR 0096), so that the client switches to it.
 */
@Tag("UnitTest")
@DisplayName("Preferred Subtitle Track Tests")
class PreferredSubtitleTrackTest {

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();

  // Each track's position differs from its extraction number, as an image track would make it.
  @Test
  @DisplayName(
      "Should prefer the position of the full track in the client's subtitle language when the"
          + " tracks hold one")
  void shouldPreferThePositionOfTheFullTrackInTheClientsSubtitleLanguageWhenTheTracksHoldOne() {
    var session =
        sessionPlayingFrench()
            .options(StreamingOptions.builder().subtitleLanguage(Language.EN).build())
            .build();

    var preferred =
        preferredUnder(noLanguagePreferenceBuilder())
            .positionAmong(session, List.of(track(0, 1, "fr"), track(1, 3, "en")));

    assertThat(preferred).hasValue(3);
  }

  @Test
  @DisplayName(
      "Should prefer the full track in the Profile's subtitle language when the subtitle mode is"
          + " ALWAYS")
  void shouldPreferTheFullTrackInTheProfilesSubtitleLanguageWhenTheSubtitleModeIsAlways() {
    var preference =
        noLanguagePreferenceBuilder()
            .subtitleLanguage(Optional.of(Language.DE))
            .subtitleLanguages(List.of(Language.DE))
            .subtitleMode(SubtitlePreferenceMode.ALWAYS);

    var preferred =
        preferredUnder(preference)
            .positionAmong(
                sessionPlayingFrench().build(), List.of(track(0, 0, "en"), track(1, 1, "de")));

    assertThat(preferred).hasValue(1);
  }

  // The file's first audio track is English, and the stream session plays the French one.
  @Test
  @DisplayName(
      "Should prefer the forced track in the language of the stream session's audio when the"
          + " subtitle mode is FORCED")
  void shouldPreferTheForcedTrackInTheStreamSessionsAudioLanguageWhenTheSubtitleModeIsForced() {
    var tracks =
        List.of(
            track(0, 0, "en"), forcedTrack(1, 1, "en"), forcedTrack(2, 2, "fr"), track(3, 3, "fr"));

    var preferred =
        preferredUnder(noLanguagePreferenceBuilder())
            .positionAmong(sessionPlayingFrench().build(), tracks);

    assertThat(preferred).hasValue(2);
  }

  @Test
  @DisplayName(
      "Should prefer no track when the subtitle mode is FORCED and no forced track is in the"
          + " stream session's audio language")
  void shouldPreferNoTrackWhenTheModeIsForcedAndNoForcedTrackIsInTheSessionsAudioLanguage() {
    var preferred =
        preferredUnder(noLanguagePreferenceBuilder())
            .positionAmong(
                sessionPlayingFrench().build(),
                List.of(track(0, 0, "fr"), forcedTrack(1, 1, "en")));

    assertThat(preferred).isEmpty();
  }

  @Test
  @DisplayName(
      "Should prefer no track when the subtitle mode is OFF, even a forced track in the stream"
          + " session's audio language")
  void shouldPreferNoTrackWhenTheSubtitleModeIsOffEvenAForcedTrackInTheSessionsAudioLanguage() {
    var preference = noLanguagePreferenceBuilder().subtitleMode(SubtitlePreferenceMode.OFF);

    var preferred =
        preferredUnder(preference)
            .positionAmong(
                sessionPlayingFrench().build(),
                List.of(track(0, 0, "fr"), forcedTrack(1, 1, "fr")));

    assertThat(preferred).isEmpty();
  }

  @Test
  @DisplayName("Should prefer no track when the stream session's media file is gone")
  void shouldPreferNoTrackWhenTheStreamSessionsMediaFileIsGone() {
    var session =
        sessionPlayingFrench()
            .mediaFileId(UUID.randomUUID())
            .options(StreamingOptions.builder().subtitleLanguage(Language.FR).build())
            .build();

    var preferred =
        preferredUnder(noLanguagePreferenceBuilder())
            .positionAmong(session, List.of(track(0, 0, "fr")));

    assertThat(preferred).isEmpty();
  }

  // English is the file's first audio track, and the stream session plays its second, French.
  private StreamSession.StreamSessionBuilder sessionPlayingFrench() {
    var file = mediaFiles.save(MediaFile.builder().status(MediaFileStatus.MATCHED).build());
    var probe =
        defaultProbeBuilder()
            .streams(List.of(audio(1, "eng"), audio(2, "fre")))
            .build()
            .withSessionAudioTrackAt(1);
    return defaultSessionBuilder().mediaFileId(file.getId()).mediaProbe(probe);
  }

  private PreferredSubtitleTrack preferredUnder(
      LanguagePreference.LanguagePreferenceBuilder preference) {
    var built = preference.build();
    return new PreferredSubtitleTrack(
        mediaFiles, (_, _) -> built, playbackServiceBuilder(new FakeStreamingService()).build());
  }

  private static StreamInfo audio(int index, String language) {
    return StreamInfo.builder()
        .index(index)
        .codecType("audio")
        .codec(Optional.of("aac"))
        .language(Optional.of(language))
        .build();
  }

  private static SubtitleRendition track(int trackNumber, int position, String language) {
    return trackBuilder(trackNumber, position, language).build();
  }

  private static SubtitleRendition forcedTrack(int trackNumber, int position, String language) {
    return trackBuilder(trackNumber, position, language).forced(true).build();
  }

  private static SubtitleRendition.SubtitleRenditionBuilder trackBuilder(
      int trackNumber, int position, String language) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .position(position)
        .name(new RenditionName(language, Set.of()))
        .languageTag(Optional.of(language));
  }
}
