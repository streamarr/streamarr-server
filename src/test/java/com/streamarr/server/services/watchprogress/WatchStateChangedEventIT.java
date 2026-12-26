package com.streamarr.server.services.watchprogress;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackAuthorityFor;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.WatchHistory;
import com.streamarr.server.domain.streaming.WatchStatus;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.repositories.streaming.WatchHistoryRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.events.watchprogress.WatchStateChangedEvent;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.security.WithProfileContext;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Watch-state writes against real PostgreSQL publish one change per committed write, and a rolled
 * back write publishes nothing.
 */
@Tag("IntegrationTest")
@DisplayName("Watch State Changed Event Integration Tests")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@WithProfileContext
@Import(WatchStateChangedEventIT.CommittedWatchStateChanges.class)
class WatchStateChangedEventIT extends AbstractIntegrationTest {

  private static final int PAUSED_POSITION_SECONDS = 40 * 60;
  private static final int FINISHED_POSITION_SECONDS = 7000;
  private static final Duration BOUND = Duration.ofSeconds(10);

  @Autowired private SessionProgressService sessionProgressService;
  @Autowired private WatchStatusService watchStatusService;
  @Autowired private RuntimeStreamSessionRegistry runtimeRegistry;
  @Autowired private MovieRepository movieRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private SessionProgressRepository sessionProgressRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private WatchHistoryRepository watchHistoryRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private CommittedWatchStateChanges committed;
  @Autowired private DSLContext dsl;
  @Autowired private MockMvc mockMvc;

  private AuthTestSupport.TestIdentity identity;
  private AuthTestSupport.TestIdentity serverAdmin;
  private AuthTestSupport.TestIdentity member;
  private AuthenticatedIdentity profileIdentity;
  private UUID profileId;
  private Library library;
  private Library seriesLibrary;

