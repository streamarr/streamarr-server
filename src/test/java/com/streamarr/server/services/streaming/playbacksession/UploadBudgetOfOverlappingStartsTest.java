package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.exceptions.PlaybackSessionClosedException;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.StreamingRigFixture.StreamingRig;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.ServerUploadBudget;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Each viewer plays an Auto encode that lists 480p first (1.625 Mb/s with audio), then 1080p, 720p
 * (3.125 Mb/s) and 360p (0.925 Mb/s). 80% of 4 Mb/s holds 480p beside 360p, and not 480p twice.
 */
@Tag("UnitTest")
@DisplayName("Upload Budget Of Overlapping Starts Tests")
class UploadBudgetOfOverlappingStartsTest {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final StreamingProperties properties =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeRuntimeStreamSessionRegistry registry = new FakeRuntimeStreamSessionRegistry();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private final FakeTranscodeExecutor executor = new FakeTranscodeExecutor();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final UploadBudgetSettings settings = new UploadBudgetSettings();
  private final StreamingRig rig =
      StreamingRigFixture.streamingRigBuilder()
          .transcodeExecutor(executor)
          .segmentStore(segments)
          .properties(properties)
          .runtimeRegistry(registry)
          .heldRequests(executor.heldSegmentRequests())
          .build();
  private final ServerUploadBudget uploadBudget =
      ServerUploadBudget.builder()
          .serverSettings(
              new ServerSettingsService(
                  new FakeAuthorizationService(accountScopedBuilder().build()), settings, _ -> {}))
          .runtimeRegistry(registry)
          .producerLifecycle(rig.lifecycle())
          .otherInstances(Map::of)
          .properties(properties)
          .meterRegistry(meters)
          .build();
  private final PlaybackSessionService playback =
      playbackServiceBuilder(
              streamSessionServiceBuilder()
                  .uploadBudget(uploadBudget)
                  .mediaFileRepository(mediaFiles)
                  .connectedWorkers(executor)
                  .segmentStore(segments)
                  .playbackProbeService(playbackProbeServiceBuilder(probes).build())
                  .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
                  .qualityLadderService(new QualityLadderService())
                  .properties(properties)
                  .authorityGate(new FakePlaybackAuthorityGate())
                  .runtimeRegistry(registry)
                  .producerLifecycle(rig.lifecycle())
                  .deliveryCoordinator(rig.coordinator())
                  .unservedSegments(rig.unservedSegments())
                  .meterRegistry(meters)
                  .build())
          .build();

  @BeforeEach
  void encodeTheSource() {
    probes.setDefaultProbe(defaultProbeBuilder().videoCodec("hevc").build());
  }

  @Test
  @DisplayName(
      "Should start and list only 360p for both viewers when the second one starts before the first"
          + " start reads the upload budget")
  void shouldStartAndListOnly360pForBothWhenTheSecondStartsBeforeTheFirstReadsTheBudget() {
    var both = startASecondViewerBeforeTheFirstStartReadsTheUploadBudget();

    assertThat(both)
        .hasSize(2)
        .allSatisfy(session -> {
          assertThat(startedVariantsOf(session)).containsExactly("360p");
          assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
        });
  }

  @Test
  @DisplayName("Should list 480p again when both viewers of overlapping starts play 360p")
  void shouldList480pAgainWhenBothViewersOfOverlappingStartsPlay360p() {
    var both = startASecondViewerBeforeTheFirstStartReadsTheUploadBudget();

    both.forEach(this::play360p);

    assertThat(both)
        .hasSize(2)
        .allSatisfy(session ->
            assertThat(listedVariants(session))
                .containsExactly("480p/stream.m3u8", "360p/stream.m3u8"));
  }

  @Test
  @DisplayName(
      "Should start and list only 360p for both viewers when their overlapping starts share the last"
          + " free job slot and a third viewer keeps a left variant")
  void shouldStartAndListOnly360pForBothWhenTheyShareTheLastJobSlotBesideALeftVariant() {
    // 80% of 3 Mb/s holds 360p twice, and not 480p beside 360p. The viewer on the local network
    // does not count. The second start takes the last slot, and the first one the left variant's.
    settings.enterMegabitsPerSecond(3);
    executor.limitJobSlots(3);
    var localNetworkSession = startWatchingOver(NetworkRoute.LOCAL_NETWORK);
    play480p(localNetworkSession);
    switchTo720p(localNetworkSession);

    var both = startASecondViewerBeforeTheFirstStartReadsTheUploadBudget();

    assertThat(both)
        .hasSize(2)
        .allSatisfy(session -> {
          assertThat(startedVariantsOf(session)).containsExactly("360p");
          assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
        });
  }

  @Test
  @DisplayName(
      "Should start and list only 360p when another viewer's switch to 720p takes the last free job"
          + " slot before the start reads the upload budget")
  void shouldStartAndListOnly360pWhenAnotherViewersSwitchTakesTheLastJobSlotDuringTheStart() {
    // The start takes the job slot of the 480p that the other viewer leaves.
    executor.limitJobSlots(2);
    var switching = startWatching();
    play480p(switching);
    settings.beforeNextRead(() -> switchTo720p(switching));

    var session = startWatching();

    assertThat(startedVariantsOf(session)).containsExactly("360p");
    assertThat(listedVariants(session)).containsExactly("360p/stream.m3u8");
  }

