package com.streamarr.server.graphql.subscriptions;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.support.GraphQlResults.firstErrorCode;
import static com.streamarr.server.support.PostgresLockTestSupport.awaitBlockedBackendPid;
import static com.streamarr.server.support.PostgresLockTestSupport.backendPid;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.auth.UserAccount;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.streaming.SessionProgress;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fixtures.ImageFixture;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.repositories.streaming.SessionProgressRepository;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionCommand;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.PlaybackSessionClose;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("Active Stream Subscription Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ActiveStreamSubscriptionIT.RegisteringStreams.class)
class ActiveStreamSubscriptionIT extends AbstractIntegrationTest {

  private static final String FIELD = "activeStreamsChanged";
  private static final String END = "/data/administrativelyEndPlaybackSession";
  private static final String SUBSCRIPTION =
      """
      subscription {
        activeStreamsChanged {
          __typename
          ... on EndedActiveStream { playbackSessionId }
          ... on ActiveStream {
            playbackSessionId profile { id name } media { ... on Movie { title } } positionSeconds state workers
            decision { formatAttempt video { delivery } reasons }
          }
        }
      }
      """;
  private static final String MEDIA =
      """
      media {
        __typename
        ... on Movie { title runtime images(type: POSTER) { imageType } }
        ... on Episode {
          title episodeNumber
          season { seasonNumber series { title images(type: POSTER) { imageType } } }
        }
      }
      """;
  private static final String SELECTED_PROFILE_STATE =
      "selectedProfileState { profile { id } watchState { watchStatus } }";
  private static final String SELECTED_PROFILE_STATE_MEDIA =
      """
      media {
        ... on Movie { title %1$s }
        ... on Episode {
          title %1$s
          season { seasonNumber %1$s series { title %1$s } }
        }
      }
      """
          .formatted(SELECTED_PROFILE_STATE);
  private static final String SELECTED_PROFILE_STATE_SUBSCRIPTION =
      """
      subscription { activeStreamsChanged { ... on ActiveStream { playbackSessionId %s } } }
      """
          .formatted(SELECTED_PROFILE_STATE_MEDIA);
  private static final String MEDIA_SUBSCRIPTION =
      """
      subscription { activeStreamsChanged { ... on ActiveStream { playbackSessionId %s } } }
      """
          .formatted(MEDIA);
  private static final String PRODUCED_RANGE = "producedRange { startSeconds endSeconds }";
  private static final String PRODUCED_RANGE_SUBSCRIPTION =
      """
      subscription { activeStreamsChanged { ... on ActiveStream { playbackSessionId %s } } }
      """
          .formatted(PRODUCED_RANGE);
  private static final String CAPABILITIES =
      """
      {video: [{codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 41}], \
      maxBitDepth: 8, maxWidth: 1920, maxHeight: 1080, maxFrameRate: 60, compatibleBases: [SDR], \
      dolbyVisionProfiles: [], hdr10Plus: false, hls: true}], \
      audio: [{codec: AAC, maxChannels: 2, hls: true}], selectsAudioTrackInDirectPlay: false}\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private SessionProgressRepository sessionProgressRepository;
  @Autowired private ImageRepository imageRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private DataSource dataSource;
  @Autowired private SegmentStore segmentStore;
  @Autowired private ApplicationEventPublisher eventPublisher;
  @Autowired private RuntimeStreamSessionRegistry streamSessions;

  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private final List<GraphQlTransportWsTestClient> sockets = new ArrayList<>();
  private final List<String> openPlaybacks = new ArrayList<>();
  private final List<StreamSessionRegistration> streamsWithSegments = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private GraphQlHttpTestClient http;
  private AuthTestSupport.TestIdentity viewer;

  /** Starts stream sessions without a worker, so that playback sessions open in this test. */
  @TestConfiguration
  static class RegisteringStreams {

    @Bean
    @Primary
    StreamingService registeringStreamingService(RuntimeStreamSessionRegistry registry) {
      return new RegisteringStreamingService(registry);
    }
  }

  private record RegisteringStreamingService(RuntimeStreamSessionRegistry registry)
      implements StreamingService {

    @Override
    public Outcome<StreamSession, CreateStreamSessionRejection> createSession(
        CreateStreamSessionCommand command) {
      var session =
          defaultSessionBuilder()
              .registration(command.registration())
              .playbackSessionId(command.playbackSessionId())
              .mediaFileId(command.mediaFileId())
              .authority(command.identity().playbackAuthority())
              .options(command.options())
              .build();
      registry.save(session);
      return Outcome.accepted(session);
    }

    @Override
    public StreamSessionAccess accessSession(PlaybackRequest request) {
      return registry.access(request.streamSessionId(), _ -> true, Instant.now());
    }

    @Override
    public boolean startAgain(StreamSession session) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void endStreamSessions(Collection<StreamSessionRegistration> registrations) {
      registrations.forEach(registry::remove);
    }

    @Override
    public boolean endSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      var removed =
          close.inOneStepWith(() -> registry.removeIfLastAccessedBefore(registration, cutoff));
      removed.ifPresent(session -> {
        close.afterTheRemovalOf(session);
        endStreamSessions(close.othersToEnd());
      });
      return removed.isPresent();
    }

    @Override
    public boolean evictSessionIfLastAccessedBefore(
        StreamSessionRegistration registration, Instant cutoff, PlaybackSessionClose close) {
      return endSessionIfLastAccessedBefore(registration, cutoff, close);
    }

    @Override
    public Collection<StreamSession> getAllSessions() {
      return registry.findAll();
    }

    @Override
    public int getActiveSessionCount() {
      return registry.count();
    }
  }

  @BeforeEach
  void openClients() {
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    viewer = authTestSupport.createIdentity();
    identities.add(viewer);
  }

  @AfterEach
  void releaseResources() {
    var viewerBearer = authTestSupport.profileBearer(viewer);
    openPlaybacks.forEach(
        id -> http.executeForPlaybackSession(viewerBearer, id, destroyMutation(id)));
    streamsWithSegments.forEach(segmentStore::deleteSegmentsOf);
    sockets.forEach(GraphQlTransportWsTestClient::close);
    http.close();
    activeSubscriptions.awaitNoneActive();
    identities.forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver a stream's start, pause and end and list it while it plays when a ServerAdmin"
          + " subscribes first")
  void shouldDeliverAStreamsStartPauseAndEndAndListItWhileItPlaysWhenAServerAdminSubscribesFirst() {
    var admin = adminBearer();
    var socket = connect(admin);
    socket.subscribe("streams", SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var viewerBearer = authTestSupport.profileBearer(viewer);
    var movieFile = savedMovieFile();

    var created = create(viewerBearer, movieFile);
    var playback = created.path("data").path("createPlaybackSession").path("playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    var started = nextChange(socket, playbackId);
    var streamId =
        playback.path("currentFormatAttempt").path("streamSession").path("id").asString();
    http.executeForPlaybackSession(
        viewerBearer, playbackId, timelineMutation(streamId, 30, "PAUSED"));
    var paused = nextChange(socket, playbackId);
    var listed = http.execute(admin, "query { activeStreams { playbackSessionId state } }");
    http.executeForPlaybackSession(viewerBearer, playbackId, destroyMutation(playbackId));
    var ended = nextChange(socket, playbackId);

    assertThat(started.path("profile").path("id").asString())
        .isEqualTo(viewer.profile().getId().toString());
    assertThat(started.path("profile").path("name").asString())
        .isEqualTo(viewer.profile().getName());
    assertThat(started.path("media").path("title").asString()).isEqualTo("Streamed Movie");
    assertThat(started.path("decision").path("formatAttempt").asInt()).isEqualTo(1);
    assertThat(started.path("decision").path("video").path("delivery").asString())
        .isEqualTo("COPY");
    assertThat(paused.path("positionSeconds").asInt()).isEqualTo(30);
    assertThat(paused.path("state").asString()).isEqualTo("PAUSED");
    assertThat(listed.path("data").path("activeStreams").valueStream())
        .filteredOn(stream -> playbackId.equals(stream.path("playbackSessionId").asString()))
        .singleElement()
        .satisfies(stream -> assertThat(stream.path("state").asString()).isEqualTo("PAUSED"));
    assertThat(ended.path("__typename").asString()).isEqualTo("EndedActiveStream");
  }

  // The default probe's keyframes open every 6 s slot, so media segment N covers [6N, 6N + 6) s.
  @Test
  @DisplayName(
      "Should deliver and list the run of produced media segments around a stream's position when"
          + " a ServerAdmin subscribes and queries")
  void shouldDeliverAndListTheProducedRangeAroundAStreamsPositionWhenAServerAdminSubscribes() {
    var admin = adminBearer();
    var socket = connect(admin);
    socket.subscribe("streams", PRODUCED_RANGE_SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var viewerBearer = authTestSupport.profileBearer(viewer);
    var created = create(viewerBearer, savedMovieFile());
    var playback = created.path("data").path("createPlaybackSession").path("playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    var started = nextChange(socket, playbackId);
    var streamId =
        playback.path("currentFormatAttempt").path("streamSession").path("id").asString();
    storeMediaSegments(UUID.fromString(streamId), 0, 4, 5, 6, 7, 9);

    http.executeForPlaybackSession(
        viewerBearer, playbackId, timelineMutation(streamId, 40, "PLAYING"));
    var playing = nextChange(socket, playbackId);
    var listed =
        http.execute(
            admin, "query { activeStreams { playbackSessionId %s } }".formatted(PRODUCED_RANGE));

    assertThat(started.path("producedRange").isNull()).as("range before any segment").isTrue();
    assertProducedRange("subscription", playing.path("producedRange"), 24, 48);
    var listedStream =
        listed
            .path("data")
            .path("activeStreams")
            .valueStream()
            .filter(stream -> playbackId.equals(stream.path("playbackSessionId").asString()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("activeStreams does not list " + playbackId));
    assertProducedRange("query", listedStream.path("producedRange"), 24, 48);
  }

  @Test
  @DisplayName(
      "Should deliver a stream when a stored media segment moves its produced range and a"
          + " ServerAdmin subscribes")
  void shouldDeliverAStreamWhenAStoredMediaSegmentMovesItsProducedRange() {
    var socket = connect(adminBearer());
    socket.subscribe("streams", PRODUCED_RANGE_SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var created = create(authTestSupport.profileBearer(viewer), savedMovieFile());
    var playback = created.path("data").path("createPlaybackSession").path("playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    nextChange(socket, playbackId);
    var streamId =
        UUID.fromString(
            playback.path("currentFormatAttempt").path("streamSession").path("id").asString());

    storeMediaSegments(streamId, 0);
    eventPublisher.publishEvent(
        new MediaSegmentStoredEvent(registrationOf(streamId), "segment0.m4s"));

    var produced = nextChange(socket, playbackId);
    assertProducedRange("subscription", produced.path("producedRange"), 0, 6);
  }

  private static void assertProducedRange(
      String source, JsonNode range, double startSeconds, double endSeconds) {
    assertThat(range.path("startSeconds").asDouble())
        .as("%s start", source)
        .isEqualTo(startSeconds);
    assertThat(range.path("endSeconds").asDouble()).as("%s end", source).isEqualTo(endSeconds);
  }

  private void storeMediaSegments(UUID streamSessionId, int... mediaSegmentIndexes) {
    var registration = registrationOf(streamSessionId);
    streamsWithSegments.add(registration);
    segmentStore.acceptSegmentsOf(registration);
    for (var index : mediaSegmentIndexes) {
      segmentStore.storeSegment(registration, SegmentNames.mediaSegmentName(index), new byte[] {1});
    }
  }

  private StreamSessionRegistration registrationOf(UUID streamSessionId) {
    return streamSessions.findById(streamSessionId).orElseThrow().getRegistration();
  }

  @Test
  @DisplayName(
      "Should link each active stream to its movie, its episode with season and series, or no media"
          + " when a ServerAdmin subscribes and queries")
  void shouldLinkEachActiveStreamToItsMovieEpisodeOrNoMediaWhenAServerAdminSubscribesAndQueries() {
    var admin = adminBearer();
    var socket = connect(admin);
    socket.subscribe("streams", MEDIA_SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie = savedMovie(library);
    var series = savedSeries(library);
    savePoster(movie.getId(), ImageEntityType.MOVIE);
    savePoster(series.getId(), ImageEntityType.SERIES);

    var moviePlayback = startPlayback(fileOf(movie));
    var deliveredMovie = nextChange(socket, moviePlayback).path("media");
    var episodePlayback = startPlayback(savedEpisodeFile(series));
    var deliveredEpisode = nextChange(socket, episodePlayback).path("media");
    var unmatchedPlayback = startPlayback(savedUnmatchedFile(library));
    var deliveredUnmatched = nextChange(socket, unmatchedPlayback).path("media");
    var listed =
        http.execute(admin, "query { activeStreams { playbackSessionId %s } }".formatted(MEDIA));

    assertThat(listed.path("errors").isMissingNode()).as("errors in %s", listed).isTrue();
    var listedStreams = listed.path("data").path("activeStreams");
    assertMovie("subscription", deliveredMovie);
    assertMovie("query", listedMedia(listedStreams, moviePlayback));
    assertEpisode("subscription", deliveredEpisode);
    assertEpisode("query", listedMedia(listedStreams, episodePlayback));
    assertThat(deliveredUnmatched.isNull()).as("subscription unmatched media").isTrue();
    assertThat(listedMedia(listedStreams, unmatchedPlayback).isNull())
        .as("query unmatched media")
        .isTrue();
  }

  @Test
  @DisplayName(
      "Should return a stream's media with a null selectedProfileState and no error when a"
          + " ServerAdmin queries without a selected Profile")
  void shouldReturnAStreamsMediaWithNullSelectedProfileStateWhenAServerAdminHasNoProfile() {
    var identity = authTestSupport.createAdminIdentity();
    identities.add(identity);
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var moviePlayback = startPlayback(fileOf(savedMovie(library)));
    var episodePlayback = startPlayback(savedEpisodeFile(savedSeries(library)));

    var listed =
        http.execute(
            authTestSupport.accountBearer(identity),
            "query { activeStreams { playbackSessionId %s } }"
                .formatted(SELECTED_PROFILE_STATE_MEDIA));

    assertThat(listed.path("errors").isMissingNode()).as("errors in %s", listed).isTrue();
    var listedStreams = listed.path("data").path("activeStreams");
    var movie = listedMedia(listedStreams, moviePlayback);
    var episode = listedMedia(listedStreams, episodePlayback);
    assertThat(movie.path("title").asString()).as("movie title").isEqualTo("Streamed Movie");
    assertEpisodeTitles(episode);
    assertThat(Stream.concat(Stream.of(movie), episodeTitles(episode).stream()))
        .as("selectedProfileState in %s", listed)
        .allSatisfy(title -> assertThat(title.path("selectedProfileState").isNull()).isTrue());
  }

  @Test
  @DisplayName(
      "Should describe the caller's selected Profile, not the viewer's, under a stream's episode,"
          + " season and series when a ServerAdmin of another Household subscribes and queries")
  void
      shouldDescribeTheCallersSelectedProfileUnderAStreamsMediaWhenAServerAdminSubscribesAndQueries() {
    var adminIdentity = authTestSupport.createAdminIdentity();
    identities.add(adminIdentity);
    var admin = authTestSupport.profileBearer(adminIdentity);
    var socket = connect(admin);
    socket.subscribe("streams", SELECTED_PROFILE_STATE_SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var series =
        savedSeries(libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary()));
    var episodeFile = savedEpisodeFile(series);
    changeWatchState(admin, "markWatched", series.getId());

    var playback = startPlayback(episodeFile);
    var delivered = nextChange(socket, playback).path("media");
    var listed =
        http.execute(
            admin,
            "query { activeStreams { playbackSessionId %s } }"
                .formatted(SELECTED_PROFILE_STATE_MEDIA));

    assertThat(listed.path("errors").isMissingNode()).as("errors in %s", listed).isTrue();
    var adminProfileId = adminIdentity.profile().getId().toString();
    assertThat(episodeTitles(delivered))
        .as("delivered titles")
        .allSatisfy(title -> assertSelectedProfileState(title, adminProfileId, "WATCHED"));
    assertThat(episodeTitles(listedMedia(listed.path("data").path("activeStreams"), playback)))
        .as("listed titles")
        .allSatisfy(title -> assertSelectedProfileState(title, adminProfileId, "WATCHED"));
  }

  @Test
  @DisplayName(
      "Should deliver the caller's current watch state under a stream's movie when it changed"
          + " since the stream's previous delivery")
  void
      shouldDeliverTheCallersCurrentWatchStateUnderAStreamsMovieWhenItChangedSinceTheLastDelivery() {
    var adminIdentity = authTestSupport.createAdminIdentity();
    identities.add(adminIdentity);
    var admin = authTestSupport.profileBearer(adminIdentity);
    var socket = connect(admin);
    socket.subscribe("streams", SELECTED_PROFILE_STATE_SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var viewerBearer = authTestSupport.profileBearer(viewer);
    var movie =
        savedMovie(libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary()));
    changeWatchState(admin, "markWatched", movie.getId());

    var created = create(viewerBearer, fileOf(movie));
    var playback = created.path("data").path("createPlaybackSession").path("playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    var started = nextChange(socket, playbackId).path("media");
    changeWatchState(admin, "markUnwatched", movie.getId());
    var streamId =
        playback.path("currentFormatAttempt").path("streamSession").path("id").asString();
    http.executeForPlaybackSession(
        viewerBearer, playbackId, timelineMutation(streamId, 30, "PAUSED"));
    var paused = nextChange(socket, playbackId).path("media");

    var adminProfileId = adminIdentity.profile().getId().toString();
    assertSelectedProfileState(started, adminProfileId, "WATCHED");
    assertSelectedProfileState(paused, adminProfileId, "UNWATCHED");
  }

  private static List<JsonNode> episodeTitles(JsonNode episode) {
    var season = episode.path("season");
    return List.of(episode, season, season.path("series"));
  }

  private static void assertEpisodeTitles(JsonNode episode) {
    var season = episode.path("season");
    assertThat(episode.path("title").asString()).as("episode title").isEqualTo("Pilot");
    assertThat(season.path("seasonNumber").asInt()).as("season number").isEqualTo(2);
    assertThat(season.path("series").path("title").asString())
        .as("series title")
        .isEqualTo("A Series");
  }

  private static void assertSelectedProfileState(
      JsonNode title, String profileId, String watchStatus) {
    var state = title.path("selectedProfileState");
    assertThat(state.path("profile").path("id").asString())
        .as("selected Profile in %s", title)
        .isEqualTo(profileId);
    assertThat(state.path("watchState").path("watchStatus").asString())
        .as("watch status in %s", title)
        .isEqualTo(watchStatus);
  }

  private void changeWatchState(String bearer, String mutation, UUID itemId) {
    var response =
        http.execute(
            bearer,
            "mutation { %s(input: {itemId: \"%s\"}) { userErrors { __typename } } }"
                .formatted(mutation, itemId));
    var userErrors = response.path("data").path(mutation).path("userErrors");
    assertThat(userErrors.isArray()).as("userErrors in %s", response).isTrue();
    assertThat(userErrors.isEmpty()).as("userErrors in %s", response).isTrue();
  }

  private static void assertMovie(String source, JsonNode media) {
    assertThat(media.path("__typename").asString()).as("%s typename", source).isEqualTo("Movie");
    assertThat(media.path("title").asString()).as("%s title", source).isEqualTo("Streamed Movie");
    assertThat(media.path("runtime").asInt()).as("%s runtime", source).isEqualTo(118);
    assertThat(media.path("images").path(0).path("imageType").asString())
        .as("%s poster", source)
        .isEqualTo("POSTER");
  }

  private static void assertEpisode(String source, JsonNode media) {
    var season = media.path("season");
    assertThat(media.path("__typename").asString()).as("%s typename", source).isEqualTo("Episode");
    assertThat(media.path("title").asString()).as("%s title", source).isEqualTo("Pilot");
    assertThat(media.path("episodeNumber").asInt()).as("%s episode", source).isEqualTo(3);
    assertThat(season.path("seasonNumber").asInt()).as("%s season", source).isEqualTo(2);
    assertThat(season.path("series").path("title").asString())
        .as("%s series", source)
        .isEqualTo("A Series");
    assertThat(season.path("series").path("images").path(0).path("imageType").asString())
        .as("%s series poster", source)
        .isEqualTo("POSTER");
  }

  // The active-stream read of the auth session waits on the table's lock, which the timeline report
  // itself never reads. A report that read the stream inside its own transaction would wait with
  // it, holding its connection; one that publishes after commit, on another thread, answers first.
  @Test
  @DisplayName(
      "Should answer a timeline report and deliver its change afterwards when the active-stream"
          + " read waits on a lock")
  void shouldAnswerATimelineReportAndDeliverItsChangeAfterwardsWhenTheActiveStreamReadWaits()
      throws Exception {
    var socket = connect(adminBearer());
    socket.subscribe("streams", SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var viewerBearer = authTestSupport.profileBearer(viewer);
    var created = create(viewerBearer, savedMovieFile());
    var playback = created.path("data").path("createPlaybackSession").path("playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    nextChange(socket, playbackId);
    var streamId =
        playback.path("currentFormatAttempt").path("streamSession").path("id").asString();

    try (var observer = dataSource.getConnection();
        var authSessionLock = dataSource.getConnection()) {
      authSessionLock.setAutoCommit(false);
      try (var statement = authSessionLock.createStatement()) {
        statement.execute("LOCK TABLE auth_session IN ACCESS EXCLUSIVE MODE");
      }

      try (var report =
          BoundedTask.start(() ->
              http.executeForPlaybackSession(
                  viewerBearer, playbackId, timelineMutation(streamId, 30, "PAUSED")))) {
        awaitBlockedBackendPid(observer, backendPid(authSessionLock), null);

        var answered = report.await(Duration.ofSeconds(5));

        assertThat(answered.path("errors").isMissingNode()).as("errors in %s", answered).isTrue();
      }

      authSessionLock.rollback();
    }

    var paused = nextChange(socket, playbackId);
    assertThat(paused.path("positionSeconds").asInt()).isEqualTo(30);
    assertThat(paused.path("state").asString()).isEqualTo("PAUSED");
  }

  @Test
  @DisplayName(
      "Should end the stream in the active streams and tell its viewer why when a ServerAdmin ends"
          + " it")
  void shouldEndTheStreamInTheActiveStreamsAndTellItsViewerWhyWhenAServerAdminEndsIt() {
    var admin = adminBearer();
    var playbackId = startPlayback(savedMovieFile());
    var adminSocket = connect(admin);
    adminSocket.subscribe("streams", SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    var viewerSocket = connect(authTestSupport.profileBearer(viewer));
    viewerSocket.subscribe("playback", playbackSubscription(playbackId));
    activeSubscriptions.awaitCount("playbackSessionChanged", 1);

    var ended = http.execute(admin, endMutation(playbackId));

    assertThat(ended.at(END + "/playbackSessionId").asString()).isEqualTo(playbackId);
    assertThat(ended.at(END + "/userErrors").isEmpty()).as(ended.toPrettyString()).isTrue();
    assertThat(nextChange(adminSocket, playbackId).path("__typename").asString())
        .isEqualTo("EndedActiveStream");
    assertThat(isListed(admin, playbackId)).isFalse();
    var told = viewerSocket.nextMessageFor("playback");
    var error = told.at("/payload/data/playbackSessionChanged/currentFormatAttempt/error");
    assertThat(error.path("__typename").asString())
        .as(told.toPrettyString())
        .isEqualTo("PlaybackEndedByServerAdminError");
    assertThat(error.path("message").asString()).isEqualTo("A server admin ended this stream.");
  }

  // The player's last report can arrive after the end, and only stored progress lets it in.
  @Test
  @DisplayName("Should keep the viewer's watch progress when a ServerAdmin ends the stream")
  void shouldKeepTheViewersWatchProgressWhenAServerAdminEndsTheStream() {
    var viewerBearer = authTestSupport.profileBearer(viewer);
    var playback =
        create(viewerBearer, savedMovieFile()).at("/data/createPlaybackSession/playbackSession");
    var playbackId = playback.path("id").asString();
    openPlaybacks.add(playbackId);
    var streamId = playback.at("/currentFormatAttempt/streamSession/id").asString();
    http.executeForPlaybackSession(
        viewerBearer, playbackId, timelineMutation(streamId, 30, "PLAYING"));

    http.execute(adminBearer(), endMutation(playbackId));

    assertThat(streamSessions.findById(UUID.fromString(streamId))).isEmpty();
    assertThat(storedPosition(streamId)).hasValue(30);
    var late =
        http.executeForPlaybackSession(
            viewerBearer, playbackId, timelineMutation(streamId, 40, "PLAYING"));
    assertThat(late.path("errors").isMissingNode()).as("errors in %s", late).isTrue();
    assertThat(storedPosition(streamId)).hasValue(40);
    assertThat(isListed(adminBearer(), playbackId)).isFalse();
  }

  private Optional<Integer> storedPosition(String streamId) {
    return sessionProgressRepository
        .findBySessionId(UUID.fromString(streamId))
        .map(SessionProgress::getPositionSeconds);
  }

  @Test
  @DisplayName(
      "Should answer the same when the stream already ended or never existed and a ServerAdmin"
          + " ends it")
  void shouldAnswerTheSameWhenTheStreamAlreadyEndedOrNeverExistedAndAServerAdminEndsIt() {
    var admin = adminBearer();
    var ended = startPlayback(savedMovieFile());
    var unknown = UUID.randomUUID().toString();
    var first = http.execute(admin, endMutation(ended));

    var again = http.execute(admin, endMutation(ended));
    var never = http.execute(admin, endMutation(unknown));

    assertThat(again).isEqualTo(first);
    assertThat(never.toString().replace(unknown, ended)).isEqualTo(first.toString());
  }

  @Test
  @DisplayName("Should name the input field when the ID of the stream to end is malformed")
  void shouldNameTheInputFieldWhenTheIdOfTheStreamToEndIsMalformed() {
    var refused = http.execute(adminBearer(), endMutation("not-an-id"));

    assertThat(refused.at(END + "/playbackSessionId").isNull()).isTrue();
    assertThat(refused.at(END + "/userErrors/0/__typename").asString()).isEqualTo("InvalidIdError");
    assertThat(refused.at(END + "/userErrors/0/inputPath/0").asString())
        .isEqualTo("playbackSessionId");
  }

  // The viewer's own Profile ends its stream with destroyPlaybackSession.
  @Test
  @DisplayName(
      "Should refuse with FORBIDDEN and play on when anyone but a ServerAdmin on a session of their"
          + " own ends a stream")
  void shouldRefuseWithForbiddenAndPlayOnWhenAnyoneButAServerAdminEndsAStream() {
    var admin = authTestSupport.createAdminIdentity();
    identities.add(admin);
    var playbackId = startPlayback(savedMovieFile());

    var byTheViewer = http.execute(authTestSupport.profileBearer(viewer), endMutation(playbackId));
    var onADevice =
        http.execute(authTestSupport.deviceBoundProfileBearer(admin), endMutation(playbackId));

    assertThat(firstErrorCode(byTheViewer)).isEqualTo("FORBIDDEN");
    assertThat(firstErrorCode(onADevice)).isEqualTo("FORBIDDEN");
    assertThat(isListed(authTestSupport.profileBearer(admin), playbackId)).isTrue();
  }

  private boolean isListed(String admin, String playbackId) {
    return http.execute(admin, "query { activeStreams { playbackSessionId } }")
        .at("/data/activeStreams")
        .valueStream()
        .anyMatch(stream -> playbackId.equals(stream.path("playbackSessionId").asString()));
  }

  private static String endMutation(String playbackId) {
    return """
    mutation {
      administrativelyEndPlaybackSession(input: {playbackSessionId: "%s"}) {
        playbackSessionId
        userErrors { __typename ... on InvalidIdError { inputPath } }
      }
    }
    """
        .formatted(playbackId);
  }

  private static String playbackSubscription(String playbackId) {
    return """
    subscription {
      playbackSessionChanged(playbackSessionId: "%s") {
        currentFormatAttempt {
          ... on FailedPlaybackFormatAttempt { error { __typename ... on MutationError { message } } }
        }
      }
    }
    """
        .formatted(playbackId);
  }

  @Test
  @DisplayName(
      "Should refuse activeStreamsChanged and activeStreams with FORBIDDEN when the Profile is not"
          + " a ServerAdmin")
  void shouldRefuseActiveStreamsWithForbiddenWhenTheProfileIsNotAServerAdmin() {
    assertRefused(authTestSupport.profileBearer(viewer));
  }

  @Test
  @DisplayName(
      "Should refuse activeStreamsChanged and activeStreams with FORBIDDEN when a ServerAdmin's"
          + " session is device-bound")
  void shouldRefuseActiveStreamsWithForbiddenWhenAServerAdminsSessionIsDeviceBound() {
    var identity = authTestSupport.createAdminIdentity();
    identities.add(identity);

    assertRefused(authTestSupport.deviceBoundProfileBearer(identity));
  }

  @ParameterizedTest
  @EnumSource(Revocation.class)
  @DisplayName(
      "Should end activeStreamsChanged with FORBIDDEN before delivering a stream when the"
          + " ServerAdmin loses authority after subscribing")
  void shouldEndActiveStreamsChangedWithForbiddenWhenTheServerAdminLosesAuthorityAfterSubscribing(
      Revocation revocation) {
    var admin = authTestSupport.createAdminIdentity();
    identities.add(admin);
    var socket = connect(authTestSupport.profileBearer(admin));
    socket.subscribe("streams", SUBSCRIPTION);
    activeSubscriptions.awaitCount(FIELD, 1);
    revocation.apply(userAccountRepository, admin);

    var created = create(authTestSupport.profileBearer(viewer), savedMovieFile());
    var playbackId =
        created.path("data").path("createPlaybackSession").path("playbackSession").path("id");
    openPlaybacks.add(playbackId.asString());
    var ending = nextMessageOtherThanAnEarlierStream(socket, playbackId.asString());

    assertThat(ending.path("type").asString()).isEqualTo("error");
    assertThat(ending.path("payload").path(0).path("extensions").path("code").asString())
        .isEqualTo("FORBIDDEN");
    activeSubscriptions.awaitNoneActive();
  }

  enum Revocation {
    DEMOTED {
      @Override
      void revoke(UserAccount account) {
        account.setServerAdmin(false);
      }
    },
    DISABLED {
      @Override
      void revoke(UserAccount account) {
        account.setEnabled(false);
      }
    };

    abstract void revoke(UserAccount account);

    void apply(UserAccountRepository accounts, AuthTestSupport.TestIdentity identity) {
      var account = accounts.findById(identity.account().getId()).orElseThrow();
      revoke(account);
      accounts.saveAndFlush(account);
    }
  }

  // A stream that another test left may still announce itself before the revocation lands, but no
  // message may carry this test's stream.
  private static JsonNode nextMessageOtherThanAnEarlierStream(
      GraphQlTransportWsTestClient socket, String playbackId) {
    while (true) {
      var message = socket.nextMessageFor("streams");
      if (!"next".equals(message.path("type").asString())) {
        return message;
      }

      var change = message.path("payload").path("data").path(FIELD);
      assertThat(change.path("playbackSessionId").asString())
          .as("a change of this test's stream reached a subscriber without authority")
          .isNotEqualTo(playbackId);
    }
  }

  private void assertRefused(String bearer) {
    var socket = connect(bearer);
    socket.subscribe("streams", SUBSCRIPTION);

    var refusal = socket.nextMessageFor("streams");
    var queried = http.execute(bearer, "query { activeStreams { playbackSessionId } }");

    assertThat(refusal.path("type").asString()).isEqualTo("next");
    assertThat(firstErrorCode(refusal.path("payload"))).isEqualTo("FORBIDDEN");
    assertThat(socket.nextMessageFor("streams").path("type").asString()).isEqualTo("complete");
    assertThat(activeSubscriptions.count(FIELD)).isZero();
    assertThat(firstErrorCode(queried)).isEqualTo("FORBIDDEN");
  }

  // The next change of one playback session, skipping changes of streams that other tests left.
  private static JsonNode nextChange(GraphQlTransportWsTestClient socket, String playbackId) {
    while (true) {
      var payload = socket.nextMessageFor("streams").path("payload");
      assertThat(payload.path("errors").isMissingNode()).as("errors in %s", payload).isTrue();
      var change = payload.path("data").path(FIELD);
      if (playbackId.equals(change.path("playbackSessionId").asString())) {
        return change;
      }
    }
  }

  private static JsonNode listedMedia(JsonNode activeStreams, String playbackId) {
    return activeStreams
        .valueStream()
        .filter(stream -> playbackId.equals(stream.path("playbackSessionId").asString()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("activeStreams does not list " + playbackId))
        .path("media");
  }

  private String startPlayback(UUID mediaFileId) {
    var created = create(authTestSupport.profileBearer(viewer), mediaFileId);
    assertThat(created.path("errors").isMissingNode()).as("errors in %s", created).isTrue();
    var playbackId =
        created
            .path("data")
            .path("createPlaybackSession")
            .path("playbackSession")
            .path("id")
            .asString();
    assertThat(playbackId).as("playback session id in %s", created).isNotBlank();
    openPlaybacks.add(playbackId);
    return playbackId;
  }

  private UUID savedMovieFile() {
    return fileOf(
        savedMovie(libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary())));
  }

  private Movie savedMovie(Library library) {
    return movieRepository.saveAndFlush(
        Movie.builder()
            .title("Streamed Movie")
            .titleSort("Streamed Movie")
            .runtime(118)
            .library(library)
            .files(Set.of(fileIn(library).status(MediaFileStatus.MATCHED).build()))
            .build());
  }

  private static UUID fileOf(Movie movie) {
    return movie.getFiles().iterator().next().getId();
  }

  private Series savedSeries(Library library) {
    return seriesRepository.saveAndFlush(
        Series.builder().title("A Series").titleSort("A Series").library(library).build());
  }

  private void savePoster(UUID entityId, ImageEntityType entityType) {
    imageRepository.saveAndFlush(
        ImageFixture.imageBuilder(entityId)
            .entityType(entityType)
            .key("/poster.jpg")
            .path(entityType.name().toLowerCase(Locale.ROOT) + "/poster.jpg")
            .build());
  }

  private UUID savedEpisodeFile(Series series) {
    var library = series.getLibrary();
    var season =
        seasonRepository.saveAndFlush(
            Season.builder().seasonNumber(2).series(series).library(library).build());
    var episode =
        episodeRepository.saveAndFlush(
            Episode.builder()
                .title("Pilot")
                .episodeNumber(3)
                .season(season)
                .library(library)
                .files(Set.of(fileIn(library).status(MediaFileStatus.MATCHED).build()))
                .build());
    return episode.getFiles().iterator().next().getId();
  }

  private UUID savedUnmatchedFile(Library library) {
    return mediaFileRepository
        .saveAndFlush(fileIn(library).status(MediaFileStatus.UNMATCHED).build())
        .getId();
  }

  private static MediaFile.MediaFileBuilder<?, ?> fileIn(Library library) {
    return MediaFile.builder()
        .libraryId(library.getId())
        .filename(UUID.randomUUID() + ".mkv")
        .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv");
  }

  private String adminBearer() {
    var identity = authTestSupport.createAdminIdentity();
    identities.add(identity);
    return authTestSupport.profileBearer(identity);
  }

  private GraphQlTransportWsTestClient connect(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    sockets.add(socket);
    return socket;
  }

  private JsonNode create(String bearer, UUID mediaFileId) {
    var playbackSessionId = UUID.randomUUID().toString();
    return http.executeForPlaybackSession(
        bearer, playbackSessionId, createMutation(playbackSessionId, mediaFileId));
  }

  private static String createMutation(String playbackSessionId, UUID mediaFileId) {
    return """
    mutation {
      createPlaybackSession(
        input: {playbackSessionId: "%s", mediaFileId: "%s", capabilities: %s}
      ) {
        playbackSession {
          id
          currentFormatAttempt { ... on ReadyPlaybackFormatAttempt { streamSession { id } } }
        }
      }
    }
    """
        .formatted(playbackSessionId, mediaFileId, CAPABILITIES);
  }

  private static String timelineMutation(String streamId, int positionSeconds, String state) {
    return """
    mutation {
      reportStreamSessionTimeline(sessionId: "%s", positionSeconds: %d, state: %s)
    }
    """
        .formatted(streamId, positionSeconds, state);
  }

  private static String destroyMutation(String playbackId) {
    return """
    mutation {
      destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
    }
    """
        .formatted(playbackId);
  }
}
