package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.captionTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.pgsTrack;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fixtures.LoopbackProbeWorker;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.support.BoundedTask;
import com.streamarr.transcode.v1.CancelSubtitleExtractionCommand;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.VideoStreamCaptions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Remote subtitle extractor")
class RemoteSubtitleExtractorTest {

  private static final Duration BOUND = Duration.ofSeconds(5);
  // The server starts the timeout once it sends the start command, and the test worker never ends
  // the attempt on its own, so the attempt always reaches the timeout.
  private static final Duration ELAPSED_TIMEOUT = Duration.ofNanos(1);

  private static final WorkerSessionServerConfiguration CONFIGURATION =
      serverConfigurationBuilder().build();

  @TempDir Path tempDir;

  @ParameterizedTest(name = "{0}")
  @MethodSource("extractorsWithoutARequiredPart")
  @DisplayName(
      "Should refuse to build the extractor when it is given no worker sessions, source namespace,"
          + " source root or document store")
  void shouldRefuseToBuildTheExtractorWhenItIsGivenNoSessionsSourceNamespaceSourceRootOrStore(
      BiFunction<WorkerSessions, Path, RemoteSubtitleExtractor.RemoteSubtitleExtractorBuilder>
          builderWithoutThePart,
      String parameter)
      throws Exception {
    try (var sessions = sessions(new WorkerSessionServer(CONFIGURATION))) {
      var extractor = builderWithoutThePart.apply(sessions, sourceRoot());

      assertThatNullPointerException()
          .isThrownBy(extractor::build)
          .withMessage(parameter + " is marked non-null but is null");
    }
  }

  static Stream<Arguments> extractorsWithoutARequiredPart() {
    return Stream.of(
        arguments(
            named(
                "no worker sessions",
                without(
                    (_, root) ->
                        RemoteSubtitleExtractor.builder()
                            .sourceNamespaceId(SOURCE_NAMESPACE_ID)
                            .sourceRoot(root)
                            .documentStore(documentsBeside(root)))),
            "sessions"),
        arguments(
            named(
                "no source namespace",
                without(
                    (sessions, root) ->
                        RemoteSubtitleExtractor.builder()
                            .sessions(sessions)
                            .sourceRoot(root)
                            .documentStore(documentsBeside(root)))),
            "sourceNamespaceId"),
        arguments(
            named(
                "no source root",
                without(
                    (sessions, root) ->
                        RemoteSubtitleExtractor.builder()
                            .sessions(sessions)
                            .sourceNamespaceId(SOURCE_NAMESPACE_ID)
                            .documentStore(documentsBeside(root)))),
            "sourceRoot"),
        arguments(
            named(
                "no document store",
                without(
                    (sessions, root) ->
                        RemoteSubtitleExtractor.builder()
                            .sessions(sessions)
                            .sourceNamespaceId(SOURCE_NAMESPACE_ID)
                            .sourceRoot(root))),
            "documentStore"));
  }

  // Gives each lambda its type, which named() cannot infer.
  private static BiFunction<
          WorkerSessions, Path, RemoteSubtitleExtractor.RemoteSubtitleExtractorBuilder>
      without(
          BiFunction<WorkerSessions, Path, RemoteSubtitleExtractor.RemoteSubtitleExtractorBuilder>
              builder) {
    return builder;
  }

  @Test
  @DisplayName(
      "Should have no free capacity until an extracting worker connects when no worker is connected")
  void shouldHaveNoFreeCapacityUntilAnExtractingWorkerConnectsWhenNoWorkerIsConnected()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      var extractor = extractor(sessions);

