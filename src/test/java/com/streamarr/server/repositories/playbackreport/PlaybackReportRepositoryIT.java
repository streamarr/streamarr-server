package com.streamarr.server.repositories.playbackreport;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.everyDeclaredValueBuilder;
import static com.streamarr.server.fixtures.PlaybackReportFixture.newReportBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.everyFigureBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.tvFiguresBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownDisplayBuilder;
import static com.streamarr.server.fixtures.PlayerFiguresFixture.unknownFiguresBuilder;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.BaseCollectable;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.pagination.PaginationDirection;
import com.streamarr.server.domain.pagination.Seek;
import com.streamarr.server.domain.playbackreport.NewPlaybackReport;
import com.streamarr.server.domain.playbackreport.PlaybackReportSubmission;
import com.streamarr.server.domain.playbackreport.PlayerFigures;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudio;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerAudioOutput;
import com.streamarr.server.domain.playbackreport.PlayerFigures.PlayerChannelLayout;
import com.streamarr.server.domain.playbackreport.PlayerFigures.QualityStep;
import com.streamarr.server.domain.playbackreport.PlayerHdrMode;
import com.streamarr.server.domain.playbackreport.ReportedMedia;
import com.streamarr.server.domain.playbackreport.ReportedMedia.EpisodePlace;
import com.streamarr.server.domain.playbackreport.StoredPlaybackReport;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.playbackreport.PlaybackReportList;
import com.streamarr.server.support.AuthTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("IntegrationTest")
@DisplayName("Playback Report Repository Integration Tests")
class PlaybackReportRepositoryIT extends AbstractIntegrationTest {

  // Recent enough that the retention sweep, which can fire during the suite, never deletes it.
  private static final Instant SHARED_AT = Instant.now().truncatedTo(ChronoUnit.MICROS);

  @Autowired private PlaybackReportRepository repository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;
  @Autowired private AuthTestSupport auth;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;

  private AuthTestSupport.TestIdentity viewer;
  private Library library;
  private MediaFile mediaFile;

