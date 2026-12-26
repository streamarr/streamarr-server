package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.jooq.generated.tables.BaseCollectable.BASE_COLLECTABLE;
import static com.streamarr.server.jooq.generated.tables.Notification.NOTIFICATION;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.Episode;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.Season;
import com.streamarr.server.domain.media.Series;
import com.streamarr.server.domain.notification.RecipientReference;
import com.streamarr.server.domain.notification.SubjectReference;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.graphql.subscriptions.SubscriptionBroadcaster;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.auth.UserAccountRepository;
import com.streamarr.server.repositories.media.EpisodeRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.repositories.media.SeasonRepository;
import com.streamarr.server.repositories.media.SeriesRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.ProfileCastSupport;
import com.streamarr.server.support.StoredNotificationRows;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Sharing a playback report over HTTP, decided by the live facts that decide playback. */
@Tag("IntegrationTest")
@DisplayName("Share Playback Report Integration Tests")
@Import(SharePlaybackReportIT.StreamsWithoutAWorker.class)
class SharePlaybackReportIT extends AbstractIntegrationTest {

  private static final String SHARE =
      """
      mutation { sharePlaybackReport(input: {
        playbackSessionId: "%s", streamSessionId: "%s", submissionId: "%s", note: "It stutters"
        player: {stalls: 3}
      }) { playbackReportId userErrors { __typename } } }
      """;
  private static final String REPORT =
      """
      query { playbackReport(id: "%s") {
        profileId note player { stalls } media { ... on Movie { title } }
      } }
      """;

  private static final String NOTIFICATIONS =
      """
      query { unreadNotificationCount notifications { edges { node {
        __typename message unread
        ... on PlaybackReportSharedNotification {
          playbackReportId profileName mediaTitle seasonNumber episodeNumber
        }
      } } } }
      """;
  private static final String MARK_READ =
      """
      mutation { markPlaybackReportRead(input: {playbackReportId: "%s"}) {
        playbackReport { id readAt } userErrors { __typename }
      } }
      """;
  private static final String MARK_NOTIFICATIONS_READ =
      """
      mutation { markNotificationsRead(input: {notificationIds: ["%s"]}) {
        userErrors { __typename }
      } }
      """;

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport auth;
  @Autowired private ProfileCastSupport cast;
  @Autowired private JwtDecoder jwtDecoder;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private SubscriptionBroadcaster<PlaybackReportsChange> playbackReportChanges;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private SeriesRepository seriesRepository;
  @Autowired private SeasonRepository seasonRepository;
  @Autowired private EpisodeRepository episodeRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private UserAccountRepository userAccountRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;

  private final Set<UUID> played = new HashSet<>();
  private final List<TestIdentity> otherAdmins = new ArrayList<>();
  private TestIdentity viewer;
  private TestIdentity admin;
  private Library library;
  private Movie movie;

  /** Starts stream sessions without a worker. */
  @TestConfiguration
  static class StreamsWithoutAWorker {

    @Bean
    @Primary
    FakeCreatingStreamingService streamsWithoutAWorker() {
      return new FakeCreatingStreamingService();
    }
  }

  @BeforeEach
  void createViewerAndServerAdmin() {
    viewer = auth.createIdentity();
    admin = auth.createAdminIdentity();
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    movie = movieRepository.saveAndFlush(movieNamedEverlight());
  }

  private Movie movieNamedEverlight() {
    var saved = MediaEntityFixture.movieWithFile(library);
    saved.setTitle("Everlight");
    return saved;
  }

