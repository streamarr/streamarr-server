package com.streamarr.server.controllers;

import static com.streamarr.server.fixtures.PlaybackSessionFixture.endBySweep;
import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.support.GraphQlResults.firstErrorCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.PlaybackSnapshot;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.WatchStatus;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification;
import com.streamarr.server.services.watchprogress.WatchStatusService;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlResults;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

/**
 * The playback session ID that the client chooses, over real HTTP (ADR 0119): the server takes it
 * from createPlaybackSession, and every stream URL and playback GraphQL request carries it as ps.
 */
@Tag("IntegrationTest")
@DisplayName("Playback Session ID Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class PlaybackSessionIdIT extends AbstractIntegrationTest {

  private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]+)\"");
  private static final String CREATED = "/data/createPlaybackSession";
  private static final int REPORTED_POSITION_SECONDS = 42;
  // A stream session ID with letters, which uppercase changes.
  private static final UUID HELD_STREAM_SESSION_ID =
      UUID.fromString("abcdef00-5e47-4efa-9716-b97fb2f04e12");
  private static final String HELD_STREAM_SESSION_IN_UPPERCASE =
      "ABCDEF00-5E47-4EFA-9716-B97FB2F04E12";
  private static final String CAPABILITIES =
      """
      {
        video: [{
          codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 52}]
          maxBitDepth: 8, maxWidth: 3840, maxHeight: 2160, maxFrameRate: 60
          compatibleBases: [SDR], dolbyVisionProfiles: [], hdr10Plus: false, hls: true
        }]
        audio: [{codec: AAC, maxChannels: 2, hls: true}]
        selectsAudioTrackInDirectPlay: false
      }\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private MediaFileContainerInfoRepository probeResults;
  @Autowired private RuntimeStreamSessionRegistry runtimeRegistry;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private StreamingService streamingService;
  @Autowired private SignedDecisionsService signedDecisionsService;
  @Autowired private JwtDecoder jwtDecoder;
  @Autowired private WatchStatusService watchStatusService;

  @TestBean JobAttemptControl jobAttemptControl;

  @TempDir private Path directory;

  private final HttpClient http = HttpClient.newHttpClient();
  private final List<GraphQlHttpTestClient> clients = new ArrayList<>();
  private final List<AuthTestSupport.TestIdentity> otherIdentities = new ArrayList<>();
  private AuthTestSupport.TestIdentity identity;
  private MediaFile mediaFile;

  static JobAttemptControl jobAttemptControl() {
    return new FakeTranscodeExecutor();
  }

  @BeforeEach
  void setUp() throws Exception {
    identity = authTestSupport.createIdentity();
    mediaFile = probedSource();
  }

  // Closing a playback session ends its stream sessions, so no test's ID stays in use.
  @AfterEach
  void tearDown() {
    runtimeRegistry.remove(reg(HELD_STREAM_SESSION_ID));
    playbackSessions.closeMediaFiles(Set.of(mediaFile.getId()));
    clients.forEach(GraphQlHttpTestClient::close);
    http.close();
    authTestSupport.deleteIdentity(identity);
    otherIdentities.forEach(authTestSupport::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should carry the chosen playback session ID and the playback token on every URI of every"
          + " playlist when the client creates the playback session through /graphql?ps=")
  void shouldCarryTheChosenIdAndThePlaybackTokenOnEveryPlaylistUriWhenTheClientCreatesThroughPs()
      throws Exception {
    var chosen = UUID.randomUUID().toString();

    var created = create(graphQlWithPs(chosen), chosen);

    assertThat(created.at(CREATED + "/userErrors")).isEmpty();
    assertThat(created.at(CREATED + "/playbackSession/id").asString()).isEqualTo(chosen);
    var streamUrl = URI.create("http://localhost:%d%s".formatted(port, streamUrlOf(created)));
    var token = queryParam(streamUrl, "t");
    assertThat(queryParam(streamUrl, "ps")).isEqualTo(chosen);
    var uris = everyPlaylistUriFrom(streamUrl);
    assertThat(uris)
        .hasSizeGreaterThan(2)
        .allSatisfy(uri -> assertThat(uri.getRawQuery()).isEqualTo("ps=" + chosen + "&t=" + token));
  }

  @ParameterizedTest(name = "\"{0}\"")
  @ValueSource(
      strings = {
        "5E474EFA-DF47-407A-9716-B97FB2F04E12",
        "1-2-3-4-5",
        "5e474efadf47407a9716b97fb2f04e12"
      })
  @DisplayName("Should refuse the playback session ID when it is not a canonical lowercase UUID")
  void shouldRefuseThePlaybackSessionIdWhenItIsNotACanonicalLowercaseUuid(String id) {
    var created = create(graphQlWithPs(id), id);

    assertThat(created.at(CREATED + "/playbackSession").isNull()).isTrue();
    assertThat(created.at(CREATED + "/userErrors/0/__typename").asString())
        .isEqualTo("InvalidIdError");
    assertThat(created.at(CREATED + "/userErrors/0/inputPath/0").asString())
        .isEqualTo("playbackSessionId");
    assertThat(runtimeRegistry.findAll()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse the playback session ID and keep the first playback session when another"
          + " playback session already uses the ID")
  void shouldRefuseThePlaybackSessionIdAndKeepTheFirstWhenAnotherPlaybackSessionAlreadyUsesIt() {
    var chosen = UUID.randomUUID().toString();
    var first = create(graphQlWithPs(chosen), chosen);

    var second = create(graphQlWithPs(chosen), chosen);

    assertThat(second.at(CREATED + "/playbackSession").isNull()).isTrue();
    assertThat(second.at(CREATED + "/userErrors/0/__typename").asString())
        .isEqualTo("PlaybackSessionIdInUseError");
    assertThat(second.at(CREATED + "/userErrors/0/inputPath/0").asString())
        .isEqualTo("playbackSessionId");
    assertThat(read(graphQlWithPs(chosen), chosen).at("/data/playbackSession/id").asString())
        .isEqualTo(chosen);
    assertThat(runtimeRegistry.findAll())
        .extracting(session -> session.getStreamSessionId().toString())
        .containsExactly(streamSessionIdOf(first));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse createPlaybackSession with PS_MISMATCH and start nothing when ps does not name"
          + " the new playback session")
  void shouldRefuseCreatePlaybackSessionWithPsMismatchAndStartNothingWhenPsDoesNotNameIt(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();

    var created = create(graphQlWith(differing.apply(Optional.of(chosen))), chosen);

    assertThat(firstErrorCode(created)).as("%s", created).isEqualTo("PS_MISMATCH");
    assertThat(created.has("data")).as("%s", created).isFalse();
    assertThat(playbackSessions.holds(UUID.fromString(chosen))).isFalse();
    assertThat(runtimeRegistry.findAll()).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse a playbackSession query with PS_MISMATCH when ps does not name the playback"
          + " session")
  void shouldRefuseAPlaybackSessionQueryWithPsMismatchWhenPsDoesNotNameThePlaybackSession(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    create(graphQlWithPs(chosen), chosen);

    var read = read(graphQlWith(differing.apply(Optional.of(chosen))), chosen);

    assertThat(firstErrorCode(read)).as("%s", read).isEqualTo("PS_MISMATCH");
    assertThat(read.has("data")).as("%s", read).isFalse();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse destroyPlaybackSession with PS_MISMATCH and keep the playback session when ps"
          + " does not name it")
  void shouldRefuseDestroyPlaybackSessionWithPsMismatchAndKeepThePlaybackSessionWhenPsDoesNotNameIt(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    var created = create(graphQlWithPs(chosen), chosen);

    var destroyed = destroy(graphQlWith(differing.apply(Optional.of(chosen))), chosen);

    assertThat(firstErrorCode(destroyed)).as("%s", destroyed).isEqualTo("PS_MISMATCH");
    assertThat(playbackSessions.holds(UUID.fromString(chosen))).isTrue();
    assertThat(runtimeRegistry.findById(UUID.fromString(streamSessionIdOf(created)))).isPresent();
  }

  @Test
  @DisplayName(
      "Should answer createPlaybackSession, playbackSession and destroyPlaybackSession when ps names"
          + " their playback session")
  void shouldAnswerCreateReadAndDestroyWhenPsNamesTheirPlaybackSession() {
    var chosen = UUID.randomUUID().toString();
    var client = graphQlWithPs(chosen);

    var created = create(client, chosen);
    var read = read(client, chosen);
    var destroyed = destroy(client, chosen);

    assertThat(List.of(created, read, destroyed))
        .extracting(GraphQlResults::firstErrorCode)
        .containsOnly("");
    assertThat(created.at(CREATED + "/playbackSession/id").asString()).isEqualTo(chosen);
    assertThat(read.at("/data/playbackSession/id").asString()).isEqualTo(chosen);
    assertThat(destroyed.at("/data/destroyPlaybackSession/playbackSessionId").asString())
        .isEqualTo(chosen);
    assertThat(runtimeRegistry.findAll()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should answer createPlaybackSession when a variable carries the playback session ID and ps"
          + " names it")
  void shouldAnswerCreatePlaybackSessionWhenAVariableCarriesThePlaybackSessionIdAndPsNamesIt() {
    var chosen = UUID.randomUUID().toString();
    var document =
        """
        mutation Create($playbackSessionId: ID!) {
          createPlaybackSession(
            input: {playbackSessionId: $playbackSessionId, mediaFileId: "%s", capabilities: %s}
          ) {
            playbackSession { id }
          }
        }
        """
            .formatted(mediaFile.getId(), CAPABILITIES);

    var created =
        graphQlWithPs(chosen)
            .execute(
                authTestSupport.profileBearer(identity),
                document,
                Map.of("playbackSessionId", chosen));

    assertThat(firstErrorCode(created)).as("%s", created).isEmpty();
    assertThat(created.at(CREATED + "/playbackSession/id").asString()).isEqualTo(chosen);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse a timeline report with PS_MISMATCH and record nothing when ps does not name"
          + " the playback session of its stream session")
  void shouldRefuseATimelineReportWithPsMismatchWhenPsDoesNotNameItsStreamSessionsPlaybackSession(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    var streamSessionId = UUID.fromString(streamSessionIdOf(create(graphQlWithPs(chosen), chosen)));
    var before = playbackSnapshotOf(streamSessionId);

    var reported =
        report(graphQlWith(differing.apply(Optional.of(chosen))), streamSessionId.toString());

    assertThat(firstErrorCode(reported)).as("%s", reported).isEqualTo("PS_MISMATCH");
    assertThat(playbackSnapshotOf(streamSessionId)).isEqualTo(before);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse a timeline report with PS_MISMATCH and record nothing when it names its stream"
          + " session in uppercase and ps does not name the playback session of that stream session")
  void shouldRefuseATimelineReportWithPsMismatchWhenItNamesItsStreamSessionInUppercaseAndPsDiffers(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    holdStreamSessionOf(chosen);
    var before = playbackSnapshotOf(HELD_STREAM_SESSION_ID);

    var reported =
        report(graphQlWith(differing.apply(Optional.of(chosen))), HELD_STREAM_SESSION_IN_UPPERCASE);

    assertThat(firstErrorCode(reported)).as("%s", reported).isEqualTo("PS_MISMATCH");
    assertThat(playbackSnapshotOf(HELD_STREAM_SESSION_ID)).isEqualTo(before);
  }

  @Test
  @DisplayName(
      "Should record a timeline report when ps names the playback session of its stream session")
  void shouldRecordATimelineReportWhenPsNamesThePlaybackSessionOfItsStreamSession() {
    var chosen = UUID.randomUUID().toString();
    var streamSessionId = UUID.fromString(streamSessionIdOf(create(graphQlWithPs(chosen), chosen)));

    var reported = report(graphQlWithPs(chosen), streamSessionId.toString());

    assertThat(reported.at("/data/reportStreamSessionTimeline").asBoolean())
        .as("%s", reported)
        .isTrue();
    assertThat(playbackSnapshotOf(streamSessionId))
        .extracting(PlaybackSnapshot::positionSeconds, PlaybackSnapshot::state)
        .containsExactly(REPORTED_POSITION_SECONDS, PlaybackState.PAUSED);
  }

  @Test
  @DisplayName(
      "Should record a timeline report when it names its stream session in uppercase and ps names"
          + " the playback session of that stream session")
  void shouldRecordATimelineReportWhenItNamesItsStreamSessionInUppercaseAndPsNamesItsPlayback() {
    var chosen = aPlaybackSessionIdWithLetters();
    holdStreamSessionOf(chosen);

    var reported = report(graphQlWithPs(chosen), HELD_STREAM_SESSION_IN_UPPERCASE);

    assertThat(reported.at("/data/reportStreamSessionTimeline").asBoolean())
        .as("%s", reported)
        .isTrue();
    assertThat(playbackSnapshotOf(HELD_STREAM_SESSION_ID))
        .extracting(PlaybackSnapshot::positionSeconds, PlaybackSnapshot::state)
        .containsExactly(REPORTED_POSITION_SECONDS, PlaybackState.PAUSED);
  }

  @Test
  @DisplayName(
      "Should answer SESSION_NOT_FOUND when a timeline report without ps names a stream session"
          + " that this server instance does not hold")
  void shouldAnswerSessionNotFoundWhenATimelineReportWithoutPsNamesAStreamSessionNotHeldHere() {
    var reported = report(graphQl(), UUID.randomUUID().toString());

    assertThat(firstErrorCode(reported)).as("%s", reported).isEqualTo("SESSION_NOT_FOUND");
  }

  @Test
  @DisplayName(
      "Should mark the item watched when a stopped report whose ps names its playback session"
          + " reaches a server instance that no longer holds the paused stream session")
  void shouldMarkTheItemWatchedWhenAStoppedReportReachesAServerInstanceThatNoLongerHoldsIt() {
    var movieId = movieOf(mediaFile);
    var chosen = UUID.randomUUID().toString();
    var streamSessionId = UUID.fromString(streamSessionIdOf(create(graphQlWithPs(chosen), chosen)));
    var nearTheEnd = ninetyFivePercentOf(streamSessionId);
    var paused =
        report(
            graphQlWithPs(chosen),
            streamSessionId.toString(),
            new Timeline(nearTheEnd, PlaybackState.PAUSED));
    assertThat(firstErrorCode(paused)).as("%s", paused).isEmpty();
    // The reaper closes both sessions here when the idle retention ends. The server instance that
    // a moved session's report reaches holds neither of them either.
    endBySweep(
        streamingService,
        playbackSessions,
        runtimeRegistry.findById(streamSessionId).orElseThrow());
    assertThat(runtimeRegistry.findById(streamSessionId)).isEmpty();

    var stopped =
        report(
            graphQlWithPs(chosen),
            streamSessionId.toString(),
            new Timeline(nearTheEnd, PlaybackState.STOPPED));

    assertThat(stopped.at("/data/reportStreamSessionTimeline").asBoolean())
        .as("%s", stopped)
        .isTrue();
    assertThat(
            watchStatusService.getWatchStatusForMoviesAndEpisodes(
                identity.profile().getId(), List.of(movieId)))
        .containsEntry(movieId, WatchStatus.WATCHED);
  }

  @Test
  @DisplayName(
      "Should answer INVALID_INPUT when a timeline report without ps names a stream session by an"
          + " ID that is not a UUID")
  void
      shouldAnswerInvalidInputWhenATimelineReportWithoutPsNamesAStreamSessionByAnIdThatIsNotAUuid() {
    var reported = report(graphQl(), "not-a-stream-session");

    assertThat(firstErrorCode(reported)).as("%s", reported).isEqualTo("INVALID_INPUT");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"\"not-a-playback-session\"", "5"})
  @DisplayName(
      "Should answer INVALID_INPUT when a playbackSession query without ps names its playback"
          + " session by an ID that is not a UUID")
  void shouldAnswerInvalidInputWhenAPlaybackSessionQueryWithoutPsNamesAnIdThatIsNotAUuid(
      String idLiteral) {
    var read =
        graphQl()
            .execute(
                authTestSupport.profileBearer(identity),
                "query { playbackSession(id: %s) { id } }".formatted(idLiteral));

    assertThat(firstErrorCode(read)).as("%s", read).isEqualTo("INVALID_INPUT");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("playbackOperations")
  @DisplayName("Should refuse each playback query and mutation with PS_MISMATCH when it has no ps")
  void shouldRefuseEachPlaybackQueryAndMutationWithPsMismatchWhenItHasNoPs(String operation) {
    var document =
        operation.formatted(UUID.randomUUID(), UUID.randomUUID(), mediaFile.getId(), CAPABILITIES);

    var answered = graphQl().execute(authTestSupport.profileBearer(identity), document);

    assertThat(answered.has("data")).as("%s", answered).isFalse();
    assertThat(answered.path("errors").size()).as("%s", answered).isEqualTo(1);
    assertThat(answered.at("/errors/0/message").asString())
        .isEqualTo(
            "A playback query or mutation sends the ID of its playback session as the ps query"
                + " parameter.");
    var extensions = answered.at("/errors/0/extensions");
    assertThat(extensions.size()).as("%s", extensions).isEqualTo(3);
    assertThat(extensions.path("code").asString()).isEqualTo("PS_MISMATCH");
    assertThat(extensions.path("errorType").asString()).isEqualTo("BAD_REQUEST");
    assertThat(extensions.path("classification").asString()).isEqualTo("BAD_REQUEST");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("operationsOnAPlaybackSession")
  @DisplayName(
      "Should refuse each operation on a playback session with PS_MISMATCH and keep the playback"
          + " session when the operation and ps both spell its ID in uppercase")
  void shouldRefuseEachOperationOnAPlaybackSessionWithPsMismatchWhenItAndPsSpellItsIdInUppercase(
      String operation) {
    var chosen = aPlaybackSessionIdWithLetters();
    var streamSessionId = streamSessionIdOf(create(graphQlWithPs(chosen), chosen));
    var uppercase = chosen.toUpperCase(Locale.ROOT);
    var document = operation.formatted(uppercase, streamSessionId, mediaFile.getId(), CAPABILITIES);

    var answered =
        graphQlWithPs(uppercase).execute(authTestSupport.profileBearer(identity), document);

    assertThat(firstErrorCode(answered)).as("%s", answered).isEqualTo("PS_MISMATCH");
    assertThat(answered.has("data")).as("%s", answered).isFalse();
    assertThat(playbackSessions.holds(UUID.fromString(chosen))).isTrue();
  }

  // Create refuses an ID in any spelling but the canonical one with InvalidIdError.
  static Stream<Named<String>> operationsOnAPlaybackSession() {
    return playbackOperations()
        .filter(operation -> !operation.getName().equals("createPlaybackSession"));
  }

  // Each document takes a playback session ID, a stream session ID, a media file ID and the
  // capabilities, in that order.
  static Stream<Named<String>> playbackOperations() {
    return Stream.of(
        named("playbackSession", "query { playbackSession(id: \"%1$s\") { id } }"),
        named(
            "createPlaybackSession",
            """
            mutation {
              createPlaybackSession(
                input: {playbackSessionId: "%1$s", mediaFileId: "%3$s", capabilities: %4$s}
              ) { userErrors { __typename } }
            }
            """),
        named(
            "reportPlaybackFormatFailure",
            """
            mutation {
              reportPlaybackFormatFailure(
                input: {playbackSessionId: "%1$s", streamSessionId: "%2$s", reason: DECODE_ERROR}
              ) { userErrors { __typename } }
            }
            """),
        named(
            "switchPlaybackAudioTrack",
            """
            mutation {
              switchPlaybackAudioTrack(input: {
                playbackSessionId: "%1$s", streamSessionId: "%2$s", selection: {position: 1}
                positionSeconds: 0
              }) { userErrors { __typename } }
            }
            """),
        named(
            "switchPlaybackSubtitleTrack",
            """
            mutation {
              switchPlaybackSubtitleTrack(input: {
                playbackSessionId: "%1$s", streamSessionId: "%2$s", subtitleTrackPosition: null
                positionSeconds: 0
              }) { userErrors { __typename } }
            }
            """),
        named(
            "sharePlaybackReport",
            """
            mutation {
              sharePlaybackReport(input: {
                playbackSessionId: "%1$s", streamSessionId: "%2$s", submissionId: "%2$s", player: {}
              }) { userErrors { __typename } }
            }
            """),
        named(
            "destroyPlaybackSession",
            """
            mutation {
              destroyPlaybackSession(input: {playbackSessionId: "%1$s"}) { playbackSessionId }
            }
            """));
  }

  @Test
  @DisplayName(
      "Should answer SESSION_NOT_FOUND and record nothing when a timeline report without ps names"
          + " another Profile's stream session")
  void shouldAnswerSessionNotFoundWhenATimelineReportWithoutPsNamesAnotherProfilesStreamSession() {
    var owner = authTestSupport.createIdentity();
    otherIdentities.add(owner);
    var ownersPlayback = UUID.randomUUID().toString();
    var streamSessionId =
        UUID.fromString(
            streamSessionIdOf(create(graphQlWithPs(ownersPlayback), owner, ownersPlayback)));
    var before = playbackSnapshotOf(streamSessionId);

    var reported = report(graphQl(), streamSessionId.toString());

    assertThat(firstErrorCode(reported)).as("%s", reported).isEqualTo("SESSION_NOT_FOUND");
    assertThat(playbackSnapshotOf(streamSessionId)).isEqualTo(before);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("psOfNoPlayback")
  @DisplayName("Should answer with or without ps when the query names no playback session")
  void shouldAnswerWithOrWithoutPsWhenTheQueryNamesNoPlaybackSession(Optional<String> ps) {
    var answered =
        graphQlWith(ps).execute(authTestSupport.profileBearer(identity), "{ libraries { id } }");

    assertThat(answered.path("errors").isMissingNode()).as("%s", answered).isTrue();
    assertThat(answered.at("/data/libraries").isArray()).as("%s", answered).isTrue();
  }

  static Stream<Named<Optional<String>>> psOfNoPlayback() {
    return Stream.of(
        named("no ps", Optional.empty()),
        named("a ps of no playback session", Optional.of(UUID.randomUUID().toString())));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"movie", "playbackSession"})
  @DisplayName(
      "Should answer the other root fields and fail only the field when a null variable overrides"
          + " the default of its required ID")
  void shouldAnswerTheOtherRootFieldsWhenANullVariableOverridesTheDefaultOfAFieldsRequiredId(
      String field) {
    var document =
        """
        query Read($id: ID = "%s") {
          %s(id: $id) { id }
          libraries { id }
        }
        """
            .formatted(UUID.randomUUID(), field);

    var answered =
        graphQl()
            .execute(
                authTestSupport.profileBearer(identity),
                document,
                Collections.singletonMap("id", null));

    assertThat(answered.at("/data/libraries").isArray()).as("%s", answered).isTrue();
    assertThat(answered.at("/errors/0/path/0").asString()).as("%s", answered).isEqualTo(field);
  }

  @Test
  @DisplayName(
      "Should answer INVALID_INPUT when an audio track switch whose ps names its playback session"
          + " selects a null position")
  void shouldAnswerInvalidInputWhenAnAudioTrackSwitchWhosePsNamesItsPlaybackSessionSelectsNull() {
    var playbackSessionId = UUID.randomUUID().toString();
    var document =
        """
        mutation {
          switchPlaybackAudioTrack(input: {
            playbackSessionId: "%s", streamSessionId: "%s", selection: {position: null}
            positionSeconds: 0
          }) { userErrors { __typename } }
        }
        """
            .formatted(playbackSessionId, UUID.randomUUID());

    var answered =
        graphQlWithPs(playbackSessionId).execute(authTestSupport.profileBearer(identity), document);

    assertThat(firstErrorCode(answered)).as("%s", answered).isEqualTo("INVALID_INPUT");
    assertThat(answered.at("/errors/0/path/0").asString())
        .as("%s", answered)
        .isEqualTo("switchPlaybackAudioTrack");
  }

  @Test
  @DisplayName(
      "Should refuse a mutation with PS_MISMATCH and run none of its fields when an aliased field in"
          + " a fragment names another playback session")
  void shouldRefuseAMutationWithPsMismatchWhenAnAliasedFieldInAFragmentNamesAnotherPlayback() {
    var chosen = UUID.randomUUID().toString();
    create(graphQlWithPs(chosen), chosen);
    var document =
        """
        mutation {
          first: destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
          ...Another
        }
        fragment Another on Mutation {
          second: destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
        }
        """
            .formatted(chosen, UUID.randomUUID());

    var answered = graphQlWithPs(chosen).execute(authTestSupport.profileBearer(identity), document);

    assertThat(firstErrorCode(answered)).as("%s", answered).isEqualTo("PS_MISMATCH");
    assertThat(playbackSessions.holds(UUID.fromString(chosen))).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("directivesLeavingOutTheField")
  @DisplayName(
      "Should answer a query without ps when a directive leaves out its playbackSession field")
  void shouldAnswerAQueryWithoutPsWhenADirectiveLeavesOutItsPlaybackSessionField(
      String directive, boolean flag) {
    var answered =
        graphQl()
            .execute(
                authTestSupport.profileBearer(identity),
                queryWithAPlaybackSessionField(directive),
                Map.of("flag", flag));

    assertThat(answered.path("errors").isMissingNode()).as("%s", answered).isTrue();
    assertThat(answered.at("/data/libraries").isArray()).as("%s", answered).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("directivesKeepingTheField")
  @DisplayName(
      "Should refuse a query with PS_MISMATCH when a directive keeps its playbackSession field and"
          + " the query has no ps")
  void shouldRefuseAQueryWithPsMismatchWhenADirectiveKeepsItsPlaybackSessionFieldAndItHasNoPs(
      String directive, boolean flag) {
    var answered =
        graphQl()
            .execute(
                authTestSupport.profileBearer(identity),
                queryWithAPlaybackSessionField(directive),
                Map.of("flag", flag));

    assertThat(firstErrorCode(answered)).as("%s", answered).isEqualTo("PS_MISMATCH");
    assertThat(answered.has("data")).as("%s", answered).isFalse();
  }

  static Stream<Arguments> directivesLeavingOutTheField() {
    return Stream.of(
        arguments(named("@include(if: false)", "@include(if: $flag)"), false),
        arguments(named("@skip(if: true)", "@skip(if: $flag)"), true));
  }

  static Stream<Arguments> directivesKeepingTheField() {
    return Stream.of(
        arguments(named("@include(if: true)", "@include(if: $flag)"), true),
        arguments(named("@skip(if: false)", "@skip(if: $flag)"), false));
  }

  private static String queryWithAPlaybackSessionField(String directive) {
    return """
    query Read($flag: Boolean!) {
      libraries { id }
      playbackSession(id: "%s") %s { id }
    }
    """
        .formatted(UUID.randomUUID(), directive);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse destroyPlaybackSession with PS_MISMATCH and keep the playback session when a"
          + " variable carries its whole input and ps does not name the playback session")
  void shouldRefuseDestroyPlaybackSessionWithPsMismatchWhenAVariableCarriesItsInputAndPsDiffers(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    create(graphQlWithPs(chosen), chosen);
    var document =
        """
        mutation Destroy($input: DestroyPlaybackSessionInput!) {
          destroyPlaybackSession(input: $input) { playbackSessionId }
        }
        """;

    var destroyed =
        graphQlWith(differing.apply(Optional.of(chosen)))
            .execute(
                authTestSupport.profileBearer(identity),
                document,
                Map.of("input", Map.of("playbackSessionId", chosen)));

    assertThat(firstErrorCode(destroyed)).as("%s", destroyed).isEqualTo("PS_MISMATCH");
    assertThat(playbackSessions.holds(UUID.fromString(chosen))).isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("differingPs")
  @DisplayName(
      "Should refuse the signed decisions of a stream URL when its ps differs from the signed"
          + " playback session ID")
  void shouldRefuseTheSignedDecisionsWhenTheStreamUrlsPsDiffersFromTheSignedPlaybackSessionId(
      UnaryOperator<Optional<String>> differing) {
    var chosen = aPlaybackSessionIdWithLetters();
    var streamUrl = URI.create(streamUrlOf(create(graphQlWithPs(chosen), chosen)));
    var path = streamUrl.getPath().split("/");
    var playbackIdentity =
        AuthenticatedIdentity.fromJwt(jwtDecoder.decode(queryParam(streamUrl, "t")));
    var issued = new StreamRequestUrl(UUID.fromString(path[3]), path[4], Optional.of(chosen));

    var asIssued = signedDecisionsService.verify(issued, playbackIdentity);
    var withDifferingPs =
        signedDecisionsService.verify(
            new StreamRequestUrl(
                issued.streamSessionId(),
                issued.signedDecisions(),
                differing.apply(issued.playbackSessionId())),
            playbackIdentity);

    assertThat(asIssued).isInstanceOf(SignedDecisionsVerification.Verified.class);
    assertThat(withDifferingPs).isInstanceOf(SignedDecisionsVerification.Rejected.class);
  }

  // A random UUID can hold only digits, which uppercase leaves unchanged.
  private static String aPlaybackSessionIdWithLetters() {
    return "abcdef00" + UUID.randomUUID().toString().substring(8);
  }

  static Stream<Named<UnaryOperator<Optional<String>>>> differingPs() {
    return Stream.of(
        named("another playback session", _ -> Optional.of(UUID.randomUUID().toString())),
        named("the same ID in uppercase", ps -> ps.map(String::toUpperCase)),
        named("no ps", _ -> Optional.empty()));
  }

  // Every URI in the multivariant playlist, and in each playlist that it names.
  private List<URI> everyPlaylistUriFrom(URI streamUrl) throws Exception {
    var multivariant = urisIn(streamUrl);
    var uris = new ArrayList<>(multivariant);
    for (var uri : multivariant) {
      if (uri.getPath().endsWith(".m3u8")) {
        uris.addAll(urisIn(uri));
      }
    }

    return uris;
  }

  private List<URI> urisIn(URI playlistUrl) throws Exception {
    var response =
        http.send(HttpRequest.newBuilder(playlistUrl).GET().build(), BodyHandlers.ofString());
    assertThat(response.statusCode()).as("GET %s", playlistUrl.getPath()).isEqualTo(200);
    var lines = response.body().lines().filter(line -> !line.isBlank()).toList();
    var plain = lines.stream().filter(line -> !line.startsWith("#"));
    var attributes =
        lines.stream()
            .flatMap(line -> URI_ATTRIBUTE.matcher(line).results().map(match -> match.group(1)));
    return Stream.concat(plain, attributes).map(playlistUrl::resolve).toList();
  }

  private JsonNode create(GraphQlHttpTestClient client, String playbackSessionId) {
    return create(client, identity, playbackSessionId);
  }

  private JsonNode create(
      GraphQlHttpTestClient client, AuthTestSupport.TestIdentity viewer, String playbackSessionId) {
    return client.execute(
        authTestSupport.profileBearer(viewer),
        """
        mutation {
          createPlaybackSession(
            input: {playbackSessionId: "%s", mediaFileId: "%s", capabilities: %s}
          ) {
            playbackSession {
              id
              currentFormatAttempt {
                ... on ReadyPlaybackFormatAttempt { streamSession { id streamUrl } }
              }
            }
            userErrors { __typename ... on InputMutationError { inputPath } }
          }
        }
        """
            .formatted(playbackSessionId, mediaFile.getId(), CAPABILITIES));
  }

  private JsonNode read(GraphQlHttpTestClient client, String playbackSessionId) {
    return client.execute(
        authTestSupport.profileBearer(identity),
        """
        query {
          playbackSession(id: "%s") {
            id formatAttemptCount
            currentFormatAttempt { ... on ReadyPlaybackFormatAttempt { streamSession { id } } }
          }
        }
        """
            .formatted(playbackSessionId));
  }

  private JsonNode destroy(GraphQlHttpTestClient client, String playbackSessionId) {
    return client.execute(
        authTestSupport.profileBearer(identity),
        """
        mutation {
          destroyPlaybackSession(input: {playbackSessionId: "%s"}) { playbackSessionId }
        }
        """
            .formatted(playbackSessionId));
  }

  private JsonNode report(GraphQlHttpTestClient client, String streamSessionId) {
    return report(
        client, streamSessionId, new Timeline(REPORTED_POSITION_SECONDS, PlaybackState.PAUSED));
  }

  private JsonNode report(GraphQlHttpTestClient client, String streamSessionId, Timeline timeline) {
    return client.execute(
        authTestSupport.profileBearer(identity),
        """
        mutation {
          reportStreamSessionTimeline(sessionId: "%s", positionSeconds: %d, state: %s)
        }
        """
            .formatted(streamSessionId, timeline.positionSeconds(), timeline.state()));
  }

  private record Timeline(int positionSeconds, PlaybackState state) {}

  private int ninetyFivePercentOf(UUID streamSessionId) {
    var mediaEnd = runtimeRegistry.findById(streamSessionId).orElseThrow().getMediaEnd();
    return (int) (mediaEnd.toSeconds() * 95 / 100);
  }

  // A completion names an item, so the source becomes a movie's file.
  private UUID movieOf(MediaFile source) {
    var library = libraryRepository.findById(source.getLibraryId()).orElseThrow();
    var movie =
        movieRepository.saveAndFlush(Movie.builder().title("Movie").library(library).build());
    var file = mediaFileRepository.findById(source.getId()).orElseThrow();
    file.setMediaId(movie.getId());
    mediaFileRepository.saveAndFlush(file);
    return movie.getId();
  }

  // The caller's stream session of the playback session, held here under a fixed ID.
  private void holdStreamSessionOf(String playbackSessionId) {
    runtimeRegistry.register(
        StreamSessionFixture.defaultSessionBuilder()
            .registration(reg(HELD_STREAM_SESSION_ID))
            .playbackSessionId(UUID.fromString(playbackSessionId))
            .mediaFileId(mediaFile.getId())
            .authority(StreamSessionFixture.playbackAuthorityFor(identity.profile().getId()))
            .build());
  }

  private PlaybackSnapshot playbackSnapshotOf(UUID streamSessionId) {
    return runtimeRegistry.findById(streamSessionId).orElseThrow().getPlaybackSnapshot();
  }

  private static String streamUrlOf(JsonNode created) {
    return created
        .at(CREATED + "/playbackSession/currentFormatAttempt/streamSession/streamUrl")
        .asString();
  }

  private static String streamSessionIdOf(JsonNode created) {
    return created
        .at(CREATED + "/playbackSession/currentFormatAttempt/streamSession/id")
        .asString();
  }

  private static String queryParam(URI url, String name) {
    return UriComponentsBuilder.fromUri(url).build().getQueryParams().getFirst(name);
  }

  private GraphQlHttpTestClient graphQl() {
    return client("http://localhost:%d/graphql".formatted(port));
  }

  private GraphQlHttpTestClient graphQlWithPs(String ps) {
    return client("http://localhost:%d/graphql?ps=%s".formatted(port, ps));
  }

  private GraphQlHttpTestClient graphQlWith(Optional<String> ps) {
    return ps.map(this::graphQlWithPs).orElseGet(this::graphQl);
  }

  private GraphQlHttpTestClient client(String endpoint) {
    var client = new GraphQlHttpTestClient(URI.create(endpoint));
    clients.add(client);
    return client;
  }

  // An H.264 and stereo AAC file in Matroska.
  private MediaFile probedSource() throws Exception {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var path = Files.write(directory.resolve("movie.mkv"), new byte[1_000]);
    var source =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .filepathUri(FilepathCodec.encode(path))
                .filename("movie.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000L)
                .libraryId(library.getId())
                .build());
    var probe =
        StreamSessionFixture.defaultProbeBuilder()
            .containerFormat(Optional.of("matroska,webm"))
            .audioChannels(OptionalInt.of(2))
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .videoProperties(
                            Optional.of(
                                VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                        .build()))
            .build();
    assertThat(
            probeResults.publish(
                ProbePublication.builder()
                    .mediaFileId(source.getId())
                    .snapshot(
                        new SourceFileSnapshot(
                            Files.size(path), Files.getLastModifiedTime(path).toInstant()))
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(ProbeFixture.completeProbe(probe))
                    .build()))
        .isTrue();
    return source;
  }
}
