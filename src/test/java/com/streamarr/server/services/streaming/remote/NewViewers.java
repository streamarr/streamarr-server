package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.remote.FakeWorkerPlayback.BOUND;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.VariantWakes;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionRequest;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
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

  /** What the viewers play, and what the server's upload budget leaves them. */
  private record Choice(VideoQuality quality, MediaProbe source, UploadBudget uploadBudget) {

    static Choice ofAnEncode(VideoQuality quality, UploadBudget uploadBudget) {
      return new Choice(quality, sourceAt24("hevc"), uploadBudget);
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
        playback,
        playback.wakes(),
        new Choice(VideoQuality.AUTO, sourceAt24("h264"), uploadBudget));
  }

  // The viewers' player plays H.264 alone.
  private static MediaProbe sourceAt24(String videoCodec) {
    return defaultProbeBuilder().videoCodec(videoCodec).framerate(OptionalDouble.of(24)).build();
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

  void closeTheLastStarted() {
    playbackSessions.close(
        PlaybackSessionRequest.builder()
            .playbackSessionId(lastStarted.playbackSessionId())
            .identity(lastStarted.identity())
            .build());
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