  @BeforeAll
  void setup() {
    identity = authTestSupport.createIdentity();
    profileId = identity.profile().getId();
    profileIdentity = authTestSupport.profileIdentityOf(identity);
    serverAdmin = authTestSupport.createAdminIdentity();
    member = authTestSupport.createHouseholdMemberIdentity(serverAdmin);
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    seriesLibrary = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary());
  }

  @AfterEach
  void clearCommittedChanges() {
    committed.events.clear();
  }

  @AfterAll
  void deleteIdentitySeed() {
    authTestSupport.deleteIdentity(identity);
    authTestSupport.deleteIdentity(serverAdmin);
  }

  @Test
  @DisplayName("Should publish one committed change when a stop marks the movie watched")
  void shouldPublishOneCommittedChangeWhenAStopMarksTheMovieWatched() {
    var movie = createMovieWithFile();
    var session = openSession(movie);
    report(session, PAUSED_POSITION_SECONDS, PlaybackState.PAUSED);
    committed.events.clear();

    report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED);

    assertThat(committed.events).containsExactly(watchStateChange(Set.of(movie.getId())));
  }

  @Test
  @DisplayName(
      "Should carry the acting Account and the member's Profile when a ServerAdmin selects the"
          + " member's Personal Profile")
  void
      shouldCarryTheActingAccountAndTheMembersProfileWhenAServerAdminSelectsTheMembersPersonalProfile()
          throws Exception {
    var bearer = selectedProfileBearer(serverAdmin, member.profile().getId());
    var marked = createMovieWithFile();
    var reported = createMovieWithFile();
    var session = openSession(fileOf(reported), member.profile().getId());

    graphql(
        bearer,
        "mutation { markWatched(input: {itemId: \"%s\"}) { item { __typename } } }"
            .formatted(marked.getId()));
    graphql(
        bearer,
        "mutation { markUnwatched(input: {itemId: \"%s\"}) { item { __typename } } }"
            .formatted(marked.getId()));
    graphql(
        graphqlRequest(
                bearer,
                "mutation { reportStreamSessionTimeline(sessionId: \"%s\", positionSeconds: %d, state: PAUSED) }"
                    .formatted(session.getStreamSessionId(), PAUSED_POSITION_SECONDS))
            .queryParam("ps", session.getPlaybackSessionId().toString()));

    var markChange = memberChangeByServerAdmin().itemIds(Set.of(marked.getId())).build();
    var reportChange = memberChangeByServerAdmin().itemIds(Set.of(reported.getId())).build();
    assertThat(committed.events).containsExactly(markChange, markChange, reportChange);
  }

  @Test
  @DisplayName("Should save one completion and publish one change when a stopped report repeats")
  void shouldSaveOneCompletionAndPublishOneChangeWhenAStoppedReportRepeats() {
    var movie = createMovieWithFile();
    var session = openSession(movie);
    report(session, PAUSED_POSITION_SECONDS, PlaybackState.PAUSED);
    committed.events.clear();

    report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED);
    report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED);

    assertThat(completionsOf(movie.getId())).hasSize(1);
    assertThat(committed.events).containsExactly(watchStateChange(Set.of(movie.getId())));
  }

  @Test
  @DisplayName("Should save one completion when two stopped reports for one session run at once")
  void shouldSaveOneCompletionWhenTwoStoppedReportsForOneSessionRunAtOnce() throws Exception {
    var movie = createMovieWithFile();
    var session = openSession(movie);

    try (var executor =
        new DelegatingSecurityContextExecutorService(Executors.newVirtualThreadPerTaskExecutor())) {
      var retry =
          transactionTemplate.execute(_ -> {
            report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED);
            var completingBackendPid = currentBackendPid();
            var pending =
                executor.submit(
                    () -> report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED));
            // The retry either waits behind this uncommitted completion or has already saved a
            // second completion.
            await()
                .atMost(BOUND)
                .until(() -> pending.isDone() || isWaitingBehind(completingBackendPid));
            return pending;
          });

      retry.get(BOUND.toSeconds(), TimeUnit.SECONDS);
    }

    assertThat(completionsOf(movie.getId())).hasSize(1);
    assertThat(committed.events).containsExactly(watchStateChange(Set.of(movie.getId())));
  }

  @Test
  @DisplayName("Should publish nothing when a paused report repeats the stored position")
  void shouldPublishNothingWhenAPausedReportRepeatsTheStoredPosition() {
    var movie = createMovieWithFile();
    var session = openSession(movie);
    report(session, PAUSED_POSITION_SECONDS, PlaybackState.PAUSED);
    committed.events.clear();

    report(session, PAUSED_POSITION_SECONDS, PlaybackState.PAUSED);

    assertThat(committed.events).isEmpty();
  }

  @Test
  @DisplayName("Should publish nothing when the transaction rolls back after marking watched")
  void shouldPublishNothingWhenTheTransactionRollsBackAfterMarkingWatched() {
    var movie = createMovieWithFile();

    transactionTemplate.executeWithoutResult(status -> {
      watchStatusService.markWatched(profileIdentity, movie.getId());
      status.setRollbackOnly();
    });

    assertThat(committed.events).isEmpty();
    assertThat(completionsOf(movie.getId())).isEmpty();
  }

  @Test
  @DisplayName("Should save the position and publish nothing when a file without an item plays")
  void shouldSaveThePositionAndPublishNothingWhenAFileWithoutAnItemPlays() {
    var session = openSession(createFileWithoutItem());

    report(session, PAUSED_POSITION_SECONDS, PlaybackState.PLAYING);

    assertThat(savedPositionOf(session)).contains(PAUSED_POSITION_SECONDS);
    assertThat(committed.events).isEmpty();
  }

  @Test
  @DisplayName(
      "Should keep the stopped position and publish nothing when a file without an item finishes")
  void shouldKeepTheStoppedPositionAndPublishNothingWhenAFileWithoutAnItemFinishes() {
    var session = openSession(createFileWithoutItem());

    report(session, FINISHED_POSITION_SECONDS, PlaybackState.STOPPED);

    assertThat(savedPositionOf(session)).contains(FINISHED_POSITION_SECONDS);
    assertThat(committed.events).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EmptyContainer.class)
  @DisplayName(
      "Should save no completion and publish nothing when marking an empty container watched")
  void shouldSaveNoCompletionAndPublishNothingWhenMarkingAnEmptyContainerWatched(
      EmptyContainer container) {
    var containerId = create(container);

    watchStatusService.markWatched(profileIdentity, containerId);

    assertThat(completionsOf(containerId)).isEmpty();
    assertThat(committed.events).isEmpty();
    assertThat(watchStatusOf(container, containerId)).isEqualTo(WatchStatus.UNWATCHED);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EmptyContainer.class)
  @DisplayName(
      "Should save no completion and publish nothing when marking an empty container unwatched")
  void shouldSaveNoCompletionAndPublishNothingWhenMarkingAnEmptyContainerUnwatched(
      EmptyContainer container) {
    var containerId = create(container);

    watchStatusService.markUnwatched(profileIdentity, containerId);

    assertThat(completionsOf(containerId)).isEmpty();
    assertThat(committed.events).isEmpty();
    assertThat(watchStatusOf(container, containerId)).isEqualTo(WatchStatus.UNWATCHED);
  }

  private enum EmptyContainer {
    SEASON_WITHOUT_EPISODES,
    SERIES_WITHOUT_SEASONS
  }

  private UUID create(EmptyContainer container) {
    var series =
        seriesRepository.saveAndFlush(
            Series.builder()
                .title("Empty Series")
                .titleSort("Empty Series")
                .library(seriesLibrary)
                .build());
    return switch (container) {
      case SEASON_WITHOUT_EPISODES ->
          seasonRepository
              .saveAndFlush(
                  Season.builder().seasonNumber(1).series(series).library(seriesLibrary).build())
              .getId();
      case SERIES_WITHOUT_SEASONS -> series.getId();
    };
  }

  private WatchStatus watchStatusOf(EmptyContainer container, UUID containerId) {
    var statuses =
        switch (container) {
          case SEASON_WITHOUT_EPISODES ->
              watchStatusService.getWatchStatusForSeasons(profileId, List.of(containerId));
          case SERIES_WITHOUT_SEASONS ->
              watchStatusService.getWatchStatusForSeries(profileId, List.of(containerId));
        };
    return statuses.getOrDefault(containerId, WatchStatus.UNWATCHED);
  }

  private List<WatchHistory> completionsOf(UUID itemId) {
    return watchHistoryRepository.findByProfileIdAndCollectableIdIn(profileId, List.of(itemId));
  }

  private int currentBackendPid() {
    return dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
  }

  private boolean isWaitingBehind(int blockerPid) {
    dsl.execute("SELECT pg_stat_clear_snapshot()");
    return dsl.fetchSingle(
            """
            SELECT EXISTS (
              SELECT 1
              FROM pg_stat_activity
              WHERE wait_event_type = 'Lock'
                AND ? = ANY(pg_blocking_pids(pid))
            )
            """,
            blockerPid)
        .get(0, Boolean.class);
  }

  private Movie createMovieWithFile() {
    var file =
        MediaFile.builder()
            .libraryId(library.getId())
            .status(MediaFileStatus.MATCHED)
            .filename("movie-" + UUID.randomUUID() + ".mkv")
            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
            .build();

    return movieRepository.saveAndFlush(
        Movie.builder()
            .title("Movie " + UUID.randomUUID())
            .files(Set.of(file))
            .library(library)
            .build());
  }

  private UUID createFileWithoutItem() {
    return mediaFileRepository
        .saveAndFlush(
            MediaFile.builder()
                .libraryId(library.getId())
                .status(MediaFileStatus.METADATA_NOT_FOUND)
                .filename("unmatched-" + UUID.randomUUID() + ".mkv")
                .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                .build())
        .getId();
  }

  private StreamSession openSession(Movie movie) {
    return openSession(fileOf(movie));
  }

  private StreamSession openSession(UUID mediaFileId) {
    return openSession(mediaFileId, profileId);
  }

  private StreamSession openSession(UUID mediaFileId, UUID ownerProfileId) {
    var session =
        defaultSessionBuilder()
            .mediaFileId(mediaFileId)
            .authority(playbackAuthorityFor(ownerProfileId))
            .build();
    runtimeRegistry.register(session);
    return session;
  }

  private static UUID fileOf(Movie movie) {
    return movie.getFiles().iterator().next().getId();
  }

  private String selectedProfileBearer(AuthTestSupport.TestIdentity account, UUID profileId)
      throws Exception {
    var response =
        mockMvc
            .perform(
                post("/api/auth/select-profile")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                        HttpHeaders.AUTHORIZATION,
                        "Bearer " + authTestSupport.accountBearer(account))
                    .content("{\"profileId\": \"%s\", \"cookieMode\": false}".formatted(profileId)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JsonPath.read(response, "$.accessToken");
  }

  private void graphql(String bearer, String document) throws Exception {
    graphql(graphqlRequest(bearer, document));
  }

  private void graphql(MockHttpServletRequestBuilder request) throws Exception {
    mockMvc
        .perform(request)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.errors").doesNotExist());
  }

  private WatchStateChangedEvent.WatchStateChangedEventBuilder memberChangeByServerAdmin() {
    return WatchStateChangedEvent.builder()
        .accountId(serverAdmin.account().getId())
        .profileId(member.profile().getId());
  }

  private Optional<Integer> savedPositionOf(StreamSession session) {
    return sessionProgressRepository
        .findBySessionId(session.getStreamSessionId())
        .map(SessionProgress::getPositionSeconds);
  }

  private void report(StreamSession session, int positionSeconds, PlaybackState state) {
    sessionProgressService.reportStreamSessionTimeline(
        profileIdentity, session.getStreamSessionId(), positionSeconds, state);
  }

  private WatchStateChangedEvent watchStateChange(Set<UUID> itemIds) {
    return WatchStateChangedEvent.builder()
        .accountId(profileIdentity.accountId())
        .profileId(profileId)
        .itemIds(itemIds)
        .build();
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class CommittedWatchStateChanges {

    final List<WatchStateChangedEvent> events = new CopyOnWriteArrayList<>();

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onCommitted(WatchStateChangedEvent event) {
      events.add(event);
    }
  }
}
