package com.streamarr.server.controllers;

import static java.net.http.HttpResponse.BodyHandlers.ofByteArray;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.domain.streaming.VideoQuality;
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
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsService;
import com.streamarr.server.services.streaming.signed.SignedDecisionsVerification;
import com.streamarr.server.support.AuthTestSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * Direct play end to end over HTTP (streamarr/streamarr-server#59): the GraphQL mutation chooses
 * direct play in Original for a file that the declaration covers, and the URL it answers serves the
 * file's bytes.
 */
@Tag("IntegrationTest")
@DisplayName("Direct Play Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class DirectPlayIT extends AbstractIntegrationTest {

  private static final int SOURCE_LENGTH = 1000;
  private static final byte[] SEGMENT_BYTES = {1, 2, 3, 4};
  private static final FakeTranscodeExecutor FAKE_EXECUTOR = new FakeTranscodeExecutor();

  // H.264 and AAC capability entries that apply to HLS and list Matroska, MP4 and MOV for direct
  // play, with the avc1 sample entry for MP4 and MOV.
  private static final String CAPABILITIES =
      """
      {
        video: [{
          codecFamily: H264
          codecProfiles: [{profile: H264_HIGH, maxLevel: 52}]
          maxBitDepth: 8, maxWidth: 3840, maxHeight: 2160, maxFrameRate: 60
          compatibleBases: [SDR], dolbyVisionProfiles: [], hdr10Plus: false
          hls: true, directPlayContainers: [MATROSKA, MP4, MOV], directPlaySampleEntries: [AVC1]
        }]
        audio: [{codec: AAC, maxChannels: 2, hls: true, directPlayContainers: [MATROSKA, MP4, MOV]}]
        selectsAudioTrackInDirectPlay: false
      }\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MediaFileContainerInfoRepository probeResults;
  @Autowired private RuntimeStreamSessionRegistry runtimeRegistry;
  @Autowired private StreamingService streamingService;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private SignedDecisionsService signedDecisionsService;
  @Autowired private JwtDecoder jwtDecoder;
  @Autowired private SegmentStore segmentStore;

  @TestBean JobAttemptControl jobAttemptControl;

  @TempDir private Path directory;

  private final HttpClient client = HttpClient.newHttpClient();
  private AuthTestSupport.TestIdentity identity;
  private byte[] sourceBytes;
  private MediaFile mediaFile;

  static JobAttemptControl jobAttemptControl() {
    return FAKE_EXECUTOR;
  }

  @BeforeEach
  void setUp() throws Exception {
    identity = authTestSupport.createIdentity();
    sourceBytes = new byte[SOURCE_LENGTH];
    for (var index = 0; index < SOURCE_LENGTH; index++) {
      sourceBytes[index] = (byte) (index % 251);
    }

    mediaFile = probedSource("movie.mkv", h264ProbeBuilder().build());
  }

  // Ending a stream session stops its producers before it deletes its stored segments.
  @AfterEach
  void tearDown() {
    runtimeRegistry
        .findAll()
        .forEach(session -> streamingService.endStreamSession(session.getRegistration()));
    authTestSupport.deleteIdentity(identity);
    client.close();
  }

  @Test
  @DisplayName(
      "Should serve the requested bytes from a direct-play URL when Original covers the file")
  void shouldServeTheRequestedBytesFromADirectPlayUrlWhenOriginalCoversTheFile() throws Exception {
    var jobsBefore = FAKE_EXECUTOR.getStartedRequests().size();

    var streamSession = createPlaybackSession(mediaFile, VideoQuality.ORIGINAL);

    assertThat(streamSession.read("$.__typename", String.class))
        .isEqualTo("DirectPlayStreamSession");
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:%d%s"
                            .formatted(port, streamSession.read("$.streamUrl", String.class))))
                .header("Range", "bytes=0-99")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertThat(response.statusCode()).isEqualTo(206);
    assertThat(response.headers().firstValue("Content-Type")).hasValue("video/x-matroska");
    assertThat(response.body()).isEqualTo(Arrays.copyOfRange(sourceBytes, 0, 100));
    assertThat(FAKE_EXECUTOR.getStartedRequests()).hasSize(jobsBefore);
  }

  // The major brand tells MP4 from MOV, and the response's media type follows the source
  // container, never the file name (ADR 0045).
  @ParameterizedTest(name = "major brand \"{0}\"")
  @CsvSource(
      delimiter = '|',
      value = {"isom | video/mp4", "'qt  ' | video/quicktime"})
  @DisplayName(
      "Should serve an MP4 or MOV file as its brand's container when Original covers the file")
  void shouldServeAnMp4OrMovFileAsItsBrandsContainerWhenOriginalCoversTheFile(
      String majorBrand, String mediaType) throws Exception {
    var isoProbe =
        h264ProbeBuilder()
            .containerFormat(Optional.of("mov,mp4,m4a,3gp,3g2,mj2"))
            .majorBrand(Optional.of(majorBrand))
            .videoPlaybackFacts(
                Optional.of(h264FactsBuilder().sampleEntry(Optional.of("avc1")).build()))
            .build();
    var isoFile = probedSource("movie.bin", isoProbe);

    var streamSession = createPlaybackSession(isoFile, VideoQuality.ORIGINAL);

    assertThat(streamSession.read("$.__typename", String.class))
        .isEqualTo("DirectPlayStreamSession");
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:%d%s"
                            .formatted(port, streamSession.read("$.streamUrl", String.class))))
                .header("Range", "bytes=0-99")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertThat(response.statusCode()).isEqualTo(206);
    assertThat(response.headers().firstValue("Content-Type")).hasValue(mediaType);
    assertThat(response.body()).isEqualTo(Arrays.copyOfRange(sourceBytes, 0, 100));
  }

  @Test
  @DisplayName("Should play over HLS when Auto plays the same covered file")
  void shouldPlayOverHlsWhenAutoPlaysTheSameCoveredFile() throws Exception {
    var streamSession = createPlaybackSession(mediaFile, VideoQuality.AUTO);

    assertThat(streamSession.read("$.__typename", String.class)).isEqualTo("HlsStreamSession");
    assertThat(streamSession.read("$.streamUrl", String.class)).contains("/multivariant.m3u8?ps=");
  }

  // Playlists name their media playlists and segments relative to their own URLs, so the
  // stored segment is served below the same signed decisions.
  @ParameterizedTest(name = "{0}")
  @MethodSource("filesThatPlayOverHls")
  @DisplayName(
      "Should serve the playlists and a segment below the signed decisions when the server returns"
          + " an HLS URL")
  void shouldServeThePlaylistsAndASegmentBelowTheSignedDecisionsWhenTheServerReturnsAnHlsUrl(
      MediaProbe probe) throws Exception {
    var streamSession = createPlaybackSession(probedSource("hls.mkv", probe), VideoQuality.AUTO);
    var streamUrl =
        URI.create("http://localhost:%d%s".formatted(port, streamSession.read("$.streamUrl")));
    var sessionRoot = streamUrl.resolve(".").getPath();

    var multivariant = get(streamUrl);
    assertThat(multivariant.statusCode()).isEqualTo(200);
    var mediaPlaylistUrl = streamUrl.resolve(firstUriIn(multivariant.body()));
    var mediaPlaylist = get(mediaPlaylistUrl);
    assertThat(mediaPlaylist.statusCode()).isEqualTo(200);
    var segmentUrl = mediaPlaylistUrl.resolve(firstUriIn(mediaPlaylist.body()));
    assertThat(List.of(mediaPlaylistUrl.getPath(), segmentUrl.getPath()))
        .allMatch(path -> path.startsWith(sessionRoot));
    segmentStore.storeSegment(
        runtimeRegistry
            .findById(UUID.fromString(streamSession.read("$.id")))
            .orElseThrow()
            .getRegistration(),
        segmentUrl.getPath().substring(sessionRoot.length()),
        SEGMENT_BYTES);
    var segment = client.send(HttpRequest.newBuilder(segmentUrl).GET().build(), ofByteArray());

    assertThat(segment.statusCode()).isEqualTo(200);
    assertThat(segment.body()).isEqualTo(SEGMENT_BYTES);
  }

  private static Stream<Named<MediaProbe>> filesThatPlayOverHls() {
    return Stream.of(
        named("an H.264 and AAC file", h264ProbeBuilder().build()),
        named(
            "an H.264 file without audio",
            h264ProbeBuilder().audioCodec(null).audioChannels(OptionalInt.empty()).build()));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"ORIGINAL", "AUTO"})
  @DisplayName(
      "Should carry the stream session's signed decisions right after its ID when the server"
          + " returns its stream URL")
  void shouldCarryTheStreamSessionsSignedDecisionsRightAfterItsIdWhenTheServerReturnsItsUrl(
      VideoQuality quality) throws Exception {
    var streamSession = createPlaybackSession(mediaFile, quality);

    var streamUrl = streamSession.read("$.streamUrl", String.class);

    var path = streamUrl.substring(0, streamUrl.indexOf('?')).split("/");
    var query = queryOf(streamUrl);
    var playbackToken = AuthenticatedIdentity.fromJwt(jwtDecoder.decode(query.getFirst("t")));
    assertThat(path[3]).isEqualTo(streamSession.read("$.id", String.class));
    var url =
        new StreamRequestUrl(
            UUID.fromString(path[3]), path[4], Optional.ofNullable(query.getFirst("ps")));
    assertThat(signedDecisionsService.verify(url, playbackToken))
        .isInstanceOf(SignedDecisionsVerification.Verified.class);
  }

  private static MultiValueMap<String, String> queryOf(String url) {
    return UriComponentsBuilder.fromUriString(url).build().getQueryParams();
  }

  private HttpResponse<String> get(URI uri) throws Exception {
    return client.send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.ofString());
  }

  private static String firstUriIn(String playlist) {
    return playlist.lines().filter(line -> !line.startsWith("#")).findFirst().orElseThrow();
  }

  // The server reads probe outcomes only up to version 6 until #728 raises it to 7, so the MP4 and
  // MOV cases store version 7's sample entry and major brand under the current version.
  private MediaFile probedSource(String filename, MediaProbe probe) throws Exception {
    var library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var path = Files.write(directory.resolve(filename), sourceBytes);
    var source =
        mediaFileRepository.saveAndFlush(
            MediaFile.builder()
                .filepathUri(FilepathCodec.encode(path))
                .filename(filename)
                .status(MediaFileStatus.MATCHED)
                .size((long) SOURCE_LENGTH)
                .libraryId(library.getId())
                .build());
    var snapshot =
        new SourceFileSnapshot(Files.size(path), Files.getLastModifiedTime(path).toInstant());
    assertThat(
            probeResults.publish(
                ProbePublication.builder()
                    .mediaFileId(source.getId())
                    .snapshot(snapshot)
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(ProbeFixture.completeProbe(probe))
                    .build()))
        .isTrue();
    return source;
  }

  private DocumentContext createPlaybackSession(MediaFile source, VideoQuality quality)
      throws Exception {
    var playbackSessionId = UUID.randomUUID();
    var mutation =
"""
        mutation {
          createPlaybackSession(input: {
            playbackSessionId: "%s", mediaFileId: "%s", networkRoute: INTERNET, options: {quality: %s}
            capabilities: %s
          }) {
            playbackSession {
              currentFormatAttempt {
                __typename
                ... on ReadyPlaybackFormatAttempt { streamSession { __typename id streamUrl } }
              }
            }
            userErrors { __typename ... on MutationError { message } }
          }
        }
"""
            .formatted(playbackSessionId, source.getId(), quality, CAPABILITIES);
    var response =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:%d/graphql?ps=%s".formatted(port, playbackSessionId)))
                .header("Authorization", "Bearer " + authTestSupport.profileBearer(identity))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(Map.of("query", mutation))))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    var body = JsonPath.parse(response.body());
    assertThat(body.read("$.data.createPlaybackSession.userErrors", List.class)).isEmpty();
    return JsonPath.parse(
        (Object)
            body.read(
                "$.data.createPlaybackSession.playbackSession.currentFormatAttempt.streamSession"));
  }

  private static VideoPlaybackFacts.VideoPlaybackFactsBuilder h264FactsBuilder() {
    return VideoPlaybackFactsFixture.sdrH264FactsBuilder()
        .streamIndex(0)
        .videoProperties(
            Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()));
  }

  // An H.264 and stereo AAC file in Matroska.
  private static MediaProbe.MediaProbeBuilder h264ProbeBuilder() {
    return StreamSessionFixture.defaultProbeBuilder()
        .containerFormat(Optional.of("matroska,webm"))
        .audioChannels(OptionalInt.of(2))
        .videoPlaybackFacts(Optional.of(h264FactsBuilder().build()));
  }
}