  @AfterEach
  void closePlayback() {
    playbackSessions.closeMediaFiles(played);
    dsl.deleteFrom(NOTIFICATION)
        .where(NOTIFICATION.SUBJECT_TYPE.eq(SubjectReference.PLAYBACK_REPORT_TYPE))
        .execute();
    otherAdmins.forEach(auth::deleteIdentity);
    if (profileRepository.existsById(viewer.profile().getId())) {
      auth.deleteIdentity(viewer);
    }

    auth.deleteIdentity(admin);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsThatMayPlay")
  @DisplayName("Should let a ServerAdmin read the report when a viewer shares what they watch")
  void shouldLetAServerAdminReadTheReportWhenAViewerSharesWhatTheyWatch(
      BiFunction<AuthTestSupport, TestIdentity, String> bearerOf) throws Exception {
    var bearer = bearerOf.apply(auth, viewer);
    var playing = startPlayback(bearer);

    var shared = execute(share(bearer, playing));

    assertThat(shared.has("errors")).as("%s", shared).isFalse();
    assertThat(shared.at("/data/sharePlaybackReport/userErrors")).as("%s", shared).isEmpty();
    var reportId = shared.at("/data/sharePlaybackReport/playbackReportId").asString();
    var read = execute(graphqlRequest(auth.accountBearer(admin), REPORT.formatted(reportId)));
    assertThat(read.at("/data/playbackReport"))
        .isEqualTo(
            objectMapper.readTree(
                """
                {
                  "profileId": "%s", "note": "It stutters", "player": {"stalls": 3},
                  "media": {"title": "%s"}
                }
                """
                    .formatted(viewer.profile().getId(), movie.getTitle())));
    assertThat(
            dsl.select(PLAYBACK_REPORT.CREATED_BY)
                .from(PLAYBACK_REPORT)
                .where(PLAYBACK_REPORT.ID.eq(UUID.fromString(reportId)))
                .fetchSingle(PLAYBACK_REPORT.CREATED_BY))
        .isEqualTo(viewer.account().getId());
  }

  @Test
  @DisplayName("Should tell the open lists of a report once when a viewer sends it twice")
  void shouldTellTheOpenListsOfAReportOnceWhenAViewerSendsItTwice() throws Exception {
    var bearer = auth.profileBearer(viewer);
    var playing = startPlayback(bearer);
    var changes = new CopyOnWriteArrayList<PlaybackReportsChange>();
    var openList = playbackReportChanges.register().subscribe(changes::add);
    var submissionId = UUID.randomUUID();

    var first = idIn(execute(share(bearer, playing, submissionId)));
    var resent = idIn(execute(share(bearer, playing, submissionId)));
    var next = idIn(execute(share(bearer, playing, UUID.randomUUID())));

    assertThat(resent).isEqualTo(first);
    await()
        .untilAsserted(() ->
            assertThat(changes)
                .containsExactly(
                    new PlaybackReportsChange(List.of(first)),
                    new PlaybackReportsChange(List.of(next))));
    openList.dispose();
  }

  private static UUID idIn(JsonNode shared) {
    return UUID.fromString(shared.at("/data/sharePlaybackReport/playbackReportId").asString());
  }

  static Stream<Named<BiFunction<AuthTestSupport, TestIdentity, String>>> sessionsThatMayPlay() {
    return Stream.of(
        named("an Account session", AuthTestSupport::profileBearer),
        named("a linked TV", AuthTestSupport::deviceBoundProfileBearer));
  }

  @Test
  @DisplayName(
      "Should answer as every other playback operation when the viewer's Profile was deleted")
  void shouldAnswerAsEveryOtherPlaybackOperationWhenTheViewersProfileWasDeleted() throws Exception {
    var bearer = auth.profileBearer(viewer);
    var playing = startPlayback(bearer);
    auth.deleteIdentity(viewer);

    var shared = execute(share(bearer, playing));
    var read =
        execute(
            forPlayback(
                playing,
                graphqlRequest(
                    bearer,
                    "query { playbackSession(id: \"%s\") { id } }"
                        .formatted(playing.playbackSessionId()))));

    assertThat(errorCodeOf(read)).as("%s", read).isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(errorCodeOf(shared)).as("%s", shared).isEqualTo(errorCodeOf(read));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsThatMayPlay")
  @DisplayName(
      "Should tell the home's only ServerAdmin when another Profile shares under their Account")
  void shouldTellTheHomesOnlyServerAdminWhenAnotherProfileSharesUnderTheirAccount(
      BiFunction<AuthTestSupport, TestIdentity, String> bearerOf) throws Exception {
    var robin = cast.profileManagedBy(admin, ProfileFixture.defaultProfileBuilder().name("Robin"));

    var robinSelected = auth.signInAgain(admin.toBuilder().profile(robin).build());

    var report = shared(bearerOf.apply(auth, robinSelected));

    assertThat(newsOf(admin, report)).hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sessionsThatMayPlay")
  @DisplayName(
      "Should tell the other ServerAdmins alone when a ServerAdmin shares from their Personal"
          + " Profile")
  void shouldTellTheOtherServerAdminsAloneWhenAServerAdminSharesFromTheirPersonalProfile(
      BiFunction<AuthTestSupport, TestIdentity, String> bearerOf) throws Exception {
    var enabled = createServerAdmin();
    var disabled = createServerAdmin();
    cast.enable(disabled, false);

    var report = shared(bearerOf.apply(auth, admin));

    assertThat(newsOf(admin, report)).isEmpty();
    assertThat(newsOf(enabled, report)).hasSize(1);
    assertThat(newsOf(disabled, report)).hasSize(1);
  }

  @Test
  @DisplayName(
      "Should tell every ServerAdmin once and nobody else when a viewer sends the report twice")
  void shouldTellEveryServerAdminOnceAndNobodyElseWhenAViewerSendsTheReportTwice()
      throws Exception {
    var otherAdmin = createServerAdmin();
    var bearer = auth.profileBearer(viewer);
    var playing = startPlayback(bearer);
    var submissionId = UUID.randomUUID();

    var report = idIn(execute(share(bearer, playing, submissionId)));
    markNotificationsRead(admin, report);
    var told = newsOf(admin, report);
    idIn(execute(share(bearer, playing, submissionId)));

    assertThat(told).hasSize(1);
    assertThat(newsOf(admin, report)).isEqualTo(told);
    assertThat(newsOf(otherAdmin, report)).hasSize(1);
    assertThat(newsOf(viewer, report)).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Watched.class)
  @DisplayName(
      "Should keep the names of the Profile and the title when both change after the report was"
          + " shared")
  void shouldKeepTheNamesOfTheProfileAndTheTitleWhenBothChangeAfterTheReportWasShared(
      Watched watched) throws Exception {
    cast.rename(viewer.profile(), "Robin");
    var mediaFileId = watched.mediaFileOf(this);

    var report = shared(auth.profileBearer(viewer), mediaFileId);
    cast.rename(viewer.profile(), "Sasha");
    renameEveryTitle();

    var read = execute(graphqlRequest(auth.accountBearer(admin), NOTIFICATIONS));
    assertThat(read.has("errors")).as("%s", read).isFalse();
    assertThat(read.path("data"))
        .isEqualTo(
            objectMapper.readTree(
                """
                {
                  "unreadNotificationCount": 1,
                  "notifications": {"edges": [{"node": {
                    "__typename": "PlaybackReportSharedNotification", "unread": true,
                    "playbackReportId": "%s", "profileName": "Robin", %s
                  }}]}
                }
                """
                    .formatted(report, watched.named)));
  }

  private void renameEveryTitle() {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(BASE_COLLECTABLE)
            .set(BASE_COLLECTABLE.TITLE, "Renamed")
            .where(BASE_COLLECTABLE.LIBRARY_ID.eq(library.getId()))
            .execute());
  }

  /** What the viewer watches, and how the Notification names it. */
  enum Watched {
    MOVIE(
        """
        "message": "“Robin” shared a playback report about “Everlight”.",
        "mediaTitle": "Everlight", "seasonNumber": null, "episodeNumber": null
        """) {
      @Override
      UUID mediaFileOf(SharePlaybackReportIT test) {
        return test.mediaFileId();
      }
    },
    EPISODE(
        """
        "message": "“Robin” shared a playback report about “Northern Line” S2 E5.",
        "mediaTitle": "Northern Line", "seasonNumber": 2, "episodeNumber": 5
        """) {
      @Override
      UUID mediaFileOf(SharePlaybackReportIT test) {
        return test.episodeFile();
      }
    },
    FILE_WITHOUT_A_MATCHED_TITLE(
        """
        "message": "“Robin” shared a playback report.",
        "mediaTitle": null, "seasonNumber": null, "episodeNumber": null
        """) {
      @Override
      UUID mediaFileOf(SharePlaybackReportIT test) {
        return test.saveFileOf(null);
      }
    };

    private final String named;

    Watched(String named) {
      this.named = named;
    }

    abstract UUID mediaFileOf(SharePlaybackReportIT test);
  }

  @Test
  @DisplayName(
      "Should keep each ServerAdmin's Notification unread when one of them marks the report read")
  void shouldKeepEachServerAdminsNotificationUnreadWhenOneOfThemMarksTheReportRead()
      throws Exception {
    var otherAdmin = createServerAdmin();
    var report = shared(auth.profileBearer(viewer));

    var marked = execute(graphqlRequest(auth.accountBearer(admin), MARK_READ.formatted(report)));

    var read = marked.at("/data/markPlaybackReportRead/playbackReport");
    assertThat(read.path("id").asString()).as("%s", marked).isEqualTo(report.toString());
    assertThat(read.path("readAt").isString()).as("%s", marked).isTrue();
    assertThat(unreadNotificationCountOf(admin)).isEqualTo(1);
    assertThat(unreadNotificationCountOf(otherAdmin)).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "Should keep the Notification and refuse the report when its recipient is no ServerAdmin any"
          + " more")
  void shouldKeepTheNotificationAndRefuseTheReportWhenItsRecipientIsNoServerAdminAnyMore()
      throws Exception {
    var former = createServerAdmin();
    var report = shared(auth.profileBearer(viewer));
    var account = userAccountRepository.findById(former.account().getId()).orElseThrow();
    account.setServerAdmin(false);
    userAccountRepository.saveAndFlush(account);

    var read = execute(graphqlRequest(auth.accountBearer(former), REPORT.formatted(report)));

    assertThat(unreadNotificationCountOf(former)).isEqualTo(1);
    assertThat(errorCodeOf(read)).as("%s", read).isEqualTo("FORBIDDEN");
  }

  private void markNotificationsRead(TestIdentity reader, UUID report) throws Exception {
    var news = newsOf(reader, report).getFirst();
    execute(
        graphqlRequest(auth.accountBearer(reader), MARK_NOTIFICATIONS_READ.formatted(news.id())));
    assertThat(newsOf(reader, report).getFirst().readAt()).isPresent();
  }

  private int unreadNotificationCountOf(TestIdentity identity) throws Exception {
    return execute(graphqlRequest(auth.accountBearer(identity), NOTIFICATIONS))
        .at("/data/unreadNotificationCount")
        .asInt();
  }

  private List<StoredNotificationRows.Row> newsOf(TestIdentity identity, UUID report) {
    var recipient = RecipientReference.account(identity.account().getId());
    return new StoredNotificationRows(dsl)
        .about(SubjectReference.playbackReport(report)).stream()
            .filter(news -> news.recipient().equals(recipient))
            .toList();
  }

  private TestIdentity createServerAdmin() {
    var created = auth.createAdminIdentity();
    otherAdmins.add(created);
    return created;
  }

  /** Plays the movie and shares a report about it. */
  private UUID shared(String bearer) throws Exception {
    return shared(bearer, mediaFileId());
  }

  private UUID shared(String bearer, UUID mediaFileId) throws Exception {
    return idIn(execute(share(bearer, startPlayback(bearer, mediaFileId))));
  }

  private PlaybackSessionSnapshot startPlayback(String bearer) {
    return startPlayback(bearer, mediaFileId());
  }

  private PlaybackSessionSnapshot startPlayback(String bearer, UUID mediaFileId) {
    played.add(mediaFileId);
    return acceptedPlayback(
        playbackSessions.start(
            startPlaybackBuilder()
                .identity(AuthenticatedIdentity.fromJwt(jwtDecoder.decode(bearer)))
                .mediaFileId(mediaFileId)
                .build()));
  }

  private UUID mediaFileId() {
    return movie.getFiles().iterator().next().getId();
  }

  /** The file of season 2, episode 5 of a series. */
  private UUID episodeFile() {
    var series =
        seriesRepository.saveAndFlush(
            Series.builder().title("Northern Line").library(library).build());
    var season =
        seasonRepository.saveAndFlush(
            Season.builder().seasonNumber(2).series(series).library(library).build());
    var episode =
        episodeRepository.saveAndFlush(
            Episode.builder()
                .title("Breakage")
                .episodeNumber(5)
                .season(season)
                .library(library)
                .build());
    return saveFileOf(episode.getId());
  }

  private UUID saveFileOf(UUID mediaId) {
    var file = MediaEntityFixture.buildMatchedMediaFile(mediaId);
    file.setLibraryId(library.getId());
    return mediaFileRepository.saveAndFlush(file).getId();
  }

  private static MockHttpServletRequestBuilder share(
      String bearer, PlaybackSessionSnapshot playing) {
    return share(bearer, playing, UUID.randomUUID());
  }

  private static MockHttpServletRequestBuilder share(
      String bearer, PlaybackSessionSnapshot playing, UUID submissionId) {
    var streamSessionId = playing.currentFormatAttempt().streamSessionId();
    return forPlayback(
        playing,
        graphqlRequest(
            bearer, SHARE.formatted(playing.playbackSessionId(), streamSessionId, submissionId)));
  }

  private static MockHttpServletRequestBuilder forPlayback(
      PlaybackSessionSnapshot playing, MockHttpServletRequestBuilder request) {
    return request.queryParam("ps", playing.playbackSessionId().toString());
  }

  private static String errorCodeOf(JsonNode response) {
    return response.at("/errors/0/extensions/code").asString();
  }

  private JsonNode execute(MockHttpServletRequestBuilder request) throws Exception {
    var body =
        mockMvc
            .perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(body);
  }
}
