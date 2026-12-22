package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferenceBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.directPlayableProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguagePreference;
import com.streamarr.server.domain.language.SubtitlePreferenceMode;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.RenditionName;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Issue #60's starting subtitle track: the client's subtitle language, or ADR 0096's order under
 * the subtitle mode ALWAYS, picks a full subtitle rendition, and the file plays over HLS so that
 * the player can show it.
 */
@Tag("UnitTest")
@DisplayName("Starting Subtitle Rendition Tests")
class StartingSubtitleRenditionTest {

  private static final UUID ATTEMPT_ID = UUID.randomUUID();

  @Test
  @DisplayName(
      "Should start an HLS stream session on the track in the Profile's subtitle language when the"
          + " subtitle mode is ALWAYS")
  void shouldStartAnHlsStreamSessionOnTheTrackInTheProfilesSubtitleLanguageWhenTheModeIsAlways() {
    var french = frenchRendition().build();

    var session =
        sessionOf(
            always(Language.FR),
            Stream.of(englishRendition().build(), french),
            originalQualityOptions());

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  @Test
  @DisplayName("Should direct-play the same file without a subtitle when the subtitle mode is OFF")
  void shouldDirectPlayTheSameFileWithoutASubtitleWhenTheSubtitleModeIsOff() {
    var preference = always(Language.FR).subtitleMode(SubtitlePreferenceMode.OFF);

    var session =
        sessionOf(
            preference,
            Stream.of(englishRendition().build(), frenchRendition().build()),
            originalQualityOptions());

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should direct-play the same file without a subtitle when the subtitle mode is FORCED")
  void shouldDirectPlayTheSameFileWithoutASubtitleWhenTheSubtitleModeIsForced() {
    var preference = always(Language.FR).subtitleMode(SubtitlePreferenceMode.FORCED);

    var session =
        sessionOf(
            preference,
            Stream.of(englishRendition().build(), frenchRendition().build()),
            originalQualityOptions());

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should name the subtitle as the reason for HLS when a starting subtitle keeps the file from"
          + " direct play")
  void shouldNameTheSubtitleAsTheReasonForHlsWhenAStartingSubtitleKeepsTheFileFromDirectPlay() {
    var session =
        sessionOf(
            always(Language.FR), Stream.of(frenchRendition().build()), originalQualityOptions());

    assertThat(session.getTranscodeDecision().reasons())
        .containsExactly(DecisionReason.DIRECT_PLAY_SUBTITLE_TRACK_NOT_DRAWN);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(SubtitlePreferenceMode.class)
  @DisplayName(
      "Should start on the client's subtitle language whatever the subtitle mode when the file"
          + " holds a full track in it")
  void shouldStartOnTheClientsSubtitleLanguageWhateverTheModeWhenTheFileHoldsAFullTrackInIt(
      SubtitlePreferenceMode mode) {
    var english = englishRendition().build();

    var session =
        sessionOf(
            always(Language.FR).subtitleMode(mode),
            Stream.of(english, frenchRendition().build()),
            originalQualityOptions().subtitleLanguage(Language.EN));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getStartingSubtitleRendition()).contains(english);
  }

  @Test
  @DisplayName(
      "Should start on the Profile's subtitle language when the file holds no full track in the"
          + " client's")
  void shouldStartOnTheProfilesSubtitleLanguageWhenTheFileHoldsNoFullTrackInTheClients() {
    var french = frenchRendition().build();

    var session =
        sessionOf(
            always(Language.FR),
            Stream.of(englishRendition().forced(true).build(), french),
            originalQualityOptions().subtitleLanguage(Language.EN));

    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  @Test
  @DisplayName(
      "Should direct-play without a subtitle when the client's subtitle language has only a forced"
          + " track and the subtitle mode is FORCED")
  void shouldDirectPlayWithoutASubtitleWhenTheClientsLanguageHasOnlyAForcedTrackUnderForced() {
    var preference = always(Language.FR).subtitleMode(SubtitlePreferenceMode.FORCED);

    var session =
        sessionOf(
            preference,
            Stream.of(englishRendition().forced(true).build(), frenchRendition().build()),
            originalQualityOptions().subtitleLanguage(Language.EN));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should try the next subtitle language when the file holds no full track in the first one")
  void shouldTryTheNextSubtitleLanguageWhenTheFileHoldsNoFullTrackInTheFirstOne() {
    var french = frenchRendition().build();

    var session =
        sessionOf(
            always(Language.IT, Language.FR),
            Stream.of(englishRendition().build(), french),
            originalQualityOptions());

    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  @Test
  @DisplayName(
      "Should start a full track in the language of the file's default track when no subtitle"
          + " language applies")
  void shouldStartAFullTrackInTheLanguageOfTheFilesDefaultTrackWhenNoSubtitleLanguageApplies() {
    var full = englishRendition().trackNumber(1).build();

    var session =
        startedOn(
            always(Language.IT),
            Stream.of(englishRendition().forced(true).isDefault(true).build(), full),
            directPlayableFileWith(
                subtitleStream("eng").forcedDisposition(true).isDefault(true),
                subtitleStream("eng")));

    assertThat(session.getStartingSubtitleRendition()).contains(full);
  }

  @Test
  @DisplayName(
      "Should start a full track in the language of the file's default subtitle track when that"
          + " track has no rendition")
  void shouldStartAFullTrackInTheLanguageOfTheFilesDefaultTrackWhenThatTrackHasNoRendition() {
    var french = frenchRendition().build();

    var session =
        startedOn(
            always(Language.IT),
            Stream.of(englishRendition().build(), french),
            directPlayableFileWith(
                subtitleStream("eng"),
                subtitleStream("fre").codec(Optional.of("hdmv_pgs_subtitle")).isDefault(true),
                subtitleStream("fre")));

    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  @Test
  @DisplayName(
      "Should prefer the track that the file flags default when several full tracks are in the"
          + " language")
  void shouldPreferTheTrackThatTheFileFlagsDefaultWhenSeveralFullTracksAreInTheLanguage() {
    var flagged = frenchRendition().trackNumber(2).isDefault(true).build();

    var session =
        sessionOf(
            always(Language.FR),
            Stream.of(englishRendition().build(), frenchRendition().build(), flagged),
            originalQualityOptions());

    assertThat(session.getStartingSubtitleRendition()).contains(flagged);
  }

  @Test
  @DisplayName("Should start a track in the base language when none is in the regional variant")
  void shouldStartATrackInTheBaseLanguageWhenNoneIsInTheRegionalVariant() {
    var portuguese = rendition(0, "Portuguese").languageTag(Optional.of("pt")).build();

    var session =
        sessionOf(always(Language.PT_BR), Stream.of(portuguese), originalQualityOptions());

    assertThat(session.getStartingSubtitleRendition()).contains(portuguese);
  }

  @Test
  @DisplayName(
      "Should start the track in the regional variant when the file also holds one in the base"
          + " language")
  void shouldStartTheTrackInTheRegionalVariantWhenTheFileAlsoHoldsOneInTheBaseLanguage() {
    var brazilian = rendition(1, "Portuguese (Brazil)").languageTag(Optional.of("pt-BR")).build();

    var session =
        sessionOf(
            always(Language.PT_BR),
            Stream.of(rendition(0, "Portuguese").languageTag(Optional.of("pt")).build(), brazilian),
            originalQualityOptions());

    assertThat(session.getStartingSubtitleRendition()).contains(brazilian);
  }

  @Test
  @DisplayName(
      "Should direct-play without a subtitle when no subtitle language applies and the track that"
          + " the file flags default has no language")
  void shouldDirectPlayWithoutASubtitleWhenNoLanguageAppliesAndTheDefaultTrackHasNoLanguage() {
    var session =
        startedOn(
            always(Language.IT),
            Stream.of(
                rendition(0, "Unknown").isDefault(true).build(),
                englishRendition().trackNumber(1).build()),
            directPlayableFileWith(
                subtitleStream("eng").language(Optional.empty()).isDefault(true),
                subtitleStream("eng")));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should direct-play without a subtitle when the only track in the language is forced")
  void shouldDirectPlayWithoutASubtitleWhenTheOnlyTrackInTheLanguageIsForced() {
    var session =
        sessionOf(
            always(Language.FR),
            Stream.of(englishRendition().build(), frenchRendition().forced(true).build()),
            originalQualityOptions());

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should direct-play without a subtitle when no subtitle extraction of the file is stored yet")
  void shouldDirectPlayWithoutASubtitleWhenNoSubtitleExtractionOfTheFileIsStoredYet() {
    var session = sessionOf(always(Language.FR), Stream.of(), originalQualityOptions());

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should start the subtitle in an HLS stream session when the format attempt may not"
          + " direct-play")
  void shouldStartTheSubtitleInAnHlsStreamSessionWhenTheFormatAttemptMayNotDirectPlay() {
    var french = frenchRendition().build();
    var rig =
        new AudioSessionRig(
            preferring(always(Language.FR)),
            (_, _) -> StreamSessionSubtitles.of(ATTEMPT_ID, List.of(french)));

    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO), subtitleStream("fre"))
                .probe(directPlayableProbeBuilder())
                .declaration(directPlayDeclaration()));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  // Issue #508: the viewer's subtitle choice names its track by its position among the file's
  // subtitle tracks.
  @Test
  @DisplayName("Should start on the track that the viewer chose when the stream session serves it")
  void shouldStartOnTheTrackThatTheViewerChoseWhenTheStreamSessionServesIt() {
    var english = englishRendition().build();

    var session =
        startedOn(
            always(Language.FR),
            Stream.of(english, frenchRendition().build()),
            fileWithTheViewersChoiceOf(0));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.HLS);
    assertThat(session.getStartingSubtitleRendition()).contains(english);
  }

  @Test
  @DisplayName("Should start on a forced track when the viewer chose it")
  void shouldStartOnAForcedTrackWhenTheViewerChoseIt() {
    var forced = rendition(2, "English Forced").languageTag(Optional.of("en")).forced(true).build();
    var preference = always(Language.FR).subtitleMode(SubtitlePreferenceMode.OFF);

    var session =
        startedOn(
            preference,
            Stream.of(englishRendition().build(), forced),
            fileWithTheViewersChoiceOf(2));

    assertThat(session.getStartingSubtitleRendition()).contains(forced);
  }

  // An image track holds position 1, so the French track's position differs from its number in
  // the subtitle extraction.
  @Test
  @DisplayName(
      "Should start on the track at the chosen position when its extraction number differs from"
          + " its position")
  void shouldStartOnTheTrackAtTheChosenPositionWhenItsExtractionNumberDiffersFromItsPosition() {
    var french = rendition(1, "French").position(2).languageTag(Optional.of("fr")).build();

    var session =
        startedOn(
            always(Language.EN),
            Stream.of(englishRendition().build(), french),
            fileWithTheViewersChoiceOf(2));

    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  @Test
  @DisplayName(
      "Should start no subtitle rendition when the viewer turned subtitles off, whatever the"
          + " subtitle mode")
  void shouldStartNoSubtitleRenditionWhenTheViewerTurnedSubtitlesOffWhateverTheSubtitleMode() {
    var session =
        startedOn(
            always(Language.FR),
            Stream.of(englishRendition().build(), frenchRendition().build()),
            directPlayableFileWith(subtitleStream("eng"), subtitleStream("fre"))
                .subtitleTrackChoice(new SubtitleTrackChoice.Off()));

    assertThat(session.getStartingSubtitleRendition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should follow the Profile's preferences when the stream session does not serve the track"
          + " that the viewer chose")
  void shouldFollowTheProfilesPreferencesWhenTheStreamSessionDoesNotServeTheChosenTrack() {
    var french = frenchRendition().build();

    var session =
        startedOn(
            always(Language.FR),
            Stream.of(englishRendition().build(), french),
            fileWithTheViewersChoiceOf(9));

    assertThat(session.getStartingSubtitleRendition()).contains(french);
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder fileWithTheViewersChoiceOf(
      int subtitleTrackPosition) {
    return directPlayableFileWith(subtitleStream("eng"), subtitleStream("fre"))
        .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(subtitleTrackPosition));
  }

  private static StreamSession sessionOf(
      LanguagePreference.LanguagePreferenceBuilder preference,
      Stream<SubtitleRendition> renditions,
      StreamingOptions.StreamingOptionsBuilder options) {
    return startedOn(
        preference,
        renditions,
        directPlayableFileWith(subtitleStream("eng"), subtitleStream("fre")).options(options));
  }

  private static StreamSession startedOn(
      LanguagePreference.LanguagePreferenceBuilder preference,
      Stream<SubtitleRendition> renditions,
      AudioSessionRig.SessionRequest.SessionRequestBuilder file) {
    var served = renditions.toList();
    var rig =
        new AudioSessionRig(
            preferring(preference), (_, _) -> StreamSessionSubtitles.of(ATTEMPT_ID, served));
    return rig.createSession(file);
  }

  // English AAC audio and the subtitle streams, in a file that the declaration direct-plays.
  private static AudioSessionRig.SessionRequest.SessionRequestBuilder directPlayableFileWith(
      StreamInfo.StreamInfoBuilder... subtitles) {
    var tracks = new ArrayList<StreamInfo.StreamInfoBuilder>(List.of(english("aac", STEREO)));
    tracks.addAll(List.of(subtitles));
    return sessionWith(tracks)
        .probe(directPlayableProbeBuilder())
        .options(originalQualityOptions())
        .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
        .declaration(directPlayDeclaration());
  }

  private static PlaybackLanguagePreferences preferring(
      LanguagePreference.LanguagePreferenceBuilder preference) {
    var built = preference.build();
    return (_, _) -> built;
  }

  // The Profile's subtitle languages, the overrides' first, as the language preference orders them.
  private static LanguagePreference.LanguagePreferenceBuilder always(Language... languages) {
    return noLanguagePreferenceBuilder()
        .subtitleLanguage(Optional.of(languages[0]))
        .subtitleLanguages(List.of(languages))
        .subtitleMode(SubtitlePreferenceMode.ALWAYS);
  }

  private static StreamingOptions.StreamingOptionsBuilder originalQualityOptions() {
    return StreamingOptions.builder().quality(VideoQuality.ORIGINAL);
  }

  private static ClientCapabilityDeclaration directPlayDeclaration() {
    var matroska = List.of(SourceContainer.MATROSKA);
    return ClientCapabilityDeclaration.builder()
        .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
        .audio(List.of(aacEntryBuilder().directPlayContainers(matroska).build()))
        .selectsAudioTrackInDirectPlay(true)
        .build();
  }

  private static StreamInfo.StreamInfoBuilder subtitleStream(String language) {
    return StreamInfo.builder()
        .codecType("subtitle")
        .codec(Optional.of("subrip"))
        .language(Optional.of(language));
  }

  private static SubtitleRendition.SubtitleRenditionBuilder englishRendition() {
    return rendition(0, "English").languageTag(Optional.of("en"));
  }

  private static SubtitleRendition.SubtitleRenditionBuilder frenchRendition() {
    return rendition(1, "French").languageTag(Optional.of("fr"));
  }

  // A file without image tracks, where each track's position is its extraction number.
  private static SubtitleRendition.SubtitleRenditionBuilder rendition(
      int trackNumber, String name) {
    return SubtitleRendition.builder()
        .trackNumber(trackNumber)
        .position(trackNumber)
        .name(new RenditionName(name, Set.of()))
        .languageTag(Optional.empty());
  }
}
