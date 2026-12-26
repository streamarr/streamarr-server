package com.streamarr.server.services.watchprogress;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.defaultIdentityBuilder;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMatchedMediaFile;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildMovie;
import static com.streamarr.server.fixtures.MediaEntityFixture.buildSeries;
import static com.streamarr.server.fixtures.SessionProgressFixture.progressBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.streamarr.server.domain.AuditFieldSetter;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.domain.streaming.WatchStatus;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.ProfileRequiredException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeEpisodeRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeMovieRepository;
import com.streamarr.server.fakes.FakeSeasonRepository;
import com.streamarr.server.fakes.FakeSeriesRepository;
import com.streamarr.server.fakes.FakeSessionProgressRepository;
import com.streamarr.server.fakes.FakeTitleCertificationRepository;
import com.streamarr.server.fakes.FakeWatchHistoryRepository;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Decision;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Watch Status Service Tests")
class WatchStatusServiceTest {

  private FakeSessionProgressRepository sessionProgressRepository;
  private FakeWatchHistoryRepository watchHistoryRepository;
  private FakeMediaFileRepository mediaFileRepository;
  private FakeMovieRepository movieRepository;
  private FakeEpisodeRepository episodeRepository;
  private FakeSeasonRepository seasonRepository;
  private FakeSeriesRepository seriesRepository;
  private CapturingEventPublisher eventPublisher;
  private FakeAuthorizationService authorizationService;
  private final FakeTitleCertificationRepository titleCertifications =
      new FakeTitleCertificationRepository();
  private WatchStatusService service;

  private static final UUID PROFILE_ID = UUID.randomUUID();
  private static final AuthenticatedIdentity IDENTITY =
      AuthenticatedIdentityFixture.profileScopedBuilder().profileId(PROFILE_ID).build();
  private static final Instant EARLIER = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant LATER = Instant.parse("2026-02-01T00:00:00Z");

  @BeforeEach
  void setUp() {
    sessionProgressRepository = new FakeSessionProgressRepository();
    watchHistoryRepository = new FakeWatchHistoryRepository();
    mediaFileRepository = new FakeMediaFileRepository();
    movieRepository = new FakeMovieRepository();
    episodeRepository = new FakeEpisodeRepository();
    seasonRepository = new FakeSeasonRepository();
    seriesRepository = new FakeSeriesRepository();
    eventPublisher = new CapturingEventPublisher();
    authorizationService = new FakeAuthorizationService(defaultIdentityBuilder().build());
    service =
        new WatchStatusService(
            sessionProgressRepository,
            watchHistoryRepository,
            mediaFileRepository,
            movieRepository,
            episodeRepository,
            seasonRepository,
            seriesRepository,
            eventPublisher,
            authorizationService,
            new TitleVisibilityService(authorizationService, titleCertifications));
  }

