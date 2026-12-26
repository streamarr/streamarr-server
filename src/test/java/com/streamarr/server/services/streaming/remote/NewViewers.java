package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.pqDeclaration;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.ProbeFixture.hdr10HevcProbe;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.events.RequestedVariantWithoutAWorkerEvent;
import com.streamarr.server.services.streaming.events.VariantRecoveryExhaustedEvent;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.ReportPlaybackFormatFailureCommand;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.OptionalDouble;

/** Viewers who start playback through the service that the mutation calls. */
final class NewViewers {

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final BegunWaits begunWaits = new BegunWaits();
  private final PlaybackSessionService playbackSessions;
  private final Choice choice;
  private StartPlaybackSessionCommand lastStarted;

  /** What the viewers play, on which client, and what the server's upload budget leaves them. */
  private record Choice(
      VideoQuality quality,
      MediaProbe source,
      ClientCapabilityDeclaration client,
      UploadBudget uploadBudget) {

    static Choice ofAnEncode(VideoQuality quality, UploadBudget uploadBudget) {
      return onAnH264Player(quality, "hevc", uploadBudget);
    }

    private static Choice onAnH264Player(
        VideoQuality quality, String videoCodec, UploadBudget uploadBudget) {
      return new Choice(
          quality,
          defaultProbeBuilder().videoCodec(videoCodec).framerate(OptionalDouble.of(24)).build(),
          defaultDeclarationBuilder().build(),
          uploadBudget);
    }
  }

  /** Viewers who chose 480p. */
  NewViewers(FakeWorkerPlayback playback) {
    this(playback, playback.wakes());
  }

  /** As {@link #NewViewers(FakeWorkerPlayback)}, with starts that wait on these wakes. */
  NewViewers(FakeWorkerPlayback playback, VariantWakes wakes) {
    this(playback, wakes, Choice.ofAnEncode(VideoQuality.MEDIUM_480P, UploadBudgetFixture.OFF));
  }

  /** Viewers in Auto, whose playlist lists 480p first and 360p last, under this upload budget. */
  static NewViewers inAuto(FakeWorkerPlayback playback, UploadBudget uploadBudget) {
    return new NewViewers(
        playback, playback.wakes(), Choice.ofAnEncode(VideoQuality.AUTO, uploadBudget));
  }

  /** Viewers in Auto, whose playlist lists a copy above encoded variants of 480p and 360p. */
  static NewViewers ofACopyAboveLowerVariants(
      FakeWorkerPlayback playback, UploadBudget uploadBudget) {
    return new NewViewers(
        playback, playback.wakes(), Choice.onAnH264Player(VideoQuality.AUTO, "h264", uploadBudget));
  }

  /**
   * Viewers in Auto whose HDR10 copy lists no lower variants, because the workers write no PQ. This
   * upload budget decides whether an SDR encode replaces the copy (ADR 0104).
   */
  static NewViewers ofAnHdrCopy(FakeWorkerPlayback playback, UploadBudget uploadBudget) {
    var viewers =
        new NewViewers(
            playback,
            playback.wakes(),
            new Choice(VideoQuality.AUTO, hdr10HevcProbe(), pqDeclaration(), uploadBudget));
    playback.announceTo(viewers::hear);
    return viewers;
  }

  private NewViewers(FakeWorkerPlayback playback, VariantWakes wakes, Choice choice) {
    this.choice = choice;
    var probeResults = new FakeMediaFileContainerInfoRepository();
    probeResults.setDefaultProbe(choice.source());
    playbackSessions =
        playbackServiceBuilder(
                playback
                    .streamSessionServiceBuilder(meters)
                    .uploadBudget(choice.uploadBudget())
                    .mediaFileRepository(mediaFiles)
                    .playbackProbeService(playbackProbeServiceBuilder(probeResults).build())
                    .variantWakes(new SignaledWakes(wakes, begunWaits))
                    .build())
            .build();
  }

  // As the server's listeners do.
  private void hear(Object event) {
    switch (event) {
      case RequestedVariantWithoutAWorkerEvent missing ->
          playbackSessions.onRequestedVariantWithoutAWorker(missing);
      case VariantRecoveryExhaustedEvent exhausted ->
          playbackSessions.onVariantRecoveryExhausted(exhausted);
      default -> {
        // No test of these viewers needs the other events.
      }
    }
  }

  BoundedTask<Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection>> start() {
    var mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    var command =
        startPlaybackBuilder()
            .mediaFileId(mediaFile.getId())
            .options(StreamingOptions.builder().quality(choice.quality()).build())
            .capabilityDeclaration(choice.client())
            .build();
    lastStarted = command;
    return BoundedTask.start(() -> playbackSessions.start(command));
  }

  /** A start that no worker answers, because a worker with a free place takes it. */
  void startOnAFreePlace() throws Exception {
    try (var start = start()) {
      accepted(start.await(BOUND));
    }
  }

  /** A start that waits for a worker's answer when this returns. */
  BoundedTask<Outcome<PlaybackSessionSnapshot, StartPlaybackSessionRejection>> waitingStart() {
    var start = start();
    begunWaits.awaitNext();
    return start;
  }

  /** Returns once the start has looked for room again and waits again. */
  void awaitNextWait() {
    begunWaits.awaitNext();
  }

  /** The stream session that plays for the viewer who started last. */
  StreamSession playing() {
    return readyIn(playbackSessions.access(requestOfTheLastStarted()).orElseThrow());
  }

  /** The player of the viewer who started last rejects what plays now. */
  void rejectWhatPlays() {
    playbackSessions
        .reportFormatFailure(
            ReportPlaybackFormatFailureCommand.builder()
                .playbackSessionId(lastStarted.playbackSessionId())
                .streamSessionId(playing().getStreamSessionId())
                .identity(lastStarted.identity())
                .reason(PlaybackFormatFailure.DECODE_ERROR)
                .build())
        .orElseThrow();
  }

  private static StreamSession readyIn(PlaybackSessionSnapshot snapshot) {
    if (snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)) {
      return session;
    }

    throw new AssertionError("Expected a ready format attempt: " + snapshot.currentFormatAttempt());
  }

  private PlaybackSessionRequest requestOfTheLastStarted() {
    return PlaybackSessionRequest.builder()
        .playbackSessionId(lastStarted.playbackSessionId())
        .identity(lastStarted.identity())
        .build();
  }

  void closeTheLastStarted() {
    playbackSessions.close(requestOfTheLastStarted());
  }

  void shutDown() {
    playbackSessions.close();
  }

  double capacityRefusals() {
    return meters.find("streamarr.streaming.capacity_refusals").counters().stream()
        .mapToDouble(Counter::count)
        .sum();
  }
}
