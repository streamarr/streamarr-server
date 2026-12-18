package com.streamarr.server.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamSessionFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.TranscodeExecutor;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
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
 * from createPlaybackSession, every stream URL carries it as {@code ps}, and GraphQL ignores ps.
 */
@Tag("IntegrationTest")
@DisplayName("Playback Session ID Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class PlaybackSessionIdIT extends AbstractIntegrationTest {

  private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]+)\"");
  private static final String CREATED = "/data/createPlaybackSession";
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
      }""";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MediaFileContainerInfoRepository probeResults;
  @Autowired private RuntimeStreamSessionRegistry runtimeRegistry;
  @Autowired private StreamingService streamingService;
  @Autowired private SignedDecisionsService signedDecisionsService;
  @Autowired private JwtDecoder jwtDecoder;

  @TestBean TranscodeExecutor transcodeExecutor;

  @TempDir private Path directory;

  private final HttpClient http = HttpClient.newHttpClient();
  private final List<GraphQlHttpTestClient> clients = new ArrayList<>();
  private AuthTestSupport.TestIdentity identity;
  private MediaFile mediaFile;

  static TranscodeExecutor transcodeExecutor() {
    return new FakeTranscodeExecutor();
  }

  @BeforeEach
  void setUp() throws Exception {
    identity = authTestSupport.createIdentity();
    mediaFile = probedSource();
  }

  // Destroying a stream session stops its producers before it deletes its stored segments.
  @AfterEach
  void tearDown() {
    runtimeRegistry
        .findAll()
        .forEach(session -> streamingService.destroySession(session.getSessionId()));
    clients.forEach(GraphQlHttpTestClient::close);
    http.close();
    authTestSupport.deleteIdentity(identity);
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
    var created = create(graphQl(), id);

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
    assertThat(read(graphQl(), chosen).at("/data/playbackSession/id").asString()).isEqualTo(chosen);
    assertThat(runtimeRegistry.findAll())
        .extracting(session -> session.getSessionId().toString())
        .containsExactly(streamSessionIdOf(first));
  }

  @Test
  @DisplayName(
      "Should answer a query and a mutation through /graphql?ps= as through /graphql when ps names"
          + " the playback session or another one")
  void
      shouldAnswerAQueryAndAMutationThroughGraphQlWithPsAsThroughGraphQlWhenPsNamesThePlaybackSessionOrAnother() {
    var withoutPs = UUID.randomUUID().toString();
    var withPs = UUID.randomUUID().toString();
    var another = UUID.randomUUID().toString();

    var createdWithoutPs = create(graphQl(), withoutPs);
    var createdWithPs = create(graphQlWithPs(withPs), withPs);
    var reads =
        Stream.of(graphQl(), graphQlWithPs(withPs), graphQlWithPs(another))
            .map(client -> read(client, withPs))
            .toList();
    var destroyedWithPs = destroy(graphQlWithPs(another), withPs);
    var withPsAfterItsDestroy = read(graphQl(), withPs);
    var withoutPsAfterTheOtherDestroy = read(graphQl(), withoutPs);
    var streamSessionsAfterTheFirstDestroy =
        runtimeRegistry.findAll().stream()
            .map(session -> session.getSessionId().toString())
            .toList();
    var destroyedWithoutPs = destroy(graphQl(), withoutPs);

    assertThat(List.of(createdWithoutPs, createdWithPs))
        .hasSize(2)
        .allSatisfy(
            created -> {
              assertThat(created.path("errors").isMissingNode()).as("%s", created).isTrue();
              assertThat(created.at(CREATED + "/userErrors")).isEmpty();
            });
    assertThat(reads).hasSize(3).allSatisfy(read -> assertThat(read).isEqualTo(reads.getFirst()));
    assertThat(reads.getFirst().at("/data/playbackSession/id").asString()).isEqualTo(withPs);
    assertThat(List.of(destroyedWithPs, destroyedWithoutPs))
        .extracting(destroyed -> destroyed.at("/data/destroyPlaybackSession/playbackSessionId"))
        .extracting(JsonNode::asString)
        .containsExactly(withPs, withoutPs);
    assertThat(withPsAfterItsDestroy.at("/data/playbackSession").isNull()).isTrue();
    assertThat(withoutPsAfterTheOtherDestroy.at("/data/playbackSession/id").asString())
        .isEqualTo(withoutPs);
    assertThat(streamSessionsAfterTheFirstDestroy)
        .containsExactly(streamSessionIdOf(createdWithoutPs));
    assertThat(runtimeRegistry.findAll()).isEmpty();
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
    return client.execute(
        authTestSupport.profileBearer(identity),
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
