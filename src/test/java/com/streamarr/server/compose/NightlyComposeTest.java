package com.streamarr.server.compose;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.kagkarlsson.scheduler.task.Priority;
import com.streamarr.server.services.library.MediaProbeTask;
import com.streamarr.server.support.GraphQlTransportWsTestClient;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.util.FileSystemUtils;

/**
 * Runs {@code docker-compose.yml} with the server image under test in {@code
 * STREAMARR_SERVER_IMAGE}, the pinned worker and library watcher, and a one-movie library.
 */
@Tag("NightlyComposeTest")
@DisplayName("Nightly Docker Compose Tests")
class NightlyComposeTest {

  private static final Path WORK = Path.of("target", "nightly-compose").toAbsolutePath();
  private static final Path MEDIA = WORK.resolve("media");
  private static final Path FIXTURE = Path.of("src/test/resources/BigBuckBunny_320x180_10s.mp4");
  private static final String MOVIE = "movies/Big Buck Bunny (2008).mp4";
  private static final String ADDED_MOVIE = "movies/Sintel (2010).mp4";
  private static final String SCANNED_MOVIE = "movies/Elephants Dream (2006).mp4";
  // The fixture plays 24 times in the movie. Hold-back keeps the encode about 60 s ahead of a
  // stalled player, so the movie outlasts every outage and the encode never finishes during one.
  private static final String FIXTURE_REPEATS = "23";
  private static final Duration OUTAGE = Duration.ofSeconds(60);
  private static final Duration DEPLOYMENT_BOUND = Duration.ofMinutes(3);
  private static final Duration SEGMENT_DURATION = Duration.ofSeconds(6);
  private static final String SERVER = "streamarr-server";
  private static final String WORKER = "transcode-worker";
  private static final String POSTGRES = "postgres";
  private static final String NATS = "nats";
  private static final String WATCHER = "library-watcher";
  private static final String OVERFLOW = "error SUBSCRIPTION_OVERFLOW";

  private static FakeTmdb tmdb;
  private static ComposeProject compose;
  private static Process logs;
  private static StreamarrClient client;
  private static String moviesLibraryId;
  private static String mediaFileId;

  private final List<String> playbackSessionIds = new ArrayList<>();

  @BeforeAll
  static void startTheDeployment() throws IOException {
    assertThat(System.getenv("STREAMARR_SERVER_IMAGE"))
        .as("Set STREAMARR_SERVER_IMAGE to the server image under test")
        .isNotBlank();
    FileSystemUtils.deleteRecursively(WORK);
    Files.createDirectories(MEDIA.resolve(MOVIE).getParent());
    tmdb = FakeTmdb.start();
    compose =
        ComposeProject.builder()
            .name("streamarr-nightly-" + UUID.randomUUID())
            .override(Path.of("src/test/resources/nightly-compose/docker-compose.override.yml"))
            .environment(
                Map.of(
                    "POSTGRES_USER", "streamarr",
                    "POSTGRES_PASSWORD", "nightly-compose",
                    "POSTGRES_DB", "streamarr",
                    "STREAMARR_MEDIA_PATH", MEDIA.toString(),
                    "STREAMARR_FAKE_TMDB_PORT", String.valueOf(tmdb.port())))
            .build();
    compose.up();
    logs = compose.followLogs(WORK.resolve("compose.log"));
    client = new StreamarrClient();
    awaitPlayableDeployment();
    addTheMovieFile();
    client.setUpServerAdmin();
    moviesLibraryId = client.addMovieLibrary("Movies", "/media/movies");
    mediaFileId = client.awaitMediaFile(moviesLibraryId);
  }

  // The worker's FFmpeg writes the movie, so the runner needs no FFmpeg of its own.
  private static void addTheMovieFile() {
    compose.copyToService(FIXTURE, WORKER, "/tmp/fixture.mp4");
    compose.exec(
        WORKER,
        "/cnb/lifecycle/launcher",
        "ffmpeg",
        "-v",
        "error",
        "-stream_loop",
        FIXTURE_REPEATS,
        "-i",
        "/tmp/fixture.mp4",
        "-c",
        "copy",
        "/tmp/movie.mp4");
    compose.copyFromService(WORKER, "/tmp/movie.mp4", MEDIA.resolve(MOVIE));
  }

