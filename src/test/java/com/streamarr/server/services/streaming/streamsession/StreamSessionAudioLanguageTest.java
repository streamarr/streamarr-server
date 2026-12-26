package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.language.LanguageOverrideChange;
import com.streamarr.server.domain.language.OverrideFieldChange;
import com.streamarr.server.domain.language.ProfileLanguagePreferences;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ChannelLayout;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeLanguagePreferenceRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeProfileRepository;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.language.LanguagePreferenceService;
import com.streamarr.server.services.language.SetLanguageOverrideCommand;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Stream Session Audio Language Tests")
class StreamSessionAudioLanguageTest {

  private final FakeMovieRepository movies = new FakeMovieRepository();
  private final FakeSeriesRepository seriesRepository = new FakeSeriesRepository();
  private final FakeSeasonRepository seasons = new FakeSeasonRepository();
  private final FakeEpisodeRepository episodes = new FakeEpisodeRepository();
  private final UUID profileId = UUID.randomUUID();
  private final AuthenticatedIdentity viewer =
      AuthenticatedIdentityFixture.profileScopedBuilder().profileId(profileId).build();
  private StreamSessionServiceRig rig;
  private StreamSessionService service;
  private FakeMediaFileRepository mediaFileRepository;
  private FakeMediaFileContainerInfoRepository probeResults;
  private LanguagePreferenceService languages;
  private Episode episode;

  @BeforeEach
  void preferEnglishThenGermanForAnEpisodeWithEnglishAndJapaneseTracks() {
    languages =
        new LanguagePreferenceService(
            new FakeAuthorizationService(viewer),
            new FakeProfileRepository(),
            new FakeLanguagePreferenceRepository(movies, seriesRepository, seasons, episodes),
            movies,
            seriesRepository,
            seasons,
            episodes,
            everyTitleVisible());
    rig = StreamSessionServiceRig.builder().languagePreferences(languages).build();
    service = rig.service();
    mediaFileRepository = rig.mediaFiles();
    probeResults = rig.probeResults();
    var series = seriesRepository.save(MediaEntityFixture.buildSeries("Series"));
    var season = MediaEntityFixture.buildSeason("Season 1", 1);
    season.setSeries(series);
    seasons.save(season);
    var unsavedEpisode = MediaEntityFixture.buildEpisode("Episode 1", 1);
    unsavedEpisode.setSeason(season);
    episode = episodes.save(unsavedEpisode);
    languages.setProfilePreferences(
        viewer,
        ProfileLanguagePreferences.builder()
            .audioLanguages(List.of(Language.EN, Language.DE))
            .build());
    useAudioTracks(
        audioTrack(1, "eng").build(),
        audioTrack(2, "jpn").build(),
        audioTrack(3, "fre").comment(Optional.of(true)).build());
  }