  @BeforeEach
  void createViewerAndMediaFile() {
    viewer = auth.createIdentity();
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    mediaFile =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.MATCHED)
                .filename("report.mkv")
                .filepathUri("file:///library/" + UUID.randomUUID() + ".mkv")
                .size(1234)
                .build());
  }

  @AfterEach
  void deleteViewer() {
    auth.deleteIdentity(viewer);
  }

  @Test
  @DisplayName("Should read back every value when a report is saved")
  void shouldReadBackEveryValueWhenAReportIsSaved() {
    var report =
        reportBuilder()
            .note(Optional.of("Stutters every few seconds. 🎬"))
            .player(everyFigureBuilder().build())
            .capabilityDeclaration(Optional.of(everyDeclaredValueBuilder().build()))
            .build();

    var id = save(report);

    assertThat(repository.findById(id))
        .contains(
            StoredPlaybackReport.builder()
                .id(id)
                .sharedAt(SHARED_AT)
                .readAt(Optional.empty())
                .profileId(viewer.profile().getId())
                .profileName(viewer.profile().getName())
                .playbackSessionId(report.playbackSessionId())
                .streamSessionId(report.streamSessionId())
                .mediaFileId(Optional.of(mediaFile.getId()))
                .note(report.note())
                .decidedPlayback(report.decidedPlayback())
                .player(report.player())
                .capabilityDeclaration(report.capabilityDeclaration())
                .build());
  }

  @Test
  @DisplayName("Should read back no figure and no declaration when a report holds none")
  void shouldReadBackNoFigureAndNoDeclarationWhenAReportHoldsNone() {
    var report = reportBuilder().capabilityDeclaration(Optional.empty()).build();

    var id = save(report);

    var stored = repository.findById(id).orElseThrow();
    assertThat(stored.player()).isEqualTo(unknownFiguresBuilder().build());
    assertThat(stored.capabilityDeclaration()).isEmpty();
    assertThat(stored.note()).isEmpty();
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("partlyKnownFigures")
  @DisplayName("Should read back the figures when the player knew only a part of a group")
  void shouldReadBackTheFiguresWhenThePlayerKnewOnlyAPartOfAGroup(PlayerFigures figures) {
    var id = save(reportBuilder().player(figures).build());

    assertThat(repository.findById(id)).map(StoredPlaybackReport::player).contains(figures);
  }

  static Stream<Arguments> partlyKnownFigures() {
    return Stream.of(
        Arguments.argumentSet(
            "a quality step without a height",
            unknownFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(2)
                            .count(4)
                            .height(OptionalInt.empty())
                            .bitrate(8_000_000)
                            .build()))
                .build()),
        Arguments.argumentSet(
            "audio with its codec alone",
            unknownFiguresBuilder()
                .audio(
                    Optional.of(
                        PlayerAudio.builder()
                            .codec("eac3")
                            .channels(OptionalInt.empty())
                            .channelLayout(Optional.empty())
                            .dolbyAtmos(Optional.empty())
                            .build()))
                .build()),
        Arguments.argumentSet(
            "a channel layout without a channel count",
            unknownFiguresBuilder()
                .audio(
                    Optional.of(
                        PlayerAudio.builder()
                            .codec("eac3")
                            .channels(OptionalInt.empty())
                            .channelLayout(Optional.of(new PlayerChannelLayout(5, 1, 2)))
                            .dolbyAtmos(Optional.empty())
                            .build()))
                .build()),
        Arguments.argumentSet(
            "a display that names HDR alone",
            unknownFiguresBuilder()
                .display(
                    Optional.of(
                        unknownDisplayBuilder().hdrMode(Optional.of(PlayerHdrMode.HDR)).build()))
                .build()),
        Arguments.argumentSet(
            "an audio output without a channel count",
            unknownFiguresBuilder()
                .audioOutput(Optional.of(new PlayerAudioOutput("AirPlay", OptionalInt.empty())))
                .build()));
  }

  @Test
  @DisplayName("Should read back no display when the TV reported none of its figures")
  void shouldReadBackNoDisplayWhenTheTvReportedNoneOfItsFigures() {
    var figures = tvFiguresBuilder().display(Optional.of(unknownDisplayBuilder().build())).build();

    var id = save(reportBuilder().player(figures).build());

    assertThat(repository.findById(id))
        .map(StoredPlaybackReport::player)
        .contains(figures.toBuilder().display(Optional.empty()).build());
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("figuresThatContradict")
  @DisplayName("Should refuse a report when its figures contradict each other")
  void shouldRefuseAReportWhenItsFiguresContradictEachOther(
      PlayerFigures figures, String constraint) {
    var report = reportBuilder().player(figures).build();

    assertThatThrownBy(() -> save(report))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining(constraint);
  }

  static Stream<Arguments> figuresThatContradict() {
    return Stream.of(
        Arguments.argumentSet(
            "a display with a width but no height",
            unknownFiguresBuilder()
                .display(Optional.of(unknownDisplayBuilder().width(OptionalInt.of(3840)).build()))
                .build(),
            "chk_playback_report_display_size"),
        Arguments.argumentSet(
            "a channel layout that does not add up to the channels",
            withAudio(audio -> audio.channelLayout(Optional.of(new PlayerChannelLayout(5, 1, 2)))),
            "chk_playback_report_audio_channel_layout"),
        Arguments.argumentSet(
            "a quality step above its count",
            unknownFiguresBuilder()
                .qualityStep(
                    Optional.of(
                        QualityStep.builder()
                            .number(4)
                            .count(3)
                            .height(OptionalInt.empty())
                            .bitrate(1)
                            .build()))
                .build(),
            "chk_playback_report_quality_step"));
  }

  @Test
  @DisplayName(
      "Should read a declaration when it was stored without a later field and with an earlier one")
  void shouldReadADeclarationWhenItWasStoredWithoutALaterFieldAndWithAnEarlierOne() {
    var id = save(reportBuilder().build());
    storeDeclaration(
        id,
        """
        {
          "video": [{
            "codecFamily": "H264", "codecProfiles": [{"profile": "H264_HIGH", "maxLevel": 52, "maxTier": null}],
            "maxBitDepth": 8, "maxWidth": 1920, "maxHeight": 1080, "maxFrameRate": 60.0,
            "hls": true
          }],
          "audio": [{"codec": "AAC", "hls": true}]
        }
        """);

    var declaration = repository.findById(id).flatMap(StoredPlaybackReport::capabilityDeclaration);

    assertThat(declaration)
        .hasValueSatisfying(read -> {
          assertThat(read.video())
              .singleElement()
              .satisfies(entry -> {
                assertThat(entry.compatibleBases()).isEmpty();
                assertThat(entry.dolbyVisionProfiles()).isEmpty();
                assertThat(entry.directPlayContainers()).isEmpty();
                assertThat(entry.directPlaySampleEntries()).isEmpty();
              });
          assertThat(read.audio())
              .singleElement()
              .extracting(AudioCapabilityEntry::directPlayContainers)
              .isEqualTo(List.of());
          assertThat(read.selectsAudioTrackInDirectPlay()).isFalse();
          assertThat(read.subtitleLayerFormats()).isEmpty();
        });
  }

  @Test
  @DisplayName("Should find only the Profile's own reports when asked for a Profile's reports")
  void shouldFindOnlyTheProfilesOwnReportsWhenAskedForAProfilesReports() {
    var otherViewer = auth.createIdentity();
    var own = List.of(save(reportBuilder().build()), save(reportBuilder().build()));
    save(reportBuilder().profileId(otherViewer.profile().getId()).build());

    assertThat(repository.lockIdsByProfileId(viewer.profile().getId()))
        .containsExactlyInAnyOrderElementsOf(own);
    auth.deleteIdentity(otherViewer);
  }

  @Test
  @DisplayName("Should return the rows that the list has when asked for reports by ID")
  void shouldReturnTheRowsThatTheListHasWhenAskedForReportsById() {
    var asked = List.of(save(reportBuilder().build()), save(reportBuilder().build()));
    save(reportBuilder().build());
    var listed =
        repository
            .rowsBeyond(
                new Seek(
                    PlaybackReportList.NEWEST_FIRST,
                    Optional.empty(),
                    PaginationDirection.FORWARD,
                    10,
                    false))
            .stream()
            .filter(row -> asked.contains(row.item().id()))
            .toList();

    assertThat(
            repository.rowsWithIds(List.of(asked.getFirst(), asked.getLast(), UUID.randomUUID())))
        .hasSize(2)
        .containsExactlyInAnyOrderElementsOf(listed);
  }

  @Test
  @DisplayName("Should find a submission's report only for its Profile and playback session")
  void shouldFindASubmissionsReportOnlyForItsProfileAndPlaybackSession() {
    var report = reportBuilder().build();
    var id = save(report);
    assertThat(repository.findIdOfSubmission(submissionOf(report).build())).contains(id);
    assertThat(
            List.of(
                submissionOf(report).profileId(UUID.randomUUID()).build(),
                submissionOf(report).playbackSessionId(UUID.randomUUID()).build(),
                submissionOf(report).submissionId(UUID.randomUUID()).build()))
        .hasSize(3)
        .allSatisfy(other -> assertThat(repository.findIdOfSubmission(other)).isEmpty());
  }

  @Test
  @DisplayName("Should refuse a second report only when it repeats the whole submission")
  void shouldRefuseASecondReportOnlyWhenItRepeatsTheWholeSubmission() {
    var otherViewer = auth.createIdentity();
    var report = reportBuilder().build();
    save(report);

    assertThatThrownBy(() -> save(report))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("uq_playback_report_submission");
    assertThat(save(report.toBuilder().playbackSessionId(UUID.randomUUID()).build())).isNotNull();
    assertThat(save(report.toBuilder().profileId(otherViewer.profile().getId()).build()))
        .isNotNull();
    auth.deleteIdentity(otherViewer);
  }

  @Test
  @DisplayName("Should count the Profile's own reports that it shared after the instant")
  void shouldCountTheProfilesOwnReportsThatItSharedAfterTheInstant() {
    var otherViewer = auth.createIdentity();
    save(reportBuilder().sharedAt(SHARED_AT.minusSeconds(1)).build());
    save(reportBuilder().build());
    save(reportBuilder().profileId(otherViewer.profile().getId()).build());

    var profileId = viewer.profile().getId();
    assertThat(repository.countSharedSince(profileId, SHARED_AT.minusSeconds(2))).isEqualTo(2);
    assertThat(repository.countSharedSince(profileId, SHARED_AT.minusSeconds(1))).isEqualTo(1);
    auth.deleteIdentity(otherViewer);
  }

  @Test
  @DisplayName("Should keep the first read time when a report is marked read twice")
  void shouldKeepTheFirstReadTimeWhenAReportIsMarkedReadTwice() {
    var read = save(reportBuilder().build());
    var other = save(reportBuilder().build());
    var unreadBefore = repository.countUnread();

    markRead(read, SHARED_AT.plusSeconds(60));
    markRead(read, SHARED_AT.plusSeconds(120));

    assertThat(repository.findById(read).orElseThrow().readAt())
        .contains(SHARED_AT.plusSeconds(60));
    assertThat(repository.findById(other).orElseThrow().readAt()).isEmpty();
    assertThat(repository.countUnread()).isEqualTo(unreadBefore - 1);
  }

  @Test
  @DisplayName("Should keep a report without its media file when the media file is removed")
  void shouldKeepAReportWithoutItsMediaFileWhenTheMediaFileIsRemoved() {
    var stored = save(reportBuilder().build());

    mediaFileRepository.deleteById(mediaFile.getId());
    var storedAfterwards = save(reportBuilder().build());

    assertThat(repository.findById(stored).orElseThrow().mediaFileId()).isEmpty();
    assertThat(repository.findById(storedAfterwards).orElseThrow().mediaFileId()).isEmpty();
  }

  @Test
  @DisplayName("Should delete a report when its Profile is deleted")
  void shouldDeleteAReportWhenItsProfileIsDeleted() {
    var otherViewer = auth.createIdentity();
    var id = save(reportBuilder().profileId(otherViewer.profile().getId()).build());

    auth.deleteIdentity(otherViewer);

    assertThat(repository.findById(id)).isEmpty();
  }

  @Test
  @DisplayName("Should delete only the reports shared before the cutoff")
  void shouldDeleteOnlyTheReportsSharedBeforeTheCutoff() {
    // Older than every other test's reports, and never committed, so no retention sweep sees them.
    var cutoff = Instant.parse("2001-01-01T00:00:00Z");
    transactionTemplate.executeWithoutResult(transaction -> {
      transaction.setRollbackOnly();
      var before =
          repository.save(reportBuilder().sharedAt(cutoff.minus(1, ChronoUnit.MICROS)).build());
      var atTheCutoff = repository.save(reportBuilder().sharedAt(cutoff).build());

      assertThat(repository.deleteSharedBefore(cutoff, 10, Duration.ofSeconds(10)))
          .containsExactly(before);
      assertThat(repository.findById(before)).isEmpty();
      assertThat(repository.findById(atTheCutoff)).isPresent();
    });
  }

  @Test
  @DisplayName("Should name the movie when the media file belongs to one")
  void shouldNameTheMovieWhenTheMediaFileBelongsToOne() {
    var movie =
        movieRepository.saveAndFlush(Movie.builder().title("Everlight").library(library).build());
    matchTo(movie);

    assertThat(repository.findMediaOf(mediaFile.getId()))
        .contains(new ReportedMedia("Everlight", Optional.empty()));
  }

  @Test
  @DisplayName(
      "Should name the series with the season and episode numbers when the media file belongs to an"
          + " episode")
  void shouldNameTheSeriesWithTheNumbersWhenTheMediaFileBelongsToAnEpisode() {
    matchTo(episodeOf("Northern Line"));

    assertThat(repository.findMediaOf(mediaFile.getId()))
        .contains(new ReportedMedia("Northern Line", Optional.of(new EpisodePlace(2, 5))));
  }

  @Test
  @DisplayName("Should name nothing when the media file has no matched title")
  void shouldNameNothingWhenTheMediaFileHasNoMatchedTitle() {
    assertThat(repository.findMediaOf(mediaFile.getId())).isEmpty();
    assertThat(repository.findMediaOf(UUID.randomUUID())).isEmpty();

    matchTo(seriesRepository.saveAndFlush(seriesNamed("Northern Line")));

    assertThat(repository.findMediaOf(mediaFile.getId())).isEmpty();

    matchTo(episodeOf(null));

    assertThat(repository.findMediaOf(mediaFile.getId())).isEmpty();

    matchTo(episodeOf(" "));

    assertThat(repository.findMediaOf(mediaFile.getId())).isEmpty();
  }

  /** Season 2, episode 5 of a series with the title; the episode and its season have their own. */
  private Episode episodeOf(String seriesTitle) {
    var series = seriesRepository.saveAndFlush(seriesNamed(seriesTitle));
    var season =
        seasonRepository.saveAndFlush(
            Season.builder()
                .title("Season Two")
                .seasonNumber(2)
                .series(series)
                .library(library)
                .build());
    return episodeRepository.saveAndFlush(
        Episode.builder()
            .title("Breakage")
            .episodeNumber(5)
            .season(season)
            .library(library)
            .build());
  }

  private Series seriesNamed(String title) {
    return Series.builder().title(title).library(library).build();
  }

  private void matchTo(BaseCollectable<?> media) {
    mediaFile.setMediaId(media.getId());
    mediaFile = mediaFileRepository.saveAndFlush(mediaFile);
  }

  private NewPlaybackReport.NewPlaybackReportBuilder reportBuilder() {
    return newReportBuilder()
        .sharedAt(SHARED_AT)
        .profileId(viewer.profile().getId())
        .mediaFileId(mediaFile.getId());
  }

  private static PlaybackReportSubmission.PlaybackReportSubmissionBuilder submissionOf(
      NewPlaybackReport report) {
    return PlaybackReportSubmission.builder()
        .profileId(report.profileId())
        .playbackSessionId(report.playbackSessionId())
        .submissionId(report.submissionId());
  }

  private UUID save(NewPlaybackReport report) {
    return transactionTemplate.execute(_ -> repository.save(report));
  }

  private void markRead(UUID reportId, Instant readAt) {
    transactionTemplate.executeWithoutResult(_ -> repository.markRead(reportId, readAt));
  }

  private void storeDeclaration(UUID reportId, String document) {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(PLAYBACK_REPORT)
            .set(PLAYBACK_REPORT.CAPABILITY_DECLARATION, JSONB.jsonb(document))
            .where(PLAYBACK_REPORT.ID.eq(reportId))
            .execute());
  }

  private static PlayerFigures withAudio(UnaryOperator<PlayerAudio.PlayerAudioBuilder> change) {
    var audio = tvFiguresBuilder().build().audio().orElseThrow().toBuilder();
    return unknownFiguresBuilder().audio(Optional.of(change.apply(audio).build())).build();
  }
}
