package com.streamarr.server.services.visibility;

import static com.streamarr.server.jooq.generated.tables.Household.HOUSEHOLD;
import static com.streamarr.server.jooq.generated.tables.Profile.PROFILE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.Library;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.ProfileFixture;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.SegmentStore;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.AuthTestSupport.TestIdentity;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * A restricted Profile starts titles over GraphQL and plays them over HTTP. The server refuses a
 * new start of a hidden title as if its file never existed, and a running stream plays on when the
 * ceiling is lowered (ADR 0015).
 */
@Tag("IntegrationTest")
@DisplayName("Restricted Playback Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "streaming.remote.source-root=${java.io.tmpdir}")
class RestrictedPlaybackIT extends AbstractIntegrationTest {

  private static final byte[] SOURCE_BYTES = "source".repeat(100).getBytes(UTF_8);
  private static final byte[] SEGMENT_BYTES = {1, 2, 3, 4};
  private static final FakeTranscodeExecutor FAKE_EXECUTOR = new FakeTranscodeExecutor();
  private static final String CAPABILITIES =
      """
      {
        video: [{
          codecFamily: H264
          codecProfiles: [{profile: H264_HIGH, maxLevel: 52}]
          maxBitDepth: 8, maxWidth: 3840, maxHeight: 2160, maxFrameRate: 60
          compatibleBases: [SDR], dolbyVisionProfiles: [], hdr10Plus: false
          hls: true, directPlayContainers: [MATROSKA], directPlaySampleEntries: []
        }]
        audio: [{codec: AAC, maxChannels: 2, hls: true, directPlayContainers: [MATROSKA]}]
        selectsAudioTrackInDirectPlay: false
      }\
      """;
  private static final String PLAYBACK =
      """
      id
      currentFormatAttempt {
        __typename
        ... on ReadyPlaybackFormatAttempt { streamSession { __typename id streamUrl } }
        ... on FailedPlaybackFormatAttempt { error { __typename ... on MutationError { message } } }
      }
      """;
  private static final String ACTIVE_STREAM =
      " playbackSessionId profile { id } media { ... on Movie { id title } } ";

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport authTestSupport;
  @Autowired private LibraryRepository libraryRepository;
  @Autowired private MovieRepository movieRepository;
  @Autowired private MediaFileRepository mediaFileRepository;
  @Autowired private MediaFileContainerInfoRepository probeResults;
  @Autowired private StreamingService streamingService;
  @Autowired private PlaybackSessionService playbackSessions;
  @Autowired private SegmentStore segmentStore;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DSLContext dsl;

  @TestBean JobAttemptControl jobAttemptControl;

  @TempDir private Path directory;

  private final HttpClient client = HttpClient.newHttpClient();
  private final List<MediaFile> files = new ArrayList<>();
  private GraphQlHttpTestClient graphQl;
  private TestIdentity adult;
  private TestIdentity kid;
  private Library library;

  static JobAttemptControl jobAttemptControl() {
    return FAKE_EXECUTOR;
  }

  @BeforeEach
  void createAdultAndKid() {
    FAKE_EXECUTOR.reset();
    graphQl = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    adult = authTestSupport.createAdminIdentity();
    kid =
        authTestSupport.createIdentityWatchingAs(
            adult, ProfileFixture.kidProfileBuilder().maximumAllowedRatingAge(10));
    library = libraryRepository.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
  }

  @AfterEach
  void endPlayback() {
    playbackSessions.closeMediaFiles(
        files.stream().map(MediaFile::getId).collect(Collectors.toSet()));
    authTestSupport.deleteIdentity(adult);
    graphQl.close();
    client.close();
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should answer as for an unknown file when the title of a file is hidden")
  void shouldAnswerAsForUnknownFileWhenTitleOfFileIsHidden(VideoQuality quality) {
    var hidden = List.of(movieFile("R"), movieFile(null), unmatchedFile());
    var visible = movieFile("PG");

    var unknown = answerTo(kid, UUID.randomUUID(), quality);

    assertThat(unknown.at("/data/createPlaybackSession/userErrors/0/__typename").asString())
        .isEqualTo("MediaFileNotFoundError");
    for (var file : hidden) {
      assertThat(answerTo(kid, file.getId(), quality)).isEqualTo(unknown);
      assertThat(play(adult, file, quality)).isNotNull();
    }

    assertThat(play(kid, visible, quality)).isNotNull();
    storeRatingRegion(" ");
    assertThat(answerTo(kid, visible.getId(), quality)).isEqualTo(unknown);
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should play a running stream on when the ceiling is lowered below its title")
  void shouldPlayRunningStreamOnWhenCeilingIsLoweredBelowItsTitle(VideoQuality quality)
      throws Exception {
    var file = movieFile("PG");
    var running = play(kid, file, quality);
    var unknown = answerTo(kid, UUID.randomUUID(), quality);
    var before = loadedBy(running);

    storeCeiling(0);

    assertThat(loadedBy(running)).isEqualTo(before);
    var state =
        execute(kid, running.playbackSessionId(), "{ playbackSession(id: \"%s\") { %s } }")
            .at("/data/playbackSession/currentFormatAttempt");
    assertThat(state.at("/streamSession/id").asString()).isEqualTo(running.streamSessionId());
    assertThat(answerTo(kid, file.getId(), quality)).isEqualTo(unknown);
  }

  // A running stream plays on after its title became hidden, so a ServerAdmin has to end it (#752).
  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName(
      "Should answer a retry as for an unknown file when a ServerAdmin ended the stream after the"
          + " ceiling was lowered")
  void shouldAnswerRetryAsForUnknownFileWhenServerAdminEndedStreamAfterCeilingWasLowered(
      VideoQuality quality) throws Exception {
    var file = movieFile("PG");
    var running = play(kid, file, quality);
    var unknown = answerTo(kid, UUID.randomUUID(), quality);
    storeCeiling(0);

    var answer =
        graphQl.execute(
            authTestSupport.profileBearer(adult),
            "mutation { administrativelyEndPlaybackSession(input: {playbackSessionId: \"%s\"}) { userErrors { __typename } } }"
                .formatted(running.playbackSessionId()));

    assertThat(answer.at("/data/administrativelyEndPlaybackSession/userErrors").isEmpty())
        .as(answer.toPrettyString())
        .isTrue();
    var error = currentFormatAttemptOf(running).path("error");
    assertThat(error.path("__typename").asString()).isEqualTo("PlaybackEndedByServerAdminError");
    assertThat(error.path("message").asString()).isEqualTo("A server admin ended this stream.");
    assertThat(get(running.streamUrl()).statusCode()).isEqualTo(404);
    assertThat(answerTo(kid, file.getId(), quality)).isEqualTo(unknown);
  }

  @Test
  @DisplayName("Should keep an encode playing when a track switch would start a hidden title")
  void shouldKeepEncodePlayingWhenTrackSwitchWouldStartHiddenTitle() throws Exception {
    FAKE_EXECUTOR.setDeliversAudioRenditions(true);
    var running = play(kid, movieFile("PG", withLaterSecondAudioTrack()), VideoQuality.LOW_360P);

    storeCeiling(0);
    var refused = switchToSecondAudioTrack(running);

    assertThatPlaylistsLoad(running);
    assertThat(refused.at("/userErrors/0/__typename").asString())
        .as(refused.toPrettyString())
        .isEqualTo("MediaFileNotFoundError");
    assertThat(refused.at("/userErrors/0/inputPath/0").asString()).isEqualTo("playbackSessionId");
    assertThat(currentFormatAttemptOf(running).at("/streamSession/id").asString())
        .isEqualTo(running.streamSessionId());
  }

  @Test
  @DisplayName("Should refuse another stream session when the ceiling was lowered meanwhile")
  void shouldRefuseAnotherStreamSessionWhenCeilingWasLoweredMeanwhile() {
    var running = play(kid, movieFile("PG"), VideoQuality.AUTO);

    storeCeiling(0);
    execute(
        kid,
        running.playbackSessionId(),
        "mutation { reportPlaybackFormatFailure(input: {playbackSessionId: \"%s\", streamSessionId: \""
            + running.streamSessionId()
            + "\", reason: UNSUPPORTED_FORMAT}) { playbackSession { %s } } }");

    await()
        .untilAsserted(() ->
            assertThat(
                    execute(
                            kid,
                            running.playbackSessionId(),
                            "{ playbackSession(id: \"%s\") { %s } }")
                        .at("/data/playbackSession/currentFormatAttempt/error/__typename")
                        .asString())
                .isEqualTo("MediaFileNotFoundError"));
  }

  @ParameterizedTest
  @EnumSource(
      value = VideoQuality.class,
      names = {"AUTO", "ORIGINAL"})
  @DisplayName("Should answer as for a deleted file when an old URL would start a hidden title")
  void shouldAnswerAsForDeletedFileWhenOldUrlWouldStartHiddenTitle(VideoQuality quality)
      throws Exception {
    var ended = play(kid, movieFile("PG"), quality);
    end(ended);
    assertThat(get(ended.streamUrl()).statusCode()).isEqualTo(200);
    end(ended);
    var deletedFile = movieFile("G");
    var withoutFile = play(kid, deletedFile, quality);
    end(withoutFile);
    mediaFileRepository.deleteById(deletedFile.getId());

    storeCeiling(0);
    var refused = get(ended.streamUrl());
    var unknown = get(withoutFile.streamUrl());

    assertThat(unknown.statusCode()).isEqualTo(404);
    assertThat(refused.statusCode()).isEqualTo(unknown.statusCode());
    assertThat(refused.body()).isEqualTo(unknown.body());
    assertThat(streamingService.findSession(UUID.fromString(ended.streamSessionId()))).isEmpty();
  }

  @Test
  @DisplayName("Should name no title when a ServerAdmin's selected Profile may not see it")
  void shouldNameNoTitleWhenSelectedProfileOfServerAdminMayNotSeeIt() {
    var hidden = play(adult, movieFile("R"), VideoQuality.AUTO);
    var visible = play(adult, movieFile("PG"), VideoQuality.AUTO);

    var streams = "{ activeStreams { %s } }".formatted(ACTIVE_STREAM);
    var restricted = graphQl.execute(authTestSupport.profileBearer(kid), streams);
    var withoutProfile = graphQl.execute(authTestSupport.accountBearer(adult), streams);

    assertThat(streamOf(restricted, hidden).path("media").isNull()).isTrue();
    assertThat(streamOf(restricted, visible).at("/media/title").asString()).isEqualTo("PG");
    assertThat(streamOf(withoutProfile, hidden).at("/media/title").asString()).isEqualTo("R");
  }

  @Test
  @DisplayName("Should name no title in a change when a ServerAdmin's Profile may not see it")
  void shouldNameNoTitleInChangeWhenProfileOfServerAdminMayNotSeeIt() {
    try (var restricted = followStreams(authTestSupport.profileBearer(kid));
        var withoutProfile = followStreams(authTestSupport.accountBearer(adult))) {
      new ActiveSubscriptions(meterRegistry).awaitCount("activeStreamsChanged", 2);

      var hidden = play(adult, movieFile("R"), VideoQuality.AUTO);

      assertThat(changedStream(restricted, hidden).path("media").isNull()).isTrue();
      assertThat(changedStream(withoutProfile, hidden).at("/media/title").asString())
          .isEqualTo("R");
    }
  }

  private GraphQlTransportWsTestClient followStreams(String bearer) {
    var socket = GraphQlTransportWsTestClient.connectWithBearer(port, bearer);
    socket.subscribe(
        "streams",
        "subscription { activeStreamsChanged { ... on ActiveStream { %s } } }"
            .formatted(ACTIVE_STREAM));
    return socket;
  }

  private record Playing(String playbackSessionId, String streamSessionId, URI streamUrl) {}

  private Playing play(TestIdentity viewer, MediaFile file, VideoQuality quality) {
    var playbackSessionId = UUID.randomUUID().toString();
    var answer = create(viewer, playbackSessionId, file.getId(), quality);
    var playback = answer.at("/data/createPlaybackSession/playbackSession");
    var streamSession = playback.at("/currentFormatAttempt/streamSession");
    assertThat(streamSession.path("streamUrl").isString()).as(answer.toPrettyString()).isTrue();
    return new Playing(
        playbackSessionId,
        streamSession.path("id").asString(),
        URI.create(
            "http://localhost:%d%s".formatted(port, streamSession.path("streamUrl").asString())));
  }

  private void end(Playing playing) {
    execute(
        kid,
        playing.playbackSessionId(),
        "mutation { destroyPlaybackSession(input: {playbackSessionId: \"%s\"}) { playbackSessionId } }");
  }

  private JsonNode switchToSecondAudioTrack(Playing playing) {
    return execute(
            kid,
            playing.playbackSessionId(),
            "mutation { switchPlaybackAudioTrack(input: {playbackSessionId: \"%s\", streamSessionId: \""
                + playing.streamSessionId()
                + "\", selection: {position: 1}, positionSeconds: 0}) { playbackSession { %s }"
                + " userErrors { __typename ... on MediaFileNotFoundError { inputPath } } } }")
        .at("/data/switchPlaybackAudioTrack");
  }

  private JsonNode currentFormatAttemptOf(Playing playing) {
    return execute(kid, playing.playbackSessionId(), "{ playbackSession(id: \"%s\") { %s } }")
        .at("/data/playbackSession/currentFormatAttempt");
  }

  private JsonNode answerTo(TestIdentity viewer, UUID mediaFileId, VideoQuality quality) {
    return create(viewer, UUID.randomUUID().toString(), mediaFileId, quality);
  }

  private JsonNode create(
      TestIdentity viewer, String playbackSessionId, UUID mediaFileId, VideoQuality quality) {
    return execute(
        viewer,
        playbackSessionId,
        "mutation { createPlaybackSession(input: {playbackSessionId: \"%s\", mediaFileId: \""
            + mediaFileId
            + "\", options: {quality: "
            + quality
            + "}, capabilities: "
            + CAPABILITIES
            + "}) { playbackSession { %s } userErrors { __typename ... on MutationError { message }"
            + " ... on MediaFileNotFoundError { inputPath } } } }");
  }

  /** The document names the playback session first and may name what to read from it second. */
  private JsonNode execute(TestIdentity viewer, String playbackSessionId, String document) {
    return graphQl.executeForPlaybackSession(
        authTestSupport.profileBearer(viewer),
        playbackSessionId,
        document.formatted(playbackSessionId, PLAYBACK));
  }

  /** What a player loads: the source of direct play, else both playlists and a segment. */
  private List<String> loadedBy(Playing playing) throws Exception {
    var stream = get(playing.streamUrl());
    assertThat(stream.statusCode()).isEqualTo(200);
    if (playing.streamUrl().getPath().contains("/source.")) {
      return List.of(HexFormat.of().formatHex(stream.body()));
    }

    var mediaPlaylistUrl = playing.streamUrl().resolve(firstUriIn(stream.body()));
    var mediaPlaylist = get(mediaPlaylistUrl);
    var segmentUrl = mediaPlaylistUrl.resolve(firstUriIn(mediaPlaylist.body()));
    var root = playing.streamUrl().resolve(".").getPath();
    var session =
        streamingService.findSession(UUID.fromString(playing.streamSessionId())).orElseThrow();
    segmentStore.storeSegment(
        session.getRegistration(), segmentUrl.getPath().substring(root.length()), SEGMENT_BYTES);
    var segment = get(segmentUrl);
    assertThat(List.of(mediaPlaylist, segment))
        .extracting(HttpResponse::statusCode)
        .containsOnly(200);
    return Stream.of(stream, mediaPlaylist, segment)
        .map(response -> HexFormat.of().formatHex(response.body()))
        .toList();
  }

  private void assertThatPlaylistsLoad(Playing playing) throws Exception {
    var multivariant = get(playing.streamUrl());
    assertThat(multivariant.statusCode()).isEqualTo(200);
    var mediaPlaylistUrl = playing.streamUrl().resolve(firstUriIn(multivariant.body()));
    assertThat(get(mediaPlaylistUrl).statusCode()).isEqualTo(200);
  }

  private static String firstUriIn(byte[] playlist) {
    return new String(playlist, UTF_8)
        .lines()
        .filter(line -> !line.startsWith("#"))
        .findFirst()
        .orElseThrow();
  }

  private HttpResponse<byte[]> get(URI uri) throws Exception {
    return client.send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.ofByteArray());
  }

  private static JsonNode streamOf(JsonNode answer, Playing playing) {
    for (var stream : answer.at("/data/activeStreams")) {
      if (stream.path("playbackSessionId").asString().equals(playing.playbackSessionId())) {
        return stream;
      }
    }

    throw new AssertionError("The stream is not in " + answer.toPrettyString());
  }

  private static JsonNode changedStream(GraphQlTransportWsTestClient socket, Playing playing) {
    var change = socket.nextMessageFor("streams").at("/payload/data/activeStreamsChanged");
    assertThat(change.path("playbackSessionId").asString()).isEqualTo(playing.playbackSessionId());
    return change;
  }

  private MediaFile movieFile(String rating) {
    return movieFile(rating, ProbeFixture.directPlayableProbeWithAudioIn("eng", "fre"));
  }

  private MediaFile movieFile(String rating, MediaProbe probe) {
    var file = sourceFile();
    movieRepository.saveAndFlush(
        Movie.builder()
            .title(String.valueOf(rating))
            .titleSort(String.valueOf(rating))
            .contentRating(rating == null ? null : new ContentRating("MPAA", rating, "US"))
            .library(library)
            .files(Set.of(file))
            .build());
    return probed(file, probe);
  }

  private MediaFile unmatchedFile() {
    var probe = ProbeFixture.directPlayableProbeWithAudioIn("eng");
    return probed(mediaFileRepository.saveAndFlush(sourceFile()), probe);
  }

  private MediaFile sourceFile() {
    var path = directory.resolve(UUID.randomUUID() + ".mkv");
    try {
      Files.write(path, SOURCE_BYTES);
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }

    return MediaFile.builder()
        .filepathUri(FilepathCodec.encode(path))
        .filename("movie.mkv")
        .status(MediaFileStatus.MATCHED)
        .size((long) SOURCE_BYTES.length)
        .libraryId(library.getId())
        .build();
  }

  /**
   * An H.264 file with two stereo AAC tracks in Matroska, which Auto plays over HLS and Original
   * directly.
   */
  private MediaFile probed(MediaFile file, MediaProbe probe) {
    files.add(file);
    assertThat(
            probeResults.publish(
                ProbePublication.builder()
                    .mediaFileId(file.getId())
                    .snapshot(snapshotOf(FilepathCodec.decode(file.getFilepathUri())))
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(ProbeFixture.completeProbe(probe))
                    .build()))
        .isTrue();
    return file;
  }

  /** An HLS stream session that plays the first track cannot play one that ends this much later. */
  private static MediaProbe withLaterSecondAudioTrack() {
    var probe = ProbeFixture.directPlayableProbeWithAudioIn("eng", "fre");
    var end = Duration.ofMinutes(10);
    var streams = new ArrayList<StreamInfo>();
    for (var stream : probe.streams()) {
      var late = streams.size() == 2 ? Duration.ofMinutes(1) : Duration.ZERO;
      streams.add(stream.toBuilder().endTime(Optional.of(end.plus(late))).build());
    }

    return probe.toBuilder().duration(end.plusMinutes(1)).streams(streams).build();
  }

  private static SourceFileSnapshot snapshotOf(Path path) {
    try {
      return new SourceFileSnapshot(Files.size(path), Files.getLastModifiedTime(path).toInstant());
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private void storeCeiling(int maximumAllowedRatingAge) {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(PROFILE)
            .set(PROFILE.MAXIMUM_ALLOWED_RATING_AGE, maximumAllowedRatingAge)
            .where(PROFILE.ID.eq(kid.profile().getId()))
            .execute());
  }

  private void storeRatingRegion(String ratingRegion) {
    transactionTemplate.executeWithoutResult(_ ->
        dsl.update(HOUSEHOLD)
            .set(HOUSEHOLD.DEFAULT_RATING_REGION, ratingRegion)
            .where(HOUSEHOLD.ID.eq(kid.household().getId()))
            .execute());
  }
}
