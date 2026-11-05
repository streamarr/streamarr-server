package com.streamarr.server.compose;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.fixtures.Fmp4Fixture;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Calls the server in the Compose project the way the web client does, over its published port. */
final class StreamarrClient implements AutoCloseable {

  static final URI SERVER = URI.create(System.getenv("STREAMARR_BASE_URL"));

  private static final ObjectMapper JSON = new ObjectMapper();
  // A player gives up on a request after this long and requests the segment again.
  private static final Duration REQUEST_BOUND = Duration.ofSeconds(20);
  private static final Duration SCAN_BOUND = Duration.ofMinutes(2);

  enum Delivery {
    HLS,
    DIRECT_PLAY
  }

  private static Map<String, Object> capabilities(Delivery delivery) {
    var video = new HashMap<String, Object>();
    video.put("codecFamily", "H264");
    var profile = delivery == Delivery.DIRECT_PLAY ? "H264_CONSTRAINED_BASELINE" : "H264_HIGH";
    video.put("codecProfiles", List.of(Map.of("profile", profile, "maxLevel", 51)));
    video.put("maxBitDepth", 8);
    video.put("maxWidth", 1920);
    video.put("maxHeight", 1080);
    video.put("maxFrameRate", 60);
    video.put("compatibleBases", List.of("SDR"));
    video.put("dolbyVisionProfiles", List.of());
    video.put("hdr10Plus", false);
    video.put("hls", true);
    var audio = new HashMap<String, Object>();
    audio.put("codec", "AAC");
    audio.put("maxChannels", 2);
    audio.put("hls", true);
    if (delivery == Delivery.DIRECT_PLAY) {
      video.put("directPlayContainers", List.of("MP4"));
      video.put("directPlaySampleEntries", List.of("AVC1"));
      audio.put("directPlayContainers", List.of("MP4"));
    }

    return Map.of(
        "video", List.of(video), "audio", List.of(audio), "selectsAudioTrackInDirectPlay", false);
  }

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private String profileBearer;

  record Playback(String id, String streamUrl) {

    // The stream URL holds a playback token, which stays out of failure messages.
    @Override
    public String toString() {
      return "Playback[id=" + id + "]";
    }
  }

  /** Whether the server answers and holds a worker session, so it can play. */
  boolean canPlay() {
    try {
      var health = send(HttpRequest.newBuilder(SERVER.resolve("/actuator/health/transcoding")));
      return health.statusCode() == 200;
    } catch (IOException _) {
      return false;
    }
  }

  /** Completes the server's first-run setup and selects the new ServerAdmin's Profile. */
  void setUpServerAdmin() {
    var account =
        postJson(
            "/api/auth/setup",
            Optional.empty(),
            Map.of(
                "email", "nightly@example.com",
                "displayName", "Nightly",
                "password", "nightly-compose-password",
                "householdName", "Nightly",
                "profileName", "Nightly",
                "cookieMode", false));
    var accountBearer = account.path("accessToken").asString();
    var profileId =
        graphql(
                accountBearer,
                "query { me { selectableProfiles(first: 1) { edges { node { id } } } } }",
                Map.of())
            .at("/me/selectableProfiles/edges/0/node/id")
            .asString();
    profileBearer =
        postJson(
                "/api/auth/select-profile",
                Optional.of(accountBearer),
                Map.of("profileId", profileId))
            .path("accessToken")
            .asString();
  }

  String profileBearer() {
    return profileBearer;
  }

  String addMovieLibrary(String name, String filepath) {
    var added =
        graphql(
                """
                mutation ($input: AddLibraryInput!) {
                  addLibrary(input: $input) { library { id } userErrors { __typename } }
                }
                """,
                Map.of(
                    "input",
                    Map.of(
                        "name", name,
                        "filepath", filepath,
                        "type", "MOVIE",
                        "backend", "LOCAL",
                        "externalAgentStrategy", "TMDB")))
            .path("addLibrary");
    assertThat(added.path("userErrors").values()).as("errors adding library %s", name).isEmpty();
    return added.at("/library/id").asString();
  }

  /** Starts a scan of the library, and returns the type names of the errors that refused it. */
  List<String> startLibraryScan(String libraryId) {
    return errorTypes(
        graphql(
                """
                mutation ($input: StartLibraryScanInput!) {
                  startLibraryScan(input: $input) { userErrors { __typename } }
                }
                """,
                Map.of("input", Map.of("libraryId", libraryId)))
            .path("startLibraryScan"));
  }