  private List<StreamSession> startASecondViewerBeforeTheFirstStartReadsTheUploadBudget() {
    var second = new AtomicReference<StreamSession>();
    settings.beforeNextRead(() -> second.set(startWatching()));
    var first = startWatching();
    return List.of(first, second.get());
  }

  /** A step of a start during which the server shuts down. */
  private enum Step {
    BEFORE_THE_STREAM_SESSION_EXISTS {
      @Override
      void during(UploadBudgetOfOverlappingStartsTest server, Runnable shutdown) {
        server.executor.runBeforeNextDecisionEncoderRead(shutdown);
      }
    },
    BEFORE_THE_START_READS_THE_UPLOAD_BUDGET {
      @Override
      void during(UploadBudgetOfOverlappingStartsTest server, Runnable shutdown) {
        server.settings.beforeNextRead(shutdown);
      }
    };

    abstract void during(UploadBudgetOfOverlappingStartsTest server, Runnable shutdown);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Step.class)
  @DisplayName("Should count nothing for a start when the server shuts down during it")
  void shouldCountNothingForAStartWhenTheServerShutsDownDuringIt(Step step) {
    step.during(this, playback::closeAll);

    assertThat(catchThrowable(this::startWatching))
        .isInstanceOf(PlaybackSessionClosedException.class);
    assertThatNothingCounts();
  }

  @Test
  @DisplayName(
      "Should count nothing for a start when the server shuts down between the start of its job"
          + " attempt and the end of the start")
  void shouldCountNothingForAStartWhenTheServerShutsDownAfterItsJobAttemptStarts()
      throws Exception {
    // The start holds its session mutex here, so the shutdown waits before it ends the stream
    // session.
    var shutdown = new AtomicReference<BoundedTask<Void>>();
    var registeredWhileItWaits = new ArrayList<StreamSession>();
    executor.afterEachStart(_ -> {
      shutdown.set(BoundedTask.start(playback::closeAll));
      await().atMost(BOUND).until(shutdown.get()::isWaiting);
      registeredWhileItWaits.addAll(registry.findAll());
    });

    assertThat(catchThrowable(this::startWatching))
        .isInstanceOf(PlaybackSessionClosedException.class);
    shutdown.get().await(BOUND);
    assertThat(registeredWhileItWaits).hasSize(1);
    assertThatNothingCounts();
  }

  private void assertThatNothingCounts() {
    assertThat(internetStreamsBitrate()).isZero();
    assertThat(registry.findAll()).isEmpty();
    assertThat(executor.getRunningCount()).isZero();
  }

  private StreamSession startWatching() {
    return startWatchingOver(NetworkRoute.INTERNET);
  }

  private StreamSession startWatchingOver(NetworkRoute route) {
    var file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    var command = startPlaybackBuilder().mediaFileId(file.getId()).networkRoute(route).build();
    var attempt = acceptedPlayback(playback.start(command)).currentFormatAttempt();
    return ((PlaybackFormatAttempt.Ready) attempt).session();
  }

  private void play360p(StreamSession session) {
    request(session, "360p", "360p/segment0.m4s");
  }

  private void play480p(StreamSession session) {
    rig.lifecycle().completeVariantSwitch(request(session, "480p", "480p/segment0.m4s"));
  }

  // The player left 480p, which runs until it receives a 720p segment (ADR 0089).
  private void switchTo720p(StreamSession session) {
    request(session, "720p", "720p/segment1.m4s");
    assertThat(session.getVariantHandles()).containsOnlyKeys("480p", "720p");
  }

  private SegmentRequest request(StreamSession session, String variant, String segment) {
    return rig.lifecycle().prepareRequestedVariant(session.getRegistration(), variant, segment);
  }

  private List<String> startedVariantsOf(StreamSession session) {
    return executor.getStartedRequests().stream()
        .filter(started -> started.registration().equals(session.getRegistration()))
        .map(TranscodeRequest::variantLabel)
        .toList();
  }

  private List<String> listedVariants(StreamSession session) {
    return new HlsPlaylistService(properties, uploadBudget)
        .generateMultivariantPlaylist(session, "t")
        .lines()
        .filter(line -> !line.startsWith("#"))
        .map(line -> line.substring(0, line.indexOf('?')))
        .toList();
  }

  private double internetStreamsBitrate() {
    return meters.get("streamarr.streaming.internet_streams_bitrate").gauge().value();
  }

  /** Only the upload budget reads these settings, which start at 4 Mb/s. */
  private static final class UploadBudgetSettings extends FakeServerSettingsRepository {

    private final AtomicReference<Runnable> beforeNextRead = new AtomicReference<>();

    private UploadBudgetSettings() {
      enterMegabitsPerSecond(4);
    }

    private void enterMegabitsPerSecond(int uploadSpeed) {
      super.findAll().getFirst().setInternetUploadMegabitsPerSecond(uploadSpeed);
    }

    private void beforeNextRead(Runnable callback) {
      beforeNextRead.set(callback);
    }

    @Override
    public List<ServerSettings> findAll() {
      Optional.ofNullable(beforeNextRead.getAndSet(null)).ifPresent(Runnable::run);
      return super.findAll();
    }
  }
}