  @AfterAll
  static void removeTheDeployment() {
    try {
      // A startup failure before the log follower started would otherwise leave no compose.log.
      if (compose != null && logs == null) {
        compose.saveLogs(WORK.resolve("compose.log"));
      }
    } finally {
      removeTheContainers();
    }
  }

  private static void removeTheContainers() {
    try {
      if (compose != null) {
        compose.down();
      }
    } finally {
      if (logs != null) {
        logs.destroy();
      }

      if (client != null) {
        client.close();
      }

      if (tmdb != null) {
        tmdb.close();
      }
    }
  }

  @BeforeEach
  void awaitTheDeployment() {
    awaitPlayableDeployment();
  }

  // The worker has one job slot, so the next test's encode waits until this test's encodes end.
  @AfterEach
  void destroyThePlaybackSessions() {
    playbackSessionIds.forEach(client::destroyPlayback);
    await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> jobAttemptProcesses().isEmpty());
  }

  @Test
  @DisplayName("Should return the requested source bytes when a direct-play client seeks")
  void shouldReturnTheRequestedSourceBytesWhenADirectPlayClientSeeks() throws IOException {
    var playback = client.startPlayback(mediaFileId, StreamarrClient.Delivery.DIRECT_PLAY);
    playbackSessionIds.add(playback.id());
    var source = Files.readAllBytes(MEDIA.resolve(MOVIE));

    var response = client.range(playback.streamUrl(), "bytes=4096-4159");

    assertThat(response.statusCode()).as("partial content").isEqualTo(206);
    assertThat(response.headers().firstValue("Content-Range"))
        .contains("bytes 4096-4159/" + source.length);
    assertThat(response.headers().firstValue("Content-Type")).contains("video/mp4");
    assertThat(response.body()).isEqualTo(Arrays.copyOfRange(source, 4096, 4160));
  }

  @Test
  @DisplayName(
      "Should resume playback with earlier playback tokens and the same initialization segment"
          + " when the server container restarts")
  void shouldResumePlaybackWithEarlierTokensAndTheSameInitializationSegmentWhenTheServerRestarts() {
    var player = startPlayback();
    var initialization = player.initializationSegment();
    assertThat(player.nextSegment()).isInstanceOf(StreamResponse.Delivered.class);

    compose.stop(WORKER);
    compose.stop(SERVER);
    var outage = player.nextSegment();

    // The worker shares the server's network namespace, so Compose replaces both containers.
    compose.recreate(SERVER, WORKER);
    assertThat(outage)
        .as("Caddy response while the server is down")
        .isEqualTo(new StreamResponse.Answered(502, 0));
    var responses = new ArrayList<StreamResponse>();
    responses.add(outage);
    await()
        .atMost(DEPLOYMENT_BOUND)
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> {
          var response = player.nextSegment();
          responses.add(response);
          if (!isDeliveredOrRetried(response)) {
            return true;
          }

          return response instanceof StreamResponse.Delivered;
        });

    assertThat(responses)
        .as("segment responses across the restart")
        .anyMatch(StreamResponse::retried)
        .allMatch(NightlyComposeTest::isDeliveredOrRetried);
    assertThat(responses.getLast())
        .as("segment response after the restart")
        .isInstanceOf(StreamResponse.Delivered.class);
    assertThat(player.initializationSegment())
        .as("initialization segment after the restart")
        .isEqualTo(initialization);
  }

  @Test
  @DisplayName(
      "Should keep the job attempt's FFmpeg running and resume playback when PostgreSQL pauses"
          + " for about 60 seconds")
  void shouldKeepTheJobAttemptRunningAndResumePlaybackWhenPostgresqlPausesForAMinute() {
    var player = startPlayback();
    player.initializationSegment();
    assertThat(player.nextSegment()).isInstanceOf(StreamResponse.Delivered.class);
    var running = jobAttemptProcesses();
    assertThat(running).as("FFmpeg processes of the job attempt before the pause").isNotEmpty();

    var outage = outage(() -> compose.pause(POSTGRES), () -> compose.unpause(POSTGRES));
    await()
        .atMost(OUTAGE.plus(DEPLOYMENT_BOUND))
        .pollDelay(Duration.ZERO)
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> {
          var ended = outage.isDone();
          return player.nextSegment() instanceof StreamResponse.Delivered && ended;
        });
    outage.join();

    assertThat(jobAttemptProcesses())
        .as("FFmpeg processes after PostgreSQL returned")
        .containsAll(running);
  }

  @Test
  @DisplayName(
      "Should keep playback, scan and play a new file, end subscriptions and then deliver library"
          + " events when NATS stops for about a minute")
  void shouldKeepPlaybackScanAndPlayANewFileEndSubscriptionsAndDeliverEventsWhenNatsStopsAMinute()
      throws IOException {
    var player = startPlayback();
    player.initializationSegment();
    assertThat(player.nextSegment()).isInstanceOf(StreamResponse.Delivered.class);
    try (var socket =
        GraphQlTransportWsTestClient.connect(
                GraphQlTransportWsTestClient.Handshake.builder()
                    .endpoint(
                        URI.create("wss://" + StreamarrClient.SERVER.getAuthority() + "/graphql"))
                    .origin(Optional.of(StreamarrClient.SERVER.toString()))
                    .bearerToken(Optional.of(client.profileBearer()))
                    .build())
            .initialize()) {
      socket.subscribe("added", "subscription { libraryAdded { id } }");
      socket.subscribe("status", "subscription { libraryStatusChanged { id } }");

      try {
        compose.stop(NATS);
        var natsReturns = Instant.now().plus(OUTAGE);
        await()
            .atMost(OUTAGE.plus(DEPLOYMENT_BOUND))
            .pollDelay(Duration.ZERO)
            .pollInterval(SEGMENT_DURATION)
            .until(() -> {
              assertThat(player.nextSegment())
                  .as("segment response while NATS is stopped")
                  .isInstanceOf(StreamResponse.Delivered.class);
              return !Instant.now().isBefore(natsReturns);
            });
        assertThat(endedOperations(socket))
            .as("subscriptions that ended before NATS returned")
            .isEmpty();
        scanAndPlayTheFileTheScanAdds();
      } finally {
        compose.start(NATS);
      }

      assertThat(ending(socket, "added")).as("end of libraryAdded").isEqualTo(OVERFLOW);
      assertThat(ending(socket, "status")).as("end of libraryStatusChanged").isEqualTo(OVERFLOW);

      socket.subscribe("status again", "subscription { libraryStatusChanged { id } }");
      // Registration sends no protocol message (ADR 0042), so scans repeat until a change arrives.
      await()
          .atMost(DEPLOYMENT_BOUND)
          .pollInterval(Duration.ofSeconds(2))
          .until(() -> {
            client.startLibraryScan(moviesLibraryId);
            return received(socket, "status again");
          });
      assertThat(
              socket
                  .nextMessageFor("status again")
                  .at("/payload/data/libraryStatusChanged/id")
                  .asString())
          .as("library of the status change after NATS returned")
          .isEqualTo(moviesLibraryId);
    }
  }

  @Test
  @DisplayName(
      "Should add the movie without a scan when a file appears in the watched library folder")
  void shouldAddTheMovieWithoutAScanWhenAFileAppearsInTheWatchedLibraryFolder() throws IOException {
    var scanBefore =
        await()
            .atMost(DEPLOYMENT_BOUND)
            .pollInterval(Duration.ofSeconds(1))
            .until(
                () -> client.libraryScan(moviesLibraryId), scan -> scan.status().equals("HEALTHY"));

    Files.copy(FIXTURE, MEDIA.resolve(ADDED_MOVIE));

    // The library watcher reports a file once the file has gone 30 s without a change.
    await()
        .atMost(DEPLOYMENT_BOUND)
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> client.movieTitles(moviesLibraryId), titles -> titles.contains("Sintel"));
    assertThat(client.libraryScan(moviesLibraryId))
        .as("scan of the library after the movie appeared")
        .isEqualTo(scanBefore);
  }

  private Player startPlayback() {
    return startPlayback(mediaFileId);
  }

  private Player startPlayback(String playedFileId) {
    var playback = client.startPlayback(playedFileId, StreamarrClient.Delivery.HLS);
    playbackSessionIds.add(playback.id());
    return Player.start(client, playback.streamUrl());
  }

  // NATS carries no wake-up, so the scan and the new file's probe run on this server's own checks.
  // With the worker stopped, the scan's probe waits and playback requests the file's first probe.
  // The watcher stays stopped, so only the scan can add the file.
  private void scanAndPlayTheFileTheScanAdds() throws IOException {
    destroyThePlaybackSessions();
    var scanBefore = client.libraryScan(moviesLibraryId);
    compose.stop(WATCHER);
    try {
      var scannedFileId = scanWithoutAWorker();
      awaitPlayableDeployment();
      var player = startPlayback(scannedFileId);

      player.initializationSegment();
      assertThat(player.nextSegment())
          .as("segment of the file that the scan added while NATS is stopped")
          .isInstanceOf(StreamResponse.Delivered.class);
      await()
          .atMost(DEPLOYMENT_BOUND)
          .pollInterval(Duration.ofSeconds(1))
          .until(() -> client.libraryScan(moviesLibraryId), scan -> scan.finishedAfter(scanBefore));
    } finally {
      compose.start(WATCHER);
    }
  }

  // Without a worker, playback refuses a file that has no probe outcome. It first raises the probe
  // that the scan stored to playback priority, which the worker sees once it returns.
  private String scanWithoutAWorker() throws IOException {
    compose.stop(WORKER);
    try {
      await()
          .atMost(DEPLOYMENT_BOUND)
          .pollInterval(Duration.ofSeconds(1))
          .until(() -> !client.canPlay());
      Files.copy(FIXTURE, MEDIA.resolve(SCANNED_MOVIE));

      assertThat(client.startLibraryScan(moviesLibraryId)).as("errors starting the scan").isEmpty();
      var scannedFileId = client.awaitMediaFile(moviesLibraryId, "Elephants Dream");

      assertThat(client.refusedPlayback(scannedFileId))
          .as("errors refusing playback of the scanned file without a worker")
          .containsExactly("MediaFileProbeNotReadyError");
      assertThat(pendingProbePriority(scannedFileId))
          .as("priority of the scanned file's pending probe before the worker returns")
          .isGreaterThanOrEqualTo(Priority.HIGH);
      return scannedFileId;
    } finally {
      compose.start(WORKER);
    }
  }

  private static int pendingProbePriority(String mediaFileId) {
    var priority =
        compose.exec(
            POSTGRES,
            "psql",
            "--username=streamarr",
            "--dbname=streamarr",
            "--tuples-only",
            "--no-align",
            "--command=SELECT priority FROM scheduled_tasks WHERE task_name = '"
                + MediaProbeTask.NAME
                + "' AND task_instance = '"
                + UUID.fromString(mediaFileId)
                + "'");
    return Integer.parseInt(priority.strip());
  }

  private static void awaitPlayableDeployment() {
    await().atMost(DEPLOYMENT_BOUND).pollInterval(Duration.ofSeconds(1)).until(client::canPlay);
  }

  // Begins the outage now and ends it after OUTAGE; the future completes when it has ended.
  private static CompletableFuture<Void> outage(Runnable begin, Runnable end) {
    begin.run();
    return CompletableFuture.runAsync(
        end, CompletableFuture.delayedExecutor(OUTAGE.toMillis(), TimeUnit.MILLISECONDS));
  }

  // A job attempt's FFmpeg writes fragmented MP4. The worker's other FFmpeg runs write framecrc.
  private static List<String> jobAttemptProcesses() {
    return compose
        .exec(WORKER, "ps", "-eo", "pid=,comm=,args=")
        .lines()
        .map(String::strip)
        .filter(process -> process.split("\\s+")[1].equals("ffmpeg"))
        .filter(process -> process.contains(" -f mp4 "))
        .toList();
  }

  private static List<String> endedOperations(GraphQlTransportWsTestClient socket) {
    return socket.receivedMessages().stream()
        .filter(message -> List.of("error", "complete").contains(message.path("type").asString()))
        .map(message -> message.path("id").asString())
        .toList();
  }

  private static boolean isDeliveredOrRetried(StreamResponse response) {
    return response instanceof StreamResponse.Delivered || response.retried();
  }

  // The type and error code of the message that ends the operation, after the changes before it.
  private static String ending(GraphQlTransportWsTestClient socket, String operationId) {
    var message = socket.nextMessageFor(operationId);
    while (message.path("type").asString().equals("next")) {
      message = socket.nextMessageFor(operationId);
    }

    return message.path("type").asString()
        + " "
        + message.at("/payload/0/extensions/code").asString();
  }

  private static boolean received(GraphQlTransportWsTestClient socket, String operationId) {
    return socket.receivedMessages().stream()
        .anyMatch(message ->
            message.path("id").asString().equals(operationId)
                && message.path("type").asString().equals("next"));
  }
}