  /** A library's scan status and the start of its latest scan, which only a ServerAdmin sees. */
  record LibraryScan(String status, String startedOn) {

    /** Whether this scan finished, and started after the earlier scan started. */
    boolean finishedAfter(LibraryScan earlier) {
      return status.equals("HEALTHY")
          && Instant.parse(startedOn).isAfter(Instant.parse(earlier.startedOn));
    }
  }

  LibraryScan libraryScan(String libraryId) {
    var administration =
        graphql(
                """
                query ($id: ID!) {
                  library(id: $id) { administration { status scanStartedOn } }
                }
                """,
                Map.of("id", libraryId))
            .at("/library/administration");
    return new LibraryScan(
        administration.path("status").asString(), administration.path("scanStartedOn").asString());
  }

  List<String> movieTitles(String libraryId) {
    return graphql(
            """
            query ($id: ID!) {
              library(id: $id) { items(first: 10) { edges { node { ... on Movie { title } } } } }
            }
            """,
            Map.of("id", libraryId))
        .at("/library/items/edges")
        .valueStream()
        .map(edge -> edge.at("/node/title").asString())
        .toList();
  }

  /** The media file of the first movie that a scan of the library adds. */
  String awaitMediaFile(String libraryId) {
    return await()
        .atMost(SCAN_BOUND)
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> firstMediaFile(libraryId), Optional::isPresent)
        .orElseThrow();
  }

  /** The media file of the movie with the title, polled often to find it early in a scan. */
  String awaitMediaFile(String libraryId, String title) {
    return await()
        .atMost(SCAN_BOUND)
        .pollInterval(Duration.ofMillis(200))
        .until(() -> mediaFile(libraryId, title), Optional::isPresent)
        .orElseThrow();
  }

  private Optional<String> mediaFile(String libraryId, String title) {
    return graphql(
            """
            query ($id: ID!) {
              library(id: $id) {
                items(first: 10) { edges { node { ... on Movie { title files { id } } } } }
              }
            }
            """,
            Map.of("id", libraryId))
        .at("/library/items/edges")
        .valueStream()
        .map(edge -> edge.path("node"))
        .filter(movie -> movie.path("title").asString().equals(title))
        .map(movie -> movie.at("/files/0/id").asString())
        .filter(id -> !id.isEmpty())
        .findFirst();
  }

  private Optional<String> firstMediaFile(String libraryId) {
    var file =
        graphql(
                """
                query ($id: ID!) {
                  library(id: $id) {
                    items(first: 1) { edges { node { ... on Movie { files { id } } } } }
                  }
                }
                """,
                Map.of("id", libraryId))
            .at("/library/items/edges/0/node/files/0/id");
    return Optional.of(file.asString()).filter(id -> !id.isEmpty());
  }

  Playback startPlayback(String mediaFileId, Delivery delivery) {
    var playbackSessionId = UUID.randomUUID().toString();
    var session = createPlaybackSession(playbackSessionId, mediaFileId, delivery);
    assertThat(session.path("userErrors").values()).as("errors starting playback").isEmpty();
    var stream = session.at("/playbackSession/currentFormatAttempt/streamSession");
    if (delivery == Delivery.DIRECT_PLAY) {
      assertThat(stream.path("__typename").asString())
          .as("direct play refused for %s", session.at("/playbackSession/decisions/0/reasons"))
          .isEqualTo("DirectPlayStreamSession");
    }

    var streamUrl = stream.path("streamUrl");
    assertThat(streamUrl.asString()).as("stream URL of the playback session").isNotEmpty();
    return new Playback(playbackSessionId, streamUrl.asString());
  }

  /** The type names of the errors that refuse playback of the file, when the server refuses it. */
  List<String> refusedPlayback(String mediaFileId) {
    return errorTypes(
        createPlaybackSession(UUID.randomUUID().toString(), mediaFileId, Delivery.HLS));
  }

  private JsonNode createPlaybackSession(
      String playbackSessionId, String mediaFileId, Delivery delivery) {
    return playbackGraphql(
            playbackSessionId,
            """
            mutation (
              $playbackSessionId: ID!
              $mediaFileId: ID!
              $capabilities: ClientCapabilityDeclarationInput!
              $quality: VideoQuality!
            ) {
              createPlaybackSession(
                input: {
                  playbackSessionId: $playbackSessionId
                  mediaFileId: $mediaFileId, networkRoute: INTERNET
                  capabilities: $capabilities
                  options: { quality: $quality }
                }
              ) {
                playbackSession {
                  decisions { reasons }
                  currentFormatAttempt {
                    ... on ReadyPlaybackFormatAttempt { streamSession { __typename streamUrl } }
                  }
                }
                userErrors { __typename }
              }
            }
            """,
            Map.of(
                "playbackSessionId",
                playbackSessionId,
                "mediaFileId",
                mediaFileId,
                "quality",
                delivery == Delivery.DIRECT_PLAY ? "ORIGINAL" : "AUTO",
                "capabilities",
                capabilities(delivery)))
        .path("createPlaybackSession");
  }

  private static List<String> errorTypes(JsonNode payload) {
    return payload
        .path("userErrors")
        .valueStream()
        .map(error -> error.path("__typename").asString())
        .toList();
  }

  void destroyPlayback(String playbackSessionId) {
    playbackGraphql(
        playbackSessionId,
        """
        mutation ($input: DestroyPlaybackSessionInput!) {
          destroyPlaybackSession(input: $input) { userErrors { __typename } }
        }
        """,
        Map.of("input", Map.of("playbackSessionId", playbackSessionId)));
  }

  /** The body of a request that the server must answer with HTTP 200. */
  String text(URI uri) {
    return new String(content(uri), StandardCharsets.UTF_8);
  }

  HttpResponse<byte[]> range(String streamUrl, String range) throws IOException {
    return send(HttpRequest.newBuilder(SERVER.resolve(streamUrl)).header("Range", range));
  }

  byte[] content(URI uri) {
    try {
      var response = send(HttpRequest.newBuilder(uri));
      assertThat(response.statusCode()).as("HTTP status of the stream request").isEqualTo(200);
      return response.body();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * What a player gets when it requests a segment once. A 200 counts as delivered only when its
   * body opens with the box.
   */
  StreamResponse request(URI uri, String firstBox) {
    try {
      var response = send(HttpRequest.newBuilder(uri));
      var body = response.body();
      if (response.statusCode() == 200 && opensWith(body, firstBox)) {
        return new StreamResponse.Delivered(body.length);
      }

      return new StreamResponse.Answered(response.statusCode(), body.length);
    } catch (IOException e) {
      var answerTimedOut =
          e instanceof HttpTimeoutException && !(e instanceof HttpConnectTimeoutException);
      return answerTimedOut
          ? new StreamResponse.TimedOut(REQUEST_BOUND)
          : new StreamResponse.ConnectionFailed(e.toString());
    }
  }

  private static boolean opensWith(byte[] media, String box) {
    return media.length >= 8 && Fmp4Fixture.firstBoxType(media).equals(box);
  }

  private JsonNode graphql(String document, Map<String, Object> variables) {
    return graphql(profileBearer, document, variables);
  }

  private JsonNode graphql(String bearer, String document, Map<String, Object> variables) {
    return data(postJson("/graphql", Optional.of(bearer), query(document, variables)));
  }

  // A playback GraphQL request carries the ID of its playback session as ps.
  private JsonNode playbackGraphql(
      String playbackSessionId, String document, Map<String, Object> variables) {
    return data(
        postJson(
            "/graphql?ps=" + playbackSessionId,
            Optional.of(profileBearer),
            query(document, variables)));
  }

  private static Map<String, Object> query(String document, Map<String, Object> variables) {
    return Map.of("query", document, "variables", variables);
  }

  private static JsonNode data(JsonNode response) {
    assertThat(response.path("errors").valueStream().map(StreamarrClient::errorCode))
        .as("GraphQL error codes")
        .isEmpty();
    return response.path("data");
  }

  // Validation errors have a classification and no code.
  private static String errorCode(JsonNode error) {
    var code = error.at("/extensions/code").asString();
    return code.isEmpty() ? error.at("/extensions/classification").asString() : code;
  }

  private JsonNode postJson(String path, Optional<String> bearer, Map<String, Object> body) {
    var request =
        HttpRequest.newBuilder(SERVER.resolve(path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    bearer.ifPresent(token -> request.header("Authorization", "Bearer " + token));
    try {
      var response = send(request);
      var text = new String(response.body(), StandardCharsets.UTF_8);
      assertThat(response.statusCode()).as("HTTP status of %s", path).isBetween(200, 201);
      return JSON.readTree(text);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private HttpResponse<byte[]> send(HttpRequest.Builder request) throws IOException {
    try {
      return http.send(
          request.timeout(REQUEST_BOUND).build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for the server", e);
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
