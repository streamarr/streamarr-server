package com.streamarr.server.graphql.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.InvalidProtocolBufferException;
import com.streamarr.identity.v1.Passport;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto;
import com.streamarr.server.AbstractIntegrationTest;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.Movie;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.fixtures.NatsServerContainer;
import com.streamarr.server.fixtures.NatsTraffic;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MovieRepository;
import com.streamarr.server.services.nats.ServerInstance;
import com.streamarr.server.support.ActiveSubscriptions;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.GraphQlHttpTestClient;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.nats.client.Connection;
import io.nats.client.Subscription;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

@Tag("IntegrationTest")
@DisplayName("NATS Active Stream Snapshots Integration Tests")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ActiveStreamSubscriptionIT.RegisteringStreams.class)
// The context stays connected to the shared NATS server, so it closes with the class.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NatsActiveStreamSnapshotsIT extends AbstractIntegrationTest {

  private static final String SUBJECT = "streamarr.instances.snapshots";
  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String STREAM_FIELDS =
      "playbackSessionId profile { id name } deviceName media { ... on Movie { title } }"
          + " positionSeconds state workers";
  private static final String CAPABILITIES =
      """
      {video: [{codecFamily: H264, codecProfiles: [{profile: H264_HIGH, maxLevel: 41}], \
      maxBitDepth: 8, maxWidth: 1920, maxHeight: 1080, maxFrameRate: 60, compatibleBases: [SDR], \
      dolbyVisionProfiles: [], hdr10Plus: false, hls: true}], \
      audio: [{codec: AAC, maxChannels: 2, hls: true}], selectsAudioTrackInDirectPlay: false}\
      """;

  @LocalServerPort private int port;

  @Autowired private AuthTestSupport auth;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private LibraryRepository libraries;
  @Autowired private MovieRepository movies;
  @Autowired private ServerInstance serverInstance;
  private final List<AuthTestSupport.TestIdentity> identities = new ArrayList<>();
  private final List<String> openPlaybacks = new ArrayList<>();
  private ActiveSubscriptions activeSubscriptions;
  private GraphQlHttpTestClient http;
  private AuthTestSupport.TestIdentity viewer;
  private Connection otherProcess;

  @DynamicPropertySource
  static void connectToNats(DynamicPropertyRegistry registry) {
    registry.add("nats.url", () -> NatsServerContainer.shared().url());
  }

  @BeforeEach
  void openClients() {
    activeSubscriptions = new ActiveSubscriptions(meterRegistry);
    http = new GraphQlHttpTestClient(URI.create("http://localhost:%d/graphql".formatted(port)));
    viewer = auth.createIdentity();
    identities.add(viewer);
    otherProcess = NatsServerContainer.shared().connect();
  }

  @AfterEach
  void releaseResources() throws InterruptedException {
    var viewerBearer = auth.profileBearer(viewer);
    openPlaybacks.forEach(
        id -> http.executeForPlaybackSession(viewerBearer, id, destroyMutation(id)));
    otherProcess.close();
    http.close();
    activeSubscriptions.awaitNoneActive();
    identities.forEach(auth::deleteIdentity);
  }

  @Test
  @DisplayName(
      "Should deliver and list another server instance's stream when that instance's snapshot"
          + " arrives through NATS")
  void shouldDeliverAndListAnotherServerInstancesStreamWhenThatInstancesSnapshotArrives() {
    var admin = adminBearer();
    var published = streamPlaying(savedMovieFile());
    var playbackId = published.getPlaybackSessionId();
    var snapshot = snapshotOf(UUID.randomUUID(), published);

    try (var socket = GraphQlTransportWsTestClient.connectWithBearer(port, admin)) {
      socket.subscribe(
          "streams",
          "subscription { activeStreamsChanged { playbackSessionId activeStream { %s } } }"
              .formatted(STREAM_FIELDS));
      activeSubscriptions.awaitCount("activeStreamsChanged", 1);
      // The other instance publishes its snapshot again every interval until this one lists it.
      NatsTraffic.publishUntil(
          otherProcess, SUBJECT, snapshot, () -> listed(admin, playbackId).isPresent());

      var started = nextChange(socket, playbackId).path("activeStream");
      var stream = listed(admin, playbackId).orElseThrow();

      assertThat(started).isEqualTo(stream);
      assertThat(stream.path("profile").path("name").asString())
          .isEqualTo(viewer.profile().getName());
      assertThat(stream.path("deviceName").isNull()).isTrue();
      assertThat(stream.path("media").path("title").asString()).isEqualTo("Elsewhere");
      assertThat(stream.path("positionSeconds").asInt()).isEqualTo(30);
      assertThat(stream.path("state").asString()).isEqualTo("PAUSED");
      assertThat(stream.path("workers").valueStream().map(JsonNode::asString))
          .containsExactly("worker-session-2");
    }
  }

  @Test
  @DisplayName(
      "Should list no stream from a snapshot that names this server instance when NATS delivers"
          + " it back")
  void shouldListNoStreamFromASnapshotThatNamesThisServerInstanceWhenNatsDeliversItBack() {
    var admin = adminBearer();
    var mediaFile = savedMovieFile();
    var own = streamPlaying(mediaFile);
    var other = streamPlaying(mediaFile);
    var ownSnapshot = snapshotOf(serverInstance.id(), own);
    var probe = snapshotOf(UUID.randomUUID(), other);

    // NATS delivers one connection's messages in order, so the probe arrives after the snapshot.
    NatsTraffic.publishUntil(
        () -> {
          otherProcess.publish(SUBJECT, ownSnapshot);
          otherProcess.publish(SUBJECT, probe);
        },
        () -> listed(admin, other.getPlaybackSessionId()).isPresent());

    assertThat(listed(admin, own.getPlaybackSessionId())).isEmpty();
  }

  @Test
  @DisplayName(
      "Should publish this server instance's snapshot with the stream when a playback session"
          + " starts")
  void shouldPublishThisServerInstancesSnapshotWithTheStreamWhenAPlaybackSessionStarts()
      throws InterruptedException {
    var published = publishedSnapshots();

    var playbackId = startPlayback(savedMovieFile());
    // The playback session ends before the next interval, so only its start publishes it.
    destroyPlayback(playbackId);

    var snapshot = nextSnapshotWithDecisionOf(published, playbackId);
    assertThat(snapshot.getServerInstanceId()).isEqualTo(serverInstance.id().toString());
    assertThat(snapshot.getActiveStreamsList())
        .filteredOn(stream -> stream.getPlaybackSessionId().equals(playbackId))
        .singleElement()
        .satisfies(stream -> {
          assertThat(stream.getPassport().getAccountId())
              .isEqualTo(viewer.account().getId().toString());
          assertThat(stream.getPassport().getProfileId())
              .isEqualTo(viewer.profile().getId().toString());
          assertThat(stream.getDecision().getFormatAttempt()).isEqualTo(1);
        });
  }

  @Test
  @DisplayName(
      "Should publish this server instance's snapshot again when an interval passes with no change")
  void shouldPublishThisServerInstancesSnapshotAgainWhenAnIntervalPassesWithNoChange()
      throws InterruptedException {
    var published = publishedSnapshots();
    var playbackId = startPlayback(savedMovieFile());
    // The stream is ready at once and reports no timeline, so only the interval publishes it again.
    var first = nextSnapshotWithDecisionOf(published, playbackId);

    var repeated = nextSnapshotWithDecisionOf(published, playbackId);

    assertThat(repeated).isEqualTo(first);
  }

  private ActiveStreamsSnapshotProto.ActiveStream streamPlaying(UUID mediaFileId) {
    return ActiveStreamsSnapshotProto.ActiveStream.newBuilder()
        .setPlaybackSessionId(UUID.randomUUID().toString())
        .setPassport(
            Passport.newBuilder()
                .setAccountId(viewer.account().getId().toString())
                .setProfileId(viewer.profile().getId().toString()))
        .setAuthSessionId(UUID.randomUUID().toString())
        .setMediaFileId(mediaFileId.toString())
        .setTimeline(
            ActiveStreamsSnapshotProto.PlaybackTimeline.newBuilder()
                .setPositionSeconds(30)
                .setState(ActiveStreamsSnapshotProto.PlaybackState.PLAYBACK_STATE_PAUSED))
        .addWorkers("worker-session-2")
        .build();
  }

  private static byte[] snapshotOf(
      UUID serverInstanceId, ActiveStreamsSnapshotProto.ActiveStream stream) {
    return ActiveStreamsSnapshotProto.ActiveStreamsSnapshot.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .addActiveStreams(stream)
        .build()
        .toByteArray();
  }

  private Subscription publishedSnapshots() throws InterruptedException {
    var published = otherProcess.subscribe(SUBJECT);
    try {
      otherProcess.flush(BOUND);
    } catch (TimeoutException e) {
      throw new AssertionError("NATS did not confirm the subscription within " + BOUND, e);
    }

    return published;
  }

  // An interval can pass while the playback session starts, and then publishes it without a
  // decision.
  private static ActiveStreamsSnapshotProto.ActiveStreamsSnapshot nextSnapshotWithDecisionOf(
      Subscription published, String playbackId) throws InterruptedException {
    var deadline = System.nanoTime() + BOUND.toNanos();
    while (true) {
      var remaining = Duration.ofNanos(deadline - System.nanoTime());
      var message = remaining.isPositive() ? published.nextMessage(remaining) : null;
      assertThat(message)
          .as("a snapshot with the decision of %s within %s", playbackId, BOUND)
          .isNotNull();
      var snapshot = parse(message.getData());
      if (snapshot.getActiveStreamsList().stream()
          .anyMatch(
              stream -> stream.getPlaybackSessionId().equals(playbackId) && stream.hasDecision())) {
        return snapshot;
      }
    }
  }

  private static ActiveStreamsSnapshotProto.ActiveStreamsSnapshot parse(byte[] data) {
    try {
      return ActiveStreamsSnapshotProto.ActiveStreamsSnapshot.parseFrom(data);
    } catch (InvalidProtocolBufferException e) {
      throw new AssertionError("A message on the subject is not a snapshot", e);
    }
  }

  private Optional<JsonNode> listed(String admin, String playbackId) {
    var result = http.execute(admin, "query { activeStreams { %s } }".formatted(STREAM_FIELDS));
    assertThat(result.path("errors").isMissingNode()).as("errors in %s", result).isTrue();
    return result
        .path("data")
        .path("activeStreams")
        .valueStream()
        .filter(stream -> playbackId.equals(stream.path("playbackSessionId").asString()))
        .findFirst();
  }

  // The next change of one playback session, skipping changes of streams that other tests left.
  private static JsonNode nextChange(GraphQlTransportWsTestClient socket, String playbackId) {
    while (true) {
      var payload = socket.nextMessageFor("streams").path("payload");
      assertThat(payload.path("errors").isMissingNode()).as("errors in %s", payload).isTrue();
      var change = payload.path("data").path("activeStreamsChanged");
      if (playbackId.equals(change.path("playbackSessionId").asString())) {
        return change;
      }
    }
  }

  private String startPlayback(UUID mediaFileId) {
    var playbackSessionId = UUID.randomUUID().toString();
    var created =
        http.executeForPlaybackSession(
            auth.profileBearer(viewer),
            playbackSessionId,
            """
            mutation {
              createPlaybackSession(
                input: {playbackSessionId: "%s", mediaFileId: "%s", capabilities: %s}
              ) {
                playbackSession { id }
              }
            }
            """
                .formatted(playbackSessionId, mediaFileId, CAPABILITIES));
    assertThat(created.path("errors").isMissingNode()).as("errors in %s", created).isTrue();
    var playbackId =
        created
            .path("data")
            .path("createPlaybackSession")
            .path("playbackSession")
            .path("id")
            .asString();
    openPlaybacks.add(playbackId);
    return playbackId;
  }

  private void destroyPlayback(String playbackId) {
    var destroyed =
        http.executeForPlaybackSession(
            auth.profileBearer(viewer), playbackId, destroyMutation(playbackId));
    assertThat(destroyed.path("errors").isMissingNode()).as("errors in %s", destroyed).isTrue();
    openPlaybacks.remove(playbackId);
  }

  private UUID savedMovieFile() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeLibrary());
    var movie =
        movies.saveAndFlush(
            Movie.builder()
                .title("Elsewhere")
                .titleSort("Elsewhere")
                .library(library)
                .files(
                    Set.of(
                        MediaFile.builder()
                            .libraryId(library.getId())
                            .filename(UUID.randomUUID() + ".mkv")
                            .filepathUri("file:///media/" + UUID.randomUUID() + ".mkv")
                            .status(MediaFileStatus.MATCHED)
                            .build()))
                .build());
    return movie.getFiles().iterator().next().getId();
  }

  private String adminBearer() {
    var identity = auth.createAdminIdentity();
    identities.add(identity);
    return auth.profileBearer(identity);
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