      assertThat(extractor.hasFreeCapacity()).isFalse();
      try (var _ = extractingWorker(server, sessions)) {
        assertThat(extractor.hasFreeCapacity()).isTrue();
      }
    }
  }

  @Test
  @DisplayName(
      "Should have no free capacity when the connected worker advertises no subtitle extraction")
  void shouldHaveNoFreeCapacityWhenTheConnectedWorkerAdvertisesNoSubtitleExtraction()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var _ = probeOnlyWorker(server, sessions)) {
        assertThat(extractor(sessions).hasFreeCapacity()).isFalse();
      }
    }
  }

  @Test
  @DisplayName(
      "Should have free capacity when a connected worker advertises the current version with a"
          + " free unit")
  void shouldHaveFreeCapacityWhenAConnectedWorkerAdvertisesTheCurrentVersionWithAFreeUnit()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var _ = extractingWorker(server, sessions)) {
        assertThat(extractor(sessions).hasFreeCapacity()).isTrue();
      }
    }
  }

  @Test
  @DisplayName(
      "Should refuse the attempt without free capacity when the worker sessions are not started")
  void shouldRefuseTheAttemptWithoutFreeCapacityWhenTheWorkerSessionsAreNotStarted()
      throws Exception {
    try (var sessions = sessions(new WorkerSessionServer(CONFIGURATION))) {
      var extractor = extractor(sessions);
      var attempt = attempt();
      assertRefusedAsNotStarted(extractor, attempt);

      sessions.start();
      sessions.close();

      assertRefusedAsNotStarted(extractor, attempt);
    }
  }

  private static void assertRefusedAsNotStarted(
      RemoteSubtitleExtractor extractor, SubtitleExtractionAttempt attempt) {
    assertThat(extractor.hasFreeCapacity()).isFalse();
    assertThatIllegalStateException()
        .isThrownBy(() -> extractor.extract(attempt))
        .withMessage("Worker session server is not started");
  }

  @Test
  @DisplayName("Should send the attempt's source and tracks when a worker takes the attempt")
  void shouldSendTheAttemptsSourceAndTracksWhenAWorkerTakesTheAttempt() throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var _ = BoundedTask.start(() -> extractor.extract(attempt))) {
          var start = worker.nextResponse().getStartSubtitleExtraction();

          assertThat(start.getRequest())
              .isEqualTo(
                  SubtitleExtractionRequest.newBuilder()
                      .setSubtitleExtractionAttemptId(toProto(attempt.attemptId()))
                      .setSubtitleExtractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                      .setSource(
                          MediaSourceRef.newBuilder()
                              .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                              .setRelativeKey("film.mkv"))
                      .addTracks(protoTrack().setStreamIndex(2).setLanguage("en"))
                      .addTracks(
                          protoTrack().setStreamIndex(3).setLanguage("ar").setRightToLeft(true))
                      .addTracks(protoTrack().setStreamIndex(5))
                      .build());
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should name the subtitle file by its key in the source namespace when a track reads a"
          + " subtitle file")
  void shouldNameTheSubtitleFileByItsKeyInTheSourceNamespaceWhenATrackReadsASubtitleFile()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var subtitleFile = FilepathCodec.encode(sourceRoot().resolve("film.fr.srt"));
        var attempt =
            attemptReading(
                SubtitleExtractionTrack.builder()
                    .trackNumber(0)
                    .source(new SubtitleTrackSource.SubtitleFile(URI.create(subtitleFile)))
                    .languageTag(Optional.of("fr"))
                    .build());

        try (var _ = BoundedTask.start(() -> extractor.extract(attempt))) {
          var start = worker.nextResponse().getStartSubtitleExtraction();

          assertThat(start.getRequest().getTracksList())
              .containsExactly(
                  protoTrack()
                      .setSubtitleFile(
                          MediaSourceRef.newBuilder()
                              .setSourceNamespaceId(toProto(SOURCE_NAMESPACE_ID))
                              .setRelativeKey("film.fr.srt"))
                      .setLanguage("fr")
                      .build());
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should send the video stream's captions at version 2 when a worker of version 2 takes an"
          + " attempt that lists them")
  void shouldSendTheVideoStreamsCaptionsAtVersion2WhenAWorkerOfVersion2TakesAnAttemptThatListsThem()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker =
          extractingWorker(
              server,
              sessions,
              List.of(
                  SubtitleExtractionVersion.TEXT_SUBTITLES, SubtitleExtractionVersion.CAPTIONS))) {
        var extractor = extractor(sessions);
        var attempt =
            attemptAt(
                SubtitleExtractionVersion.CAPTIONS,
                captionTrack(0, 0).languageTag(Optional.of("en")).build());

        try (var _ = BoundedTask.start(() -> extractor.extract(attempt))) {
          var request = worker.nextResponse().getStartSubtitleExtraction().getRequest();

          assertThat(request.getSubtitleExtractionVersion())
              .isEqualTo(SubtitleExtractionVersion.CAPTIONS);
          assertThat(request.getTracksList())
              .containsExactly(
                  protoTrack()
                      .setVideoStreamCaptions(
                          VideoStreamCaptions.newBuilder().setVideoStreamIndex(0))
                      .setLanguage("en")
                      .build());
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should send each PGS track by its stream index at version 3 when a worker of version 3 takes"
          + " an attempt that lists one")
  void shouldSendEachPgsTrackByItsStreamIndexAtVersion3WhenAWorkerOfVersion3TakesAnAttempt()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker =
          extractingWorker(
              server,
              sessions,
              List.of(
                  SubtitleExtractionVersion.TEXT_SUBTITLES,
                  SubtitleExtractionVersion.CAPTIONS,
                  SubtitleExtractionVersion.PGS_TRACKS))) {
        var extractor = extractor(sessions);
        var attempt =
            attemptAt(
                SubtitleExtractionVersion.PGS_TRACKS,
                inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
                pgsTrack(1, 3).languageTag(Optional.of("de")).build());

        try (var _ = BoundedTask.start(() -> extractor.extract(attempt))) {
          var request = worker.nextResponse().getStartSubtitleExtraction().getRequest();

          assertThat(request.getSubtitleExtractionVersion())
              .isEqualTo(SubtitleExtractionVersion.PGS_TRACKS);
          assertThat(request.getTracksList())
              .containsExactly(
                  protoTrack().setStreamIndex(2).setLanguage("en").build(),
                  protoTrack().setStreamIndex(3).setLanguage("de").build());
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should leave an attempt that lists a PGS track untaken without a command when the only"
          + " worker advertises versions 1 and 2")
  void shouldLeaveAnAttemptThatListsAPgsTrackUntakenWhenTheOnlyWorkerAdvertisesVersions1And2()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker =
          extractingWorker(
              server,
              sessions,
              List.of(
                  SubtitleExtractionVersion.TEXT_SUBTITLES, SubtitleExtractionVersion.CAPTIONS))) {
        var extractor = extractor(sessions);
        var attempt = attemptAt(SubtitleExtractionVersion.PGS_TRACKS, pgsTrack(0, 2).build());

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(extraction.await(BOUND)).isEmpty();
        }

        assertThat(worker.hasNoResponse()).isTrue();
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksThatBreakTheRequestRules")
  @DisplayName(
      "Should fail the attempt as an invalid request without contacting a worker when its tracks"
          + " break the request rules")
  void shouldFailTheAttemptAsAnInvalidRequestWithoutContactingAWorkerWhenItsTracksBreakTheRules(
      Function<Path, List<SubtitleExtractionTrack>> tracksUnder) throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt =
            attemptReading(tracksUnder.apply(sourceRoot()).toArray(SubtitleExtractionTrack[]::new));

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(extraction.await(BOUND))
              .contains(
                  new SubtitleExtractionAttemptEnd.Reported(
                      new SubtitleExtractionOutcome.Failed(
                          SubtitleExtractionFailureReason.INVALID_REQUEST)));
        }

        assertThat(worker.hasNoResponse()).isTrue();
        assertThat(extractor.hasFreeCapacity()).isTrue();
      }
    }
  }

  static Stream<Arguments> tracksThatBreakTheRequestRules() {
    Function<Path, List<SubtitleExtractionTrack>> overTheTrackLimit =
        _ ->
            IntStream.rangeClosed(0, SubtitleReportLimits.TRACK_LIMIT)
                .mapToObj(trackNumber -> inFileTrack(trackNumber, trackNumber).build())
                .toList();
    Function<Path, List<SubtitleExtractionTrack>> twoTracksOfOneStream =
        _ ->
            List.of(
                inFileTrack(0, 2).build(),
                inFileTrack(1, 2).languageTag(Optional.of("en")).build());
    Function<Path, List<SubtitleExtractionTrack>> twoTracksOfOneSubtitleFile =
        sourceRoot -> {
          var file =
              new SubtitleTrackSource.SubtitleFile(
                  URI.create(FilepathCodec.encode(sourceRoot.resolve("film.fr.srt"))));
          return List.of(
              SubtitleExtractionTrack.builder().trackNumber(0).source(file).build(),
              SubtitleExtractionTrack.builder()
                  .trackNumber(1)
                  .source(file)
                  .rightToLeft(true)
                  .build());
        };
    return Stream.of(
        arguments(named("257 text tracks", overTheTrackLimit)),
        arguments(named("two tracks read one stream", twoTracksOfOneStream)),
        arguments(named("two tracks read one subtitle file", twoTracksOfOneSubtitleFile)));
  }

  @Test
  @DisplayName("Should have no free capacity when the worker's only unit runs an attempt")
  void shouldHaveNoFreeCapacityWhenTheWorkersOnlyUnitRunsAnAttempt() throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var _ = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          assertThat(extractor.hasFreeCapacity()).isFalse();
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should end the attempt without a report and free the unit when the worker ends the attempt"
          + " without a report")
  void shouldEndTheAttemptWithoutAReportAndFreeTheUnitWhenTheWorkerEndsTheAttemptWithoutAReport()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));

          assertThat(extraction.await(BOUND))
              .contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
          assertThat(extractor.hasFreeCapacity()).isTrue();
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should keep the worker session when its worker ends an attempt that the session does not"
          + " run")
  void shouldKeepTheWorkerSessionWhenItsWorkerEndsAnAttemptThatTheSessionDoesNotRun()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          worker.endSubtitleExtractionWithoutReport(toProto(UUID.randomUUID()));
          worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));

          assertThat(extraction.await(BOUND))
              .contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker to cancel and end the attempt without a report when the attempt"
          + " reaches the timeout")
  void shouldTellTheWorkerToCancelAndEndTheAttemptWithoutAReportWhenTheAttemptReachesTheTimeout()
      throws Exception {
    var configuration =
        serverConfigurationBuilder().subtitleExtractionTimeout(ELAPSED_TIMEOUT).build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          assertThat(extraction.await(BOUND))
              .contains(new SubtitleExtractionAttemptEnd.EndedWithoutReport());
          assertThat(withoutTarget(worker.nextResponse().getCancelSubtitleExtraction()))
              .isEqualTo(cancel(attempt));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should keep the unit taken until the worker ends the cancelled attempt and then run the next"
          + " attempt in it when an attempt times out")
  void
      shouldKeepTheUnitUntilTheWorkerEndsTheCancelledAttemptAndRunTheNextInItWhenAnAttemptTimesOut()
          throws Exception {
    var configuration =
        serverConfigurationBuilder().subtitleExtractionTimeout(ELAPSED_TIMEOUT).build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions = sessions(server, configuration)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();
        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();
          extraction.await(BOUND);
        }

        assertThat(worker.nextResponse().hasCancelSubtitleExtraction()).isTrue();

        assertThat(extractor.hasFreeCapacity()).isFalse();
        worker.endSubtitleExtractionWithoutReport(toProto(attempt.attemptId()));
        await().atMost(BOUND).until(extractor::hasFreeCapacity);
        var next = attempt();
        try (var _ = BoundedTask.start(() -> extractor.extract(next))) {
          assertThat(
                  worker
                      .nextResponse()
                      .getStartSubtitleExtraction()
                      .getRequest()
                      .getSubtitleExtractionAttemptId())
              .isEqualTo(toProto(next.attemptId()));
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should tell the worker to cancel and leave the attempt untaken when the server stops"
          + " waiting for it")
  void shouldTellTheWorkerToCancelAndLeaveTheAttemptUntakenWhenTheServerStopsWaitingForIt()
      throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          extraction.interrupt();

          assertThat(extraction.await(BOUND)).isEmpty();
          assertThat(withoutTarget(worker.nextResponse().getCancelSubtitleExtraction()))
              .isEqualTo(cancel(attempt));
        }
      }
    }
  }

  @Test
  @DisplayName("Should leave the attempt untaken when the worker session ends during the attempt")
  void shouldLeaveTheAttemptUntakenWhenTheWorkerSessionEndsDuringTheAttempt() throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var attempt = attempt();

        try (var extraction = BoundedTask.start(() -> extractor.extract(attempt))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          worker.disconnect();

          assertThat(extraction.await(BOUND)).isEmpty();
        }
      }
    }
  }

  @Test
  @DisplayName("Should leave the attempt untaken without a command when no worker has a free unit")
  void shouldLeaveTheAttemptUntakenWithoutACommandWhenNoWorkerHasAFreeUnit() throws Exception {
    var server = new WorkerSessionServer(CONFIGURATION);
    try (var sessions = sessions(server)) {
      sessions.start();
      try (var worker = extractingWorker(server, sessions)) {
        var extractor = extractor(sessions);
        var running = attempt();

        try (var _ = BoundedTask.start(() -> extractor.extract(running))) {
          assertThat(worker.nextResponse().hasStartSubtitleExtraction()).isTrue();

          try (var extraction = BoundedTask.start(() -> extractor.extract(attempt()))) {
            assertThat(extraction.await(BOUND)).isEmpty();
          }

          assertThat(worker.hasNoResponse()).isTrue();
          worker.endSubtitleExtractionWithoutReport(toProto(running.attemptId()));
        }
      }
    }
  }

  private static WorkerSessions sessions(WorkerSessionServer server) {
    return sessions(server, CONFIGURATION);
  }

  private static WorkerSessions sessions(
      WorkerSessionServer server, WorkerSessionServerConfiguration configuration) {
    return WorkerSessions.builder()
        .eventPublisher(new CapturingEventPublisher())
        .configuration(configuration)
        .listener(server)
        .segmentStore(new FakeSegmentStore())
        .meterRegistry(new SimpleMeterRegistry())
        .build();
  }

  private static LoopbackProbeWorker extractingWorker(
      WorkerSessionServer server, WorkerSessions sessions) throws Exception {
    return extractingWorker(server, sessions, List.of(SubtitleExtractionVersion.TEXT_SUBTITLES));
  }

  private static LoopbackProbeWorker extractingWorker(
      WorkerSessionServer server, WorkerSessions sessions, List<Integer> subtitleExtractionVersions)
      throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .probeVersion(ProbeVersion.CURRENT)
        .backgroundProbeCapacity(1)
        .subtitleExtractionVersions(subtitleExtractionVersions)
        .subtitleExtractionCapacity(1)
        .build();
  }

  private static LoopbackProbeWorker probeOnlyWorker(
      WorkerSessionServer server, WorkerSessions sessions) throws Exception {
    return LoopbackProbeWorker.builder()
        .sessions(sessions)
        .port(server.port())
        .probeVersion(ProbeVersion.CURRENT)
        .backgroundProbeCapacity(1)
        .build();
  }

  private RemoteSubtitleExtractor extractor(WorkerSessions sessions) throws IOException {
    return RemoteSubtitleExtractor.builder()
        .sessions(sessions)
        .sourceNamespaceId(SOURCE_NAMESPACE_ID)
        .sourceRoot(sourceRoot())
        .documentStore(documentsBeside(sourceRoot()))
        .build();
  }

  private static SubtitleDocumentStore documentsBeside(Path sourceRoot) {
    return new SubtitleDocumentStore(
        new SubtitleProperties(
            sourceRoot.resolveSibling("subtitles").toString(), Duration.ofHours(1)),
        new FakeServerSettingsRepository());
  }

  private Path sourceRoot() throws IOException {
    return Files.createDirectories(tempDir.resolve("movies"));
  }

  // Three tracks: an English one, an Arabic one that runs right to left, and one without a tag.
  private SubtitleExtractionAttempt attempt() throws IOException {
    return attemptReading(
        inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
        inFileTrack(1, 3).languageTag(Optional.of("ar")).rightToLeft(true).build(),
        inFileTrack(2, 5).build());
  }

  private SubtitleExtractionAttempt attemptReading(SubtitleExtractionTrack... tracks)
      throws IOException {
    return attemptAt(SubtitleExtractionVersion.TEXT_SUBTITLES, tracks);
  }

  private SubtitleExtractionAttempt attemptAt(
      int extractionVersion, SubtitleExtractionTrack... tracks) throws IOException {
    var source = sourceRoot().resolve("film.mkv");
    if (Files.notExists(source)) {
      Files.createFile(source);
    }

    return SubtitleExtractionAttempt.builder()
        .attemptId(UUID.randomUUID())
        .mediaFileId(UUID.randomUUID())
        .filepathUri(FilepathCodec.encode(source))
        .inputs(
            SubtitleExtractionInputs.builder()
                .snapshot(SubtitleExtractionFixture.SNAPSHOT)
                .extractionVersion(extractionVersion)
                .tracks(List.of(tracks))
                .build())
        .build();
  }

  // The domain and the worker contract both name a track SubtitleExtractionTrack.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.SubtitleExtractionTrack.Builder protoTrack() {
    return com.streamarr.transcode.v1.SubtitleExtractionTrack.newBuilder();
  }

  // The worker's boot identity is random, so the command is compared without its target.
  private static CancelSubtitleExtractionCommand cancel(SubtitleExtractionAttempt attempt) {
    return CancelSubtitleExtractionCommand.newBuilder()
        .setSubtitleExtractionAttemptId(toProto(attempt.attemptId()))
        .build();
  }

  private static CancelSubtitleExtractionCommand withoutTarget(
      CancelSubtitleExtractionCommand command) {
    return command.toBuilder().clearTarget().build();
  }
}