  @Test
  @DisplayName(
      "Should play the Japanese track when the series overrides the audio although the Profile"
          + " lists English first")
  void shouldPlayTheJapaneseTrackWhenTheSeriesOverridesTheAudio() {
    overrideAudio(episode.getSeason().getSeries().getId(), Language.JA);

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should play the Profile's first language when no override names one")
  void shouldPlayTheProfilesFirstLanguageWhenNoOverrideNamesOne() {
    useAudioTracks(audioTrack(1, "jpn").build(), audioTrack(2, "en").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should try the next language when the file holds no track in the first")
  void shouldTryTheNextLanguageWhenTheFileHoldsNoTrackInTheFirst() {
    overrideAudio(episode.getId(), Language.KO);
    useAudioTracks(audioTrack(1, "jpn").build(), audioTrack(2, "ger").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should play the file's first audio track when the file holds none of the languages")
  void shouldPlayTheFilesFirstAudioTrackWhenTheFileHoldsNoneOfTheLanguages() {
    useAudioTracks(audioTrack(1, "jpn").build(), audioTrack(2, "kor").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(1);
  }

  @Test
  @DisplayName(
      "Should play the file's default audio track when the file holds none of the languages")
  void shouldPlayTheFilesDefaultAudioTrackWhenTheFileHoldsNoneOfTheLanguages() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "kor").isDefault(true).build(),
        audioTrack(3, "ita").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName(
      "Should play the next track when the file's first track is a commentary and no language"
          + " matches")
  void shouldPlayTheNextTrackWhenTheFilesFirstTrackIsACommentaryAndNoLanguageMatches() {
    useAudioTracks(
        audioTrack(1, "jpn").comment(Optional.of(true)).isDefault(true).build(),
        audioTrack(2, "kor").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should play a regional track when the preferred language names its base language")
  void shouldPlayARegionalTrackWhenThePreferredLanguageNamesItsBaseLanguage() {
    overrideAudio(episode.getId(), Language.PT);
    useAudioTracks(audioTrack(1, "eng").build(), audioTrack(2, "pt-BR").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should play the exact regional track when a track of the base language comes first")
  void shouldPlayTheExactRegionalTrackWhenATrackOfTheBaseLanguageComesFirst() {
    overrideAudio(episode.getId(), Language.PT_BR);
    useAudioTracks(audioTrack(1, "por").build(), audioTrack(2, "pt-BR").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should play the session's own language when the file belongs to no title")
  void shouldPlayTheSessionsOwnLanguageWhenTheFileBelongsToNoTitle() {
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(file.getId(), profileId)
                    .options(
                        StreamingOptions.builder()
                            .quality(VideoQuality.AUTO)
                            .audioLanguage(Language.JA)
                            .build())
                    .build()));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  // ADR 0043: the Profile's preferences come before the file's default, with or without a title.
  @Test
  @DisplayName(
      "Should play the Profile's first language when the file belongs to no title and the session"
          + " names none")
  void shouldPlayTheProfilesFirstLanguageWhenTheFileBelongsToNoTitleAndTheSessionNamesNone() {
    useAudioTracks(audioTrack(1, "jpn").isDefault(true).build(), audioTrack(2, "eng").build());
    var file = seedMediaFile();

    var session =
        accepted(
            service.createSession(
                createStreamSessionCommandBuilder(file.getId(), profileId).build()));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should name no audio stream when the session carries no audio")
  void shouldNameNoAudioStreamWhenTheSessionCarriesNoAudio() {
    useAudioTracks(StreamInfo.builder().index(1).codecType("audio").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioDecision().mode()).isEqualTo(AudioMode.NONE);
    assertThat(session.getTranscodeDecision().audioStreamIndex()).isEmpty();
  }

  @Test
  @DisplayName("Should play the session's own language when it names one over an episode override")
  void shouldPlayTheSessionsOwnLanguageWhenItNamesOneOverAnEpisodeOverride() {
    overrideAudio(episode.getId(), Language.EN);

    var session =
        createEpisodeSession(
            StreamingOptions.builder().quality(VideoQuality.AUTO).audioLanguage(Language.JA));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should pass over a commentary track when it is the only track in a language")
  void shouldPassOverACommentaryTrackWhenItIsTheOnlyTrackInALanguage() {
    overrideAudio(episode.getId(), Language.FR);

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(1);
  }

  @Test
  @DisplayName("Should pass over an audio description track when it is in the preferred language")
  void shouldPassOverAnAudioDescriptionTrackWhenItIsInThePreferredLanguage() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "eng")
            .audioProperties(
                Optional.of(AudioStreamProperties.builder().visualImpaired(true).build()))
            .build(),
        audioTrack(3, "eng").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(3);
  }

  // ADR 0043: a track whose title marks a commentary counts as flagged for the default track.
  @Test
  @DisplayName(
      "Should pass over a track whose title marks a commentary when it is in the preferred"
          + " language")
  void shouldPassOverATrackWhoseTitleMarksACommentaryWhenItIsInThePreferredLanguage() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "eng").title(Optional.of("Director's Commentary")).build(),
        audioTrack(3, "eng").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(3);
  }

  // ADR 0043: without a title, a handler name that is not generic marks the track.
  @Test
  @DisplayName(
      "Should pass over a track whose handler name marks an audio description when it has no"
          + " title")
  void shouldPassOverATrackWhoseHandlerNameMarksAnAudioDescriptionWhenItHasNoTitle() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "eng").handlerName(Optional.of("Descriptive audio")).build(),
        audioTrack(3, "eng").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(3);
  }

  // A blank title is no title, so the handler name marks the track.
  @Test
  @DisplayName(
      "Should pass over a track whose handler name marks an audio description when its title is"
          + " blank")
  void shouldPassOverATrackWhoseHandlerNameMarksAnAudioDescriptionWhenItsTitleIsBlank() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "eng")
            .title(Optional.of(""))
            .handlerName(Optional.of("Descriptive audio"))
            .build(),
        audioTrack(3, "eng").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(3);
  }

  // ADR 0043: a generic handler name marks nothing, even when it holds a commentary word.
  @Test
  @DisplayName(
      "Should play a track whose generic handler name holds a commentary word when it has no"
          + " title")
  void shouldPlayATrackWhoseGenericHandlerNameHoldsACommentaryWordWhenItHasNoTitle() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        audioTrack(2, "eng").handlerName(Optional.of("Gestionnaire de commentaire")).build(),
        audioTrack(3, "eng").build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  // ADR 0043: a dependent track played alone carries only what a receiver mixes in.
  @Test
  @DisplayName(
      "Should play a complete audio description track when the only other track is dependent")
  void shouldPlayACompleteAudioDescriptionTrackWhenTheOnlyOtherTrackIsDependent() {
    useAudioTracks(
        audioTrack(1, "eng")
            .audioProperties(Optional.of(AudioStreamProperties.builder().dependent(true).build()))
            .build(),
        audioTrack(2, "eng")
            .audioProperties(
                Optional.of(AudioStreamProperties.builder().descriptions(true).build()))
            .build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
  }

  @Test
  @DisplayName("Should describe the chosen track's codec when the chosen track is not the first")
  void shouldDescribeTheChosenTracksCodecWhenTheChosenTrackIsNotTheFirst() {
    useAudioTracks(
        audioTrack(1, "jpn").build(),
        ProbeFixture.audioStreamBuilder("ac3")
            .index(2)
            .language(Optional.of("eng"))
            .channels(OptionalInt.of(6))
            .build());

    var session = createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO));

    assertThat(session.getTranscodeDecision().audioStreamIndex()).hasValue(2);
    assertThat(session.getMediaProbe().audioCodec()).isEqualTo("ac3");
    assertThat(session.getMediaProbe().audioChannels()).hasValue(6);
  }

  // ADR 0050: AAC encodes a 7.0 track in 5.0, so the encode must read the chosen track's layout.
  @Test
  @DisplayName(
      "Should encode the chosen track's layout when the chosen track is not the first audio"
          + " track")
  void shouldEncodeTheChosenTracksLayoutWhenTheChosenTrackIsNotTheFirstAudioTrack() {
    useAudioTracks(
        audioTrack(1, "jpn")
            .audioProperties(
                Optional.of(
                    AudioStreamProperties.builder().channelLayout(Optional.of("stereo")).build()))
            .build(),
        ProbeFixture.audioStreamBuilder("dts")
            .index(2)
            .language(Optional.of("eng"))
            .channels(OptionalInt.of(7))
            .audioProperties(
                Optional.of(
                    AudioStreamProperties.builder().channelLayout(Optional.of("7.0")).build()))
            .build());
    var declaration =
        defaultDeclarationBuilder()
            .audio(List.of(aacEntryBuilder().maxChannels(8).build()))
            .build();

    var session =
        createEpisodeSession(StreamingOptions.builder().quality(VideoQuality.AUTO), declaration);

    assertThat(session.getTranscodeDecision().audioDecision())
        .isEqualTo(
            AudioDecision.builder()
                .mode(AudioMode.TRANSCODE)
                .codec("aac")
                .channels(5)
                .channelLayout(Optional.of(ChannelLayout.FIVE_POINT_ZERO))
                .bitrate(384_000L)
                .build());
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private void overrideAudio(UUID titleId, Language language) {
    languages.setLanguageOverride(
        viewer,
        SetLanguageOverrideCommand.builder()
            .itemId(titleId)
            .change(
                LanguageOverrideChange.builder()
                    .audioLanguage(OverrideFieldChange.replaceWith(Optional.of(language)))
                    .build())
            .build());
  }

  private StreamInfo.StreamInfoBuilder audioTrack(int index, String language) {
    return ProbeFixture.audioStreamBuilder("aac")
        .index(index)
        .language(Optional.of(language))
        .channels(OptionalInt.of(2));
  }

  private void useAudioTracks(StreamInfo... audioTracks) {
    var probe = ProbeFixture.completeProbe(defaultProbeBuilder().build());
    var streams = new ArrayList<StreamInfo>();
    streams.add(probe.streams().getFirst());
    streams.addAll(List.of(audioTracks));
    probeResults.setDefaultOutcome(
        ProbeOutcome.Success.builder()
            .container(probe.container())
            .streams(streams)
            .keyframes(probe.keyframes())
            .chosenVideoStream(probe.chosenVideoStream())
            .streamTitlesOmitted(probe.streamTitlesOmitted())
            .build());
  }

  private StreamSession createEpisodeSession(StreamingOptions.StreamingOptionsBuilder options) {
    return createEpisodeSession(options, defaultDeclarationBuilder().build());
  }

  private StreamSession createEpisodeSession(
      StreamingOptions.StreamingOptionsBuilder options, ClientCapabilityDeclaration declaration) {
    var file =
        mediaFileRepository.save(
            MediaFile.builder()
                .mediaId(episode.getId())
                .filepathUri("file:///media/series/episode.mkv")
                .filename("episode.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(file.getId(), profileId)
                .options(options.build())
                .capabilityDeclaration(declaration)
                .build()));
  }
}
