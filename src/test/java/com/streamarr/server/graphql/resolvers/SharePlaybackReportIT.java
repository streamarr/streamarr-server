package com.streamarr.server.graphql.resolvers;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.jooq.generated.tables.PlaybackReport.PLAYBACK_REPORT;
import static com.streamarr.server.support.GraphQlTestSupport.graphqlRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fakes.FakeCreatingStreamingService;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.MediaEntityFixture;
import com.streamarr.server.graphql.dto.PlaybackReportsChange;
import com.streamarr.server.graphql.subscriptions.SubscriptionBroadcaster;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.auth.ProfileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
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
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private AuthTestSupport auth;
  @Autowired private JwtDecoder jwtDecoder;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private SubscriptionBroadcaster<PlaybackReportsChange> playbackReportChanges;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private ProfileRepository profileRepository;
  @Autowired private DSLContext dsl;

  private TestIdentity viewer;
  private TestIdentity admin;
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
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    movie = movieRepository.saveAndFlush(MediaEntityFixture.movieWithFile(library));
  }

  @AfterEach
  void closePlayback() {
    playbackSessions.closeMediaFiles(Set.of(mediaFileId()));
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

  private PlaybackSessionSnapshot startPlayback(String bearer) {
    return acceptedPlayback(
        playbackSessions.start(
            startPlaybackBuilder()
                .identity(AuthenticatedIdentity.fromJwt(jwtDecoder.decode(bearer)))
                .mediaFileId(mediaFileId())
                .build()));
  }

  private UUID mediaFileId() {
    return movie.getFiles().iterator().next().getId();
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