  @Test
  @DisplayName("Should aggregate and mark only episodes with files when an episode has no file")
  void shouldAggregateAndMarkOnlyEpisodesWithFilesWhenAnEpisodeHasNoFile() {
    var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
    var available = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
    var missing = episodeRepository.save(Episode.builder().episodeNumber(2).season(season).build());

    service.markWatched(IDENTITY, available.getId());

    assertThat(service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId())))
        .containsEntry(season.getId(), WatchStatus.WATCHED);
    service.markWatched(IDENTITY, season.getId());
    assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(missing.getId())))
        .containsEntry(missing.getId(), WatchStatus.UNWATCHED);
  }

  private Episode saveEpisode(Episode episode) {
    var saved = episodeRepository.save(episode);
    saved.addFile(mediaFileRepository.save(buildMatchedMediaFile(saved.getId())));
    return saved;
  }

  @Nested
  @DisplayName("Viewing Profile Activity")
  class ViewProfileActivityTests {

    @Test
    @DisplayName("Should authorize the selected Profile's activity when a Profile is selected")
    void shouldAuthorizeSelectedProfilesActivityWhenProfileIsSelected() {
      var identity = profileScopedBuilder().build();

      service.requireViewProfileActivity(identity);

      assertThat(authorizationService.recordedIntents())
          .containsExactly(new Intent.ViewProfileActivity(identity.profileId()));
    }

    @Test
    @DisplayName("Should refuse with ProfileRequiredException when no Profile is selected")
    void shouldRefuseWithProfileRequiredExceptionWhenNoProfileIsSelected() {
      var identity = accountScopedBuilder().build();

      assertThatThrownBy(() -> service.requireViewProfileActivity(identity))
          .isInstanceOf(ProfileRequiredException.class);
      assertThat(authorizationService.recordedIntents()).isEmpty();
    }

    @Test
    @DisplayName("Should refuse when authorization denies viewing the Profile's activity")
    void shouldRefuseWhenAuthorizationDeniesViewingProfilesActivity() {
      var identity = profileScopedBuilder().build();
      authorizationService.denyAll();

      assertThatThrownBy(() -> service.requireViewProfileActivity(identity))
          .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Should fail as unavailable when authorization cannot decide")
    void shouldFailAsUnavailableWhenAuthorizationCannotDecide() {
      var identity = profileScopedBuilder().build();
      authorizationService.failWith(Decision.FailureCause.EVALUATION_ERROR);

      assertThatThrownBy(() -> service.requireViewProfileActivity(identity))
          .isInstanceOf(AuthorizationUnavailableException.class);
    }
  }

  @Nested
  @DisplayName("Watch History")
  class WatchHistoryTests {

    @Test
    @DisplayName("Should save a completion without a duration when marking a movie watched")
    void shouldSaveACompletionWithoutADurationWhenMarkingAMovieWatched() {
      var movieId = movieRepository.save(buildMovie()).getId();

      service.markWatched(IDENTITY, movieId);

      var history =
          watchHistoryRepository.findFirstByProfileIdAndCollectableIdOrderByWatchedAtDesc(
              PROFILE_ID, movieId);
      assertThat(history).isPresent();
      assertThat(history.get().getDurationSeconds()).isZero();
      assertThat(history.get().getDismissedAt()).isNull();
    }

    @Test
    @DisplayName("Should mark all episodes when marking season as watched")
    void shouldMarkAllEpisodesWhenMarkingSeasonAsWatched() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      service.markWatched(IDENTITY, season.getId());

      assertThat(watchHistoryRepository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Should derive watched status from watch history when a completion exists")
    void shouldDeriveWatchedStatusFromWatchHistoryWhenACompletionExists() {
      var movie = movieRepository.save(buildMovie());
      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      service.markWatched(IDENTITY, movie.getId());

      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId()));
      assertThat(result).containsEntry(movie.getId(), WatchStatus.WATCHED);
    }

    @Test
    @DisplayName("Should derive unwatched when latest history entry is dismissed")
    void shouldDeriveUnwatchedWhenLatestHistoryEntryIsDismissed() {
      var movie = movieRepository.save(buildMovie());
      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      service.markWatched(IDENTITY, movie.getId());
      service.markUnwatched(IDENTITY, movie.getId());

      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId()));
      assertThat(result).containsEntry(movie.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName("Should show a rewatch in progress when progress is newer than the completion")
    void shouldShowRewatchInProgressWhenProgressIsNewerThanTheCompletion() {
      var movie = buildMovie();
      var mf = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveCompletion(movie.getId(), EARLIER);
      saveProgress(mf.getId(), 1800, LATER);

      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.IN_PROGRESS);
      assertThat(service.getProgressForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .extractingByKey(movie.getId())
          .extracting(WatchProgressDto::positionSeconds)
          .isEqualTo(1800);
    }

    @Test
    @DisplayName("Should show the movie watched without progress when the completion is newer")
    void shouldShowMovieWatchedWithoutProgressWhenTheCompletionIsNewer() {
      var movie = buildMovie();
      var mf = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveProgress(mf.getId(), 1800, EARLIER);
      saveCompletion(movie.getId(), LATER);

      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.WATCHED);
      assertThat(service.getProgressForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .doesNotContainKey(movie.getId());
    }

    @Test
    @DisplayName("Should show the movie watched when progress and completion share one time")
    void shouldShowMovieWatchedWhenProgressAndCompletionShareOneTime() {
      var movie = buildMovie();
      var mf = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveProgress(mf.getId(), 1800, EARLIER);
      saveCompletion(movie.getId(), EARLIER);

      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.WATCHED);
    }

    @Test
    @DisplayName("Should count older progress again when the newer completion is dismissed")
    void shouldCountOlderProgressAgainWhenTheNewerCompletionIsDismissed() {
      var movie = buildMovie();
      var mf = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveProgress(mf.getId(), 1800, EARLIER);
      var completion = saveCompletion(movie.getId(), LATER);
      completion.setDismissedAt(LATER);

      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.IN_PROGRESS);
    }
  }

  @Nested
  @DisplayName("Watch State Changed Events")
  class WatchStateChangedEvents {

    @Test
    @DisplayName("Should publish every episode id once when a series is marked watched")
    void shouldPublishEveryEpisodeIdOnceWhenASeriesIsMarkedWatched() {
      var series = seriesRepository.save(buildSeries());
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      var first = saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      var second = saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      service.markWatched(IDENTITY, series.getId());

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(Set.of(first.getId(), second.getId())));
    }

    @Test
    @DisplayName("Should publish a change naming the movie when the movie is marked unwatched")
    void shouldPublishAChangeNamingTheMovieWhenTheMovieIsMarkedUnwatched() {
      var movie = movieRepository.save(buildMovie());
      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      service.markWatched(IDENTITY, movie.getId());
      eventPublisher.clear();

      service.markUnwatched(IDENTITY, movie.getId());

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(Set.of(movie.getId())));
    }

    @Test
    @DisplayName("Should publish a change when marking unwatched deletes only progress")
    void shouldPublishAChangeWhenMarkingUnwatchedDeletesOnlyProgress() {
      var movie = movieRepository.save(buildMovie());
      var file = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveProgress(file.getId(), 600, EARLIER);

      service.markUnwatched(IDENTITY, movie.getId());

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class))
          .containsExactly(watchStateChange(Set.of(movie.getId())));
    }

    @Test
    @DisplayName("Should publish nothing when an unwatched movie is marked unwatched")
    void shouldPublishNothingWhenAnUnwatchedMovieIsMarkedUnwatched() {
      var movie = movieRepository.save(buildMovie());
      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      service.markUnwatched(IDENTITY, movie.getId());

      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }
  }

  @Nested
  @DisplayName("Batch Watch Status for Movies and Episodes")
  class BatchWatchStatusForMoviesAndEpisodes {

    @Test
    @DisplayName("Should return in progress when media files have progress")
    void shouldReturnInProgressWhenMediaFilesHaveProgress() {
      var movie = buildMovie();

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      var mf2 = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf2.getId()).positionSeconds(600).build());

      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId()));

      assertThat(result).containsEntry(movie.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return unwatched when no progress exists")
    void shouldReturnUnwatchedWhenNoProgressExists() {
      var movie = buildMovie();

      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId()));

      assertThat(result).containsEntry(movie.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName("Should return in progress when some files have progress")
    void shouldReturnInProgressWhenSomeFilesHaveProgress() {
      var movie = buildMovie();

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId()));

      assertThat(result).hasSize(1).containsEntry(movie.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should batch multiple collectables in single call when given multiple IDs")
    void shouldBatchMultipleCollectablesInSingleCallWhenGivenMultipleIds() {
      var movie1 = buildMovie();
      var movie2 = buildMovie();

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(movie1.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(movie2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result =
          service.getWatchStatusForMoviesAndEpisodes(
              PROFILE_ID, List.of(movie1.getId(), movie2.getId()));

      assertThat(result)
          .containsEntry(movie1.getId(), WatchStatus.IN_PROGRESS)
          .containsEntry(movie2.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName("Should return unwatched when no media files exist")
    void shouldReturnUnwatchedWhenNoMediaFilesExist() {
      var unknownId = UUID.randomUUID();
      var result = service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(unknownId));

      assertThat(result).containsEntry(unknownId, WatchStatus.UNWATCHED);
    }
  }

  @Nested
  @DisplayName("Batch Watch Status for Seasons")
  class BatchWatchStatusForSeasons {

    @Test
    @DisplayName("Should return in progress when all episodes have progress")
    void shouldReturnInProgressWhenAllEpisodesHaveProgress() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      var mf2 = mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf2.getId()).positionSeconds(600).build());

      var result = service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId()));

      assertThat(result).containsEntry(season.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return in progress when some episodes have progress")
    void shouldReturnInProgressWhenSomeEpisodesHaveProgress() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result = service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId()));

      assertThat(result).containsEntry(season.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return empty map when no episodes exist")
    void shouldReturnEmptyMapWhenNoEpisodesExist() {
      var result = service.getWatchStatusForSeasons(PROFILE_ID, List.of(UUID.randomUUID()));

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should batch multiple seasons in single call when given multiple season IDs")
    void shouldBatchMultipleSeasonsInSingleCallWhenGivenMultipleSeasonIds() {
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result = service.getWatchStatusForSeasons(PROFILE_ID, List.of(s1.getId(), s2.getId()));

      assertThat(result)
          .containsEntry(s1.getId(), WatchStatus.IN_PROGRESS)
          .containsEntry(s2.getId(), WatchStatus.UNWATCHED);
    }
  }

  @Nested
  @DisplayName("Scope Resolution")
  class ScopeResolution {

    @Test
    @DisplayName("Should return the movie when marking a stored movie watched by ID")
    void shouldReturnTheMovieWhenMarkingAStoredMovieWatchedById() {
      var movie = movieRepository.save(buildMovie());

      var outcome = service.markWatched(IDENTITY, movie.getId());

      assertThat(outcome).isEqualTo(Outcome.accepted(movie));
      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.WATCHED);
    }

    @Test
    @DisplayName("Should reject with item not found when marking a hidden movie watched")
    void shouldRejectWithItemNotFoundWhenMarkingAHiddenMovieWatched() {
      var hidden = movieRepository.save(buildMovie());
      titleCertifications.saveTitle(hidden.getId(), "PG-13");
      authorizationService.limitTitlesTo(new RatingCeiling(10, "US"));

      var outcome = service.markWatched(IDENTITY, hidden.getId());

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new MarkWatchedRejection.ItemNotFound(hidden.getId())));
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should reject with item not found when marking an unknown ID watched")
    void shouldRejectWithItemNotFoundWhenMarkingAnUnknownIdWatched() {
      var unknownId = UUID.randomUUID();

      var outcome = service.markWatched(IDENTITY, unknownId);

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new MarkWatchedRejection.ItemNotFound(unknownId)));
      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(eventPublisher.getEventsOfType(Object.class)).isEmpty();
    }

    @Test
    @DisplayName("Should return the movie when marking a stored movie unwatched by ID")
    void shouldReturnTheMovieWhenMarkingAStoredMovieUnwatchedById() {
      var movie = movieRepository.save(buildMovie());
      service.markWatched(IDENTITY, movie.getId());

      var outcome = service.markUnwatched(IDENTITY, movie.getId());

      assertThat(outcome).isEqualTo(Outcome.accepted(movie));
      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName("Should reject with item not found when marking a hidden movie unwatched")
    void shouldRejectWithItemNotFoundWhenMarkingAHiddenMovieUnwatched() {
      var hidden = movieRepository.save(buildMovie());
      titleCertifications.saveTitle(hidden.getId(), "PG-13");
      service.markWatched(IDENTITY, hidden.getId());
      eventPublisher.clear();
      authorizationService.limitTitlesTo(new RatingCeiling(10, "US"));

      var outcome = service.markUnwatched(IDENTITY, hidden.getId());

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new MarkUnwatchedRejection.ItemNotFound(hidden.getId())));
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
      assertThat(watchHistoryRepository.findAll())
          .extracting(WatchHistory::getCollectableId, WatchHistory::getDismissedAt)
          .containsExactly(tuple(hidden.getId(), null));
    }

    @Test
    @DisplayName("Should reject with item not found when marking an unknown ID unwatched")
    void shouldRejectWithItemNotFoundWhenMarkingAnUnknownIdUnwatched() {
      var unknownId = UUID.randomUUID();

      var outcome = service.markUnwatched(IDENTITY, unknownId);

      assertThat(outcome)
          .isEqualTo(Outcome.rejected(new MarkUnwatchedRejection.ItemNotFound(unknownId)));
      assertThat(eventPublisher.getEventsOfType(Object.class)).isEmpty();
    }

    @Test
    @DisplayName("Should mark every episode when marking a stored series watched by ID")
    void shouldMarkEveryEpisodeWhenMarkingAStoredSeriesWatchedById() {
      var series = seriesRepository.save(buildSeries());
      var season = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      var outcome = service.markWatched(IDENTITY, series.getId());

      assertThat(outcome).isEqualTo(Outcome.accepted(series));
      assertThat(service.getWatchStatusForSeries(PROFILE_ID, List.of(series.getId())))
          .containsEntry(series.getId(), WatchStatus.WATCHED);
    }

    @Test
    @DisplayName("Should write no history when marking a season without episodes watched by ID")
    void shouldWriteNoHistoryWhenMarkingASeasonWithoutEpisodesWatchedById() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());

      var outcome = service.markWatched(IDENTITY, season.getId());

      assertThat(outcome).isEqualTo(Outcome.accepted(season));
      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should write no history when marking a series without seasons watched by ID")
    void shouldWriteNoHistoryWhenMarkingASeriesWithoutSeasonsWatchedById() {
      var series = seriesRepository.save(buildSeries());

      var outcome = service.markWatched(IDENTITY, series.getId());

      assertThat(outcome).isEqualTo(Outcome.accepted(series));
      assertThat(watchHistoryRepository.count()).isZero();
      assertThat(eventPublisher.getEventsOfType(WatchStateChangedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName("Should resolve season scope when marking season watched by id")
    void shouldResolveSeasonScopeWhenMarkingSeasonWatchedById() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      service.markWatched(IDENTITY, season.getId());

      assertThat(watchHistoryRepository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("Should dismiss all episode history when marking season unwatched by id")
    void shouldDismissAllEpisodeHistoryWhenMarkingSeasonUnwatchedById() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var first = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var second = saveEpisode(Episode.builder().episodeNumber(2).season(season).build());
      service.markWatched(IDENTITY, season.getId());

      service.markUnwatched(IDENTITY, season.getId());

      var history =
          watchHistoryRepository.findByProfileIdAndCollectableIdIn(
              PROFILE_ID, List.of(first.getId(), second.getId()));
      assertThat(history)
          .hasSize(2)
          .allSatisfy(entry -> assertThat(entry.getDismissedAt()).isNotNull());
      assertThat(service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId())))
          .containsEntry(season.getId(), WatchStatus.UNWATCHED);
    }
  }

  @Nested
  @DisplayName("Aggregate History Derivation")
  class AggregateHistoryDerivation {

    @Test
    @DisplayName("Should return watched when every episode across seasons has history")
    void shouldReturnWatchedWhenEveryEpisodeAcrossSeasonsHasHistory() {
      var series = seriesRepository.save(buildSeries());
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      service.markWatched(IDENTITY, series.getId());

      var result = service.getWatchStatusForSeries(PROFILE_ID, List.of(series.getId()));
      assertThat(result).containsEntry(series.getId(), WatchStatus.WATCHED);
    }

    @Test
    @DisplayName("Should return in progress when only some episodes have history")
    void shouldReturnInProgressWhenOnlySomeEpisodesHaveHistory() {
      var series = buildSeries();
      var season = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var watched = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      saveEpisode(Episode.builder().episodeNumber(2).season(season).build());

      service.markWatched(IDENTITY, watched.getId());

      var result = service.getWatchStatusForSeries(PROFILE_ID, List.of(series.getId()));
      assertThat(result).containsEntry(series.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return unwatched when series has no episodes or no watch history")
    void shouldReturnUnwatchedWhenSeriesHasNoEpisodesOrNoHistory() {
      var populated = buildSeries();
      var populatedSeason =
          seasonRepository.save(Season.builder().seasonNumber(1).series(populated).build());
      saveEpisode(Episode.builder().episodeNumber(1).season(populatedSeason).build());

      var empty = buildSeries();
      seasonRepository.save(Season.builder().seasonNumber(1).series(empty).build());

      var result =
          service.getWatchStatusForSeries(PROFILE_ID, List.of(populated.getId(), empty.getId()));

      assertThat(result)
          .containsEntry(populated.getId(), WatchStatus.UNWATCHED)
          .containsEntry(empty.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName("Should return unwatched when session progress position is zero")
    void shouldReturnUnwatchedWhenSessionProgressPositionIsZero() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var episode = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var file = mediaFileRepository.save(buildMatchedMediaFile(episode.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, file.getId()).positionSeconds(0).build());

      var result = service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId()));
      assertThat(result).containsEntry(season.getId(), WatchStatus.UNWATCHED);
    }

    @Test
    @DisplayName(
        "Should resume at the latest session with a position when the newest session has none")
    void shouldResumeAtLatestSessionWithAPositionWhenTheNewestSessionHasNone() {
      var movie = buildMovie();
      var file = mediaFileRepository.save(buildMatchedMediaFile(movie.getId()));
      saveProgress(file.getId(), 900, EARLIER);
      saveProgress(file.getId(), 0, LATER);

      assertThat(service.getWatchStatusForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .containsEntry(movie.getId(), WatchStatus.IN_PROGRESS);
      assertThat(service.getProgressForMoviesAndEpisodes(PROFILE_ID, List.of(movie.getId())))
          .extractingByKey(movie.getId())
          .extracting(WatchProgressDto::positionSeconds)
          .isEqualTo(900);
    }

    @Test
    @DisplayName("Should show the season in progress when a watched episode is being rewatched")
    void shouldShowSeasonInProgressWhenAWatchedEpisodeIsBeingRewatched() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var episode = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var file = mediaFileRepository.save(buildMatchedMediaFile(episode.getId()));
      saveCompletion(episode.getId(), EARLIER);
      saveProgress(file.getId(), 600, LATER);

      assertThat(service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId())))
          .containsEntry(season.getId(), WatchStatus.IN_PROGRESS);
      assertThat(service.getAggregateProgressForSeasons(PROFILE_ID, List.of(season.getId())))
          .extractingByKey(season.getId())
          .extracting(WatchProgressDto::positionSeconds)
          .isEqualTo(600);
    }

    @Test
    @DisplayName("Should show the season watched without progress when completions are newer")
    void shouldShowSeasonWatchedWithoutProgressWhenCompletionsAreNewer() {
      var season = seasonRepository.save(Season.builder().seasonNumber(1).build());
      var episode = saveEpisode(Episode.builder().episodeNumber(1).season(season).build());
      var file = mediaFileRepository.save(buildMatchedMediaFile(episode.getId()));
      saveProgress(file.getId(), 600, EARLIER);
      saveCompletion(episode.getId(), LATER);

      assertThat(service.getWatchStatusForSeasons(PROFILE_ID, List.of(season.getId())))
          .containsEntry(season.getId(), WatchStatus.WATCHED);
      assertThat(service.getAggregateProgressForSeasons(PROFILE_ID, List.of(season.getId())))
          .doesNotContainKey(season.getId());
    }
  }

  @Nested
  @DisplayName("Batch Watch Status for Series")
  class BatchWatchStatusForSeries {

    @Test
    @DisplayName("Should return in progress when all episodes across seasons have progress")
    void shouldReturnInProgressWhenAllEpisodesAcrossSeasonsHaveProgress() {
      var series = buildSeries();
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      var mf2 = mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());
      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf2.getId()).positionSeconds(600).build());

      var result = service.getWatchStatusForSeries(PROFILE_ID, List.of(series.getId()));

      assertThat(result).containsEntry(series.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return in progress when some episodes have progress")
    void shouldReturnInProgressWhenSomeEpisodesHaveProgress() {
      var series = buildSeries();
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(2).series(series).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result = service.getWatchStatusForSeries(PROFILE_ID, List.of(series.getId()));

      assertThat(result).hasSize(1).containsEntry(series.getId(), WatchStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("Should return empty map when no seasons exist")
    void shouldReturnEmptyMapWhenNoSeasonsExist() {
      var result = service.getWatchStatusForSeries(PROFILE_ID, List.of(UUID.randomUUID()));

      assertThat(result).isEmpty();
    }

    @Test
    @DisplayName("Should batch multiple series in single call when given multiple series IDs")
    void shouldBatchMultipleSeriesInSingleCallWhenGivenMultipleSeriesIds() {
      var series1 = buildSeries();
      var series2 = buildSeries();
      var s1 = seasonRepository.save(Season.builder().seasonNumber(1).series(series1).build());
      var s2 = seasonRepository.save(Season.builder().seasonNumber(1).series(series2).build());
      var ep1 = saveEpisode(Episode.builder().episodeNumber(1).season(s1).build());
      var ep2 = saveEpisode(Episode.builder().episodeNumber(1).season(s2).build());

      var mf1 = mediaFileRepository.save(buildMatchedMediaFile(ep1.getId()));
      mediaFileRepository.save(buildMatchedMediaFile(ep2.getId()));

      sessionProgressRepository.save(
          progressBuilder(PROFILE_ID, mf1.getId()).positionSeconds(300).build());

      var result =
          service.getWatchStatusForSeries(PROFILE_ID, List.of(series1.getId(), series2.getId()));

      assertThat(result)
          .containsEntry(series1.getId(), WatchStatus.IN_PROGRESS)
          .containsEntry(series2.getId(), WatchStatus.UNWATCHED);
    }
  }

  private void saveProgress(UUID mediaFileId, int positionSeconds, Instant lastModifiedOn) {
    var progress =
        sessionProgressRepository.save(
            progressBuilder(PROFILE_ID, mediaFileId).positionSeconds(positionSeconds).build());
    AuditFieldSetter.setLastModifiedOn(progress, lastModifiedOn);
  }

  private WatchHistory saveCompletion(UUID collectableId, Instant watchedAt) {
    return watchHistoryRepository.save(
        WatchHistory.builder()
            .profileId(PROFILE_ID)
            .collectableId(collectableId)
            .watchedAt(watchedAt)
            .durationSeconds(7200)
            .build());
  }

  private static WatchStateChangedEvent watchStateChange(Set<UUID> itemIds) {
    return WatchStateChangedEvent.builder()
        .accountId(IDENTITY.accountId())
        .profileId(PROFILE_ID)
        .itemIds(itemIds)
        .build();
  }
}
