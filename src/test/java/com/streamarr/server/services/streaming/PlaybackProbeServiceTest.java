package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.MediaFileContainerInfo;
import com.streamarr.server.domain.media.MediaFileStreamInfo;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbeAttemptFailure;
import com.streamarr.server.domain.task.ProbeInputs;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.ProbeState;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeLearnedStreamEndRepository;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.MutableClock;
import com.streamarr.server.fakes.MutableNanoClock;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.events.library.MediaFileProbeTaskRequested;
import com.streamarr.server.services.events.subtitle.PlayableMediaFileRequestedEvent;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.probe.PlaybackProbeClaims;
import com.streamarr.server.services.probe.ProbeAttemptEnds;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.ApplicationEventPublisher;

@Tag("UnitTest")
@DisplayName("Playback probe service")
class PlaybackProbeServiceTest {

  private static final Duration WAIT_LIMIT = Duration.ofSeconds(20);
  private static final ProbeInputs REQUESTED_INPUTS =
      new ProbeInputs(new SourceFileSnapshot(1000, Instant.EPOCH), ProbeVersion.CURRENT);

  private final UUID mediaFileId = UUID.randomUUID();
  private final MutableClock clock = new MutableClock();
  private final MutableNanoClock nanoClock = new MutableNanoClock();
  private final AtomicReference<Runnable> onNextProbeStateRead = new AtomicReference<>(() -> {});
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository() {
        @Override
        public synchronized List<ProbeState> findProbeStates(Collection<UUID> mediaFileIds) {
          onNextProbeStateRead.getAndSet(() -> {}).run();
          return super.findProbeStates(mediaFileIds);
        }
      };
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final FakeLearnedStreamEndRepository learnedStreamEnds =
      new FakeLearnedStreamEndRepository(outcomes);
  private final ProbeAttemptEnds attemptEnds = new ProbeAttemptEnds(meterRegistry);
  private final PlaybackProbeClaims claims = new PlaybackProbeClaims(nanoClock, meterRegistry);
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final CompletableFuture<Void> probeRequested = new CompletableFuture<>();
  private final ExecutorService playbackThreads = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void stopPlaybackThreads() {
    playbackThreads.shutdownNow();
  }

  @Nested
  @DisplayName("File with a stored probe outcome")
  class StoredOutcome {

    @ParameterizedTest
    @EnumSource(ProbeError.class)
    @DisplayName("Should retain the terminal failure when playback has a failed probe outcome")
    void shouldRetainTheTerminalFailureWhenPlaybackHasAFailedProbeOutcome(ProbeError reason) {
      outcomes.store(mediaError(reason));

      assertThat(service().read(mediaFileId))
          .isEqualTo(Outcome.rejected(new CreateStreamSessionRejection.ProbeFailed(reason)));
      assertThat(events.getEventsOfType(MediaFileProbeTaskRequested.class)).isEmpty();
    }

    @Test
    @DisplayName("Should supply persisted properties when playback has a successful probe outcome")
    void shouldSupplyPersistedPropertiesWhenPlaybackHasASuccessfulProbeOutcome() {
      outcomes.store(success());

      var probe = probeOf(service().read(mediaFileId));

      assertThat(probe.duration()).isEqualTo(Duration.ofSeconds(73));
      assertThat(probe.bitrate()).isEqualTo(4_000_000);
      assertThat(probe.videoCodec()).isEqualTo("h264");
      assertThat(probe.width()).isEqualTo(1920);
      assertThat(probe.height()).isEqualTo(1080);
      assertThat(events.getEventsOfType(MediaFileProbeTaskRequested.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should announce the playable media file when playback has a successful probe outcome")
    void shouldAnnounceThePlayableMediaFileWhenPlaybackHasASuccessfulProbeOutcome() {
      outcomes.store(success());

      service().read(mediaFileId);

      assertThat(events.getEventsOfType(PlayableMediaFileRequestedEvent.class))
          .containsExactly(new PlayableMediaFileRequestedEvent(mediaFileId));
    }

    @Test
    @DisplayName("Should announce no playable media file when playback has a failed probe outcome")
    void shouldAnnounceNoPlayableMediaFileWhenPlaybackHasAFailedProbeOutcome() {
      outcomes.store(mediaError(ProbeError.INVALID_MEDIA));

      service().read(mediaFileId);

      assertThat(events.getEventsOfType(PlayableMediaFileRequestedEvent.class)).isEmpty();
    }

    @Test
    @DisplayName(
        "Should read a learned end time into a stream whose header states none when the end was"
            + " learned for the stored outcome's snapshot")
    void shouldReadALearnedEndTimeIntoAStreamWhoseHeaderStatesNoneWhenLearnedForTheSnapshot() {
      outcomes.store(audioAndVideo(REQUESTED_INPUTS.snapshot(), Optional.empty()));
      learnedStreamEnds.store(learnedEnd(REQUESTED_INPUTS.snapshot(), 1, Duration.ofSeconds(20)));

      var probe = probeOf(service().read(mediaFileId));

      assertThat(probe.audioStreams())
          .singleElement()
          .extracting(StreamInfo::endTime)
          .isEqualTo(Optional.of(Duration.ofSeconds(20)));
      assertThat(probe.sourceSnapshot()).contains(REQUESTED_INPUTS.snapshot());
    }

    @Test
    @DisplayName(
        "Should keep a stream without an end time when its end was learned for another snapshot")
    void shouldKeepAStreamWithoutAnEndTimeWhenItsEndWasLearnedForAnotherSnapshot() {
      var earlierFile = new SourceFileSnapshot(999, Instant.EPOCH);
      outcomes.store(audioAndVideo(earlierFile, Optional.empty()));
      learnedStreamEnds.store(learnedEnd(earlierFile, 1, Duration.ofSeconds(20)));
      outcomes.store(audioAndVideo(REQUESTED_INPUTS.snapshot(), Optional.empty()));

      var probe = probeOf(service().read(mediaFileId));

      assertThat(probe.audioStreams())
          .singleElement()
          .extracting(StreamInfo::endTime)
          .isEqualTo(Optional.empty());
    }

    // The header of a truncated file states the length of the whole file, 30 s here. A keyframe
    // packet scan read where the stream's packets really end.
    @Test
    @DisplayName(
        "Should read a scanned end time in place of the header's end time when a keyframe packet"
            + " scan read the stream's end")
    void shouldReadAScannedEndTimeInPlaceOfTheHeadersEndTimeWhenAPacketScanReadTheStreamsEnd() {
      publishAudioAndVideoNeedingAPacketScan(Duration.ofSeconds(30));
      publishPacketScanThatReadTheAudioEndAt(Duration.ofSeconds(14));

      var probe = probeOf(service().read(mediaFileId));

      assertThat(probe.audioStreams())
          .singleElement()
          .extracting(StreamInfo::endTime)
          .isEqualTo(Optional.of(Duration.ofSeconds(14)));
    }

    // A job attempt learns an end only for a stream whose header states none. A later probe of the
    // same file can state an end that the earlier probe did not. The attempt's FFmpeg can stop at a
    // read error and still complete, so the end that the attempt learned can lie before the end
    // that the header states.
    @Test
    @DisplayName(
        "Should keep the header's end time when a job attempt learned an earlier end for the stream")
    void shouldKeepTheHeadersEndTimeWhenAJobAttemptLearnedAnEarlierEndForTheStream() {
      outcomes.store(
          audioAndVideo(REQUESTED_INPUTS.snapshot(), Optional.of(Duration.ofSeconds(30))));
      var stored =
          learnedStreamEnds.store(
              learnedEnd(REQUESTED_INPUTS.snapshot(), 1, Duration.ofSeconds(14)));

      var probe = probeOf(service().read(mediaFileId));

      assertThat(stored).isTrue();
      assertThat(probe.audioStreams())
          .singleElement()
          .extracting(StreamInfo::endTime)
          .isEqualTo(Optional.of(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("Should keep the header's end time when no end was learned for the stream")
    void shouldKeepTheHeadersEndTimeWhenNoEndWasLearnedForTheStream() {
      outcomes.store(
          audioAndVideo(REQUESTED_INPUTS.snapshot(), Optional.of(Duration.ofSeconds(30))));
      learnedStreamEnds.store(learnedEnd(REQUESTED_INPUTS.snapshot(), 0, Duration.ofSeconds(14)));

      var probe = probeOf(service().read(mediaFileId));

      assertThat(probe.audioStreams())
          .singleElement()
          .extracting(StreamInfo::endTime)
          .isEqualTo(Optional.of(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("Should keep playing a file's earlier outcome until its new outcome is stored")
    void shouldKeepPlayingAFilesEarlierOutcomeUntilItsNewOutcomeIsStored() {
      var snapshot = REQUESTED_INPUTS.snapshot();
      var earlierVersion = 1;
      outcomes.store(
          MediaFileContainerInfo.builder()
              .mediaFileId(mediaFileId)
              .snapshot(snapshot)
              .probeVersion(earlierVersion)
              .container(ProbeContainer.builder().build())
              .streams(List.of(videoStream("h264")))
              .build());
      outcomes.trySaveProbeRequest(mediaFileId, REQUESTED_INPUTS);
      var service = service();

      var beforeReprobe = probeOf(service.read(mediaFileId)).videoCodec();
      outcomes.publish(
          ProbePublication.builder()
              .mediaFileId(mediaFileId)
              .snapshot(snapshot)
              .probeVersion(ProbeVersion.CURRENT)
              .outcome(
                  new ProbeOutcome.Success(
                      ProbeContainer.builder().build(),
                      List.of(
                          StreamInfo.builder()
                              .codecType("video")
                              .codec(Optional.of("hevc"))
                              .build()),
                      new KeyframeKnowledge.PacketScanRequired(
                          KeyframePacketScanReason.NO_CONTAINER_INDEX)))
              .build());
      var afterReprobe = probeOf(service.read(mediaFileId)).videoCodec();

      assertThat(earlierVersion).isLessThan(ProbeVersion.CURRENT);
      assertThat(beforeReprobe).isEqualTo("h264");
      assertThat(afterReprobe).isEqualTo("hevc");
    }
  }

  @Nested
  @DisplayName("File without a probe outcome")
  class MissingOutcome {

    @Test
    @DisplayName(
        "Should start playback with the probe result when the probe finishes during the wait")
    void shouldStartPlaybackWithTheProbeResultWhenTheProbeFinishesDuringTheWait() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      elapse(Duration.ofSeconds(3));
      outcomes.store(success());
      attemptEnds.signalEnd(mediaFileId);

      assertThat(probeOf(playback.get(10, TimeUnit.SECONDS)).videoCodec()).isEqualTo("h264");
      assertThat(events.getEventsOfType(MediaFileProbeTaskRequested.class))
          .containsExactly(new MediaFileProbeTaskRequested(mediaFileId));
      assertThat(probeWaits()).isZero();
      assertThat(waitTimer("ready"))
          .returns(1L, Timer::count)
          .returns(3.0, timer -> timer.totalTime(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName(
        "Should time queue latency in elapsed time when the system clock steps back before the"
            + " claim")
    void shouldTimeQueueLatencyInElapsedTimeWhenTheSystemClockStepsBackBeforeTheClaim()
        throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      clock.advance(Duration.ofHours(-1));
      nanoClock.advance(Duration.ofSeconds(2));
      try (var _ = claims.claimed(mediaFileId)) {
        outcomes.store(success());
        attemptEnds.signalEnd(mediaFileId);
        playback.get(10, TimeUnit.SECONDS);
      }

      assertThat(meterRegistry.get("streamarr.playback.probe_queue_latency").timer())
          .returns(1L, Timer::count)
          .returns(2.0, timer -> timer.totalTime(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName(
        "Should time queue latency from the playback request when the scheduler claims the probe")
    void shouldTimeQueueLatencyFromThePlaybackRequestWhenTheSchedulerClaimsTheProbe()
        throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      elapse(Duration.ofSeconds(2));
      try (var _ = claims.claimed(mediaFileId)) {
        elapse(Duration.ofSeconds(5));
        outcomes.store(success());
        attemptEnds.signalEnd(mediaFileId);
        playback.get(10, TimeUnit.SECONDS);
      }

      assertThat(meterRegistry.get("streamarr.playback.probe_queue_latency").timer())
          .returns(1L, Timer::count)
          .returns(2.0, timer -> timer.totalTime(TimeUnit.SECONDS));
      assertThat(waitTimer("ready").totalTime(TimeUnit.SECONDS)).isEqualTo(7);
    }

    @Test
    @DisplayName("Should return the terminal probe error when the probe stores it during the wait")
    void shouldReturnTheTerminalProbeErrorWhenTheProbeStoresItDuringTheWait() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      outcomes.store(mediaError(ProbeError.NO_VIDEO_STREAM));
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS))
          .isEqualTo(
              Outcome.rejected(
                  new CreateStreamSessionRejection.ProbeFailed(ProbeError.NO_VIDEO_STREAM)));
      assertThat(waitTimer("probe_failed").count()).isOne();
    }

    @Test
    @DisplayName("Should refuse as not ready when the wait reaches the limit")
    void shouldRefuseAsNotReadyWhenTheWaitReachesTheLimit() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      nanoClock.advance(WAIT_LIMIT);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
      assertThat(probeState().requested()).contains(REQUESTED_INPUTS);
      assertThat(probeWaits()).isZero();
      assertThat(waitTimer("not_ready"))
          .returns(1L, Timer::count)
          .returns((double) WAIT_LIMIT.toSeconds(), timer -> timer.totalTime(TimeUnit.SECONDS));
    }

    @Test
    @DisplayName(
        "Should refuse as not ready at the limit when the system clock steps back during the wait")
    void shouldRefuseAsNotReadyAtTheLimitWhenTheSystemClockStepsBackDuringTheWait()
        throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      clock.advance(Duration.ofHours(-1));
      nanoClock.advance(WAIT_LIMIT);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
      assertThat(waitTimer("not_ready").totalTime(TimeUnit.SECONDS))
          .isEqualTo(WAIT_LIMIT.toSeconds());
    }

    @Test
    @DisplayName(
        "Should start playback from the outcome read at the limit when the limit passes before the"
            + " wait")
    void shouldStartPlaybackFromTheOutcomeReadAtTheLimitWhenTheLimitPassesBeforeTheWait()
        throws Exception {
      // The outcome arrives and the limit passes after the wait first reads the stored outcome.
      onNextProbeStateRead.set(
          () -> {
            outcomes.store(success());
            nanoClock.advance(WAIT_LIMIT);
          });

      var playback = readInBackground(service()).get(10, TimeUnit.SECONDS);

      assertThat(probeOf(playback).videoCodec()).isEqualTo("h264");
      assertThat(probeWaits()).isZero();
    }

    @Test
    @DisplayName(
        "Should start playback from the outcome read at the limit when no attempt end arrives")
    void shouldStartPlaybackFromTheOutcomeReadAtTheLimitWhenNoAttemptEndArrives() throws Exception {
      var service =
          serviceBuilder()
              .properties(
                  StreamingProperties.builder().probeWaitLimit(Duration.ofMillis(1)).build())
              .build();
      // The outcome arrives after the wait first reads the stored outcome, and no end follows.
      onNextProbeStateRead.set(() -> outcomes.store(success()));

      var playback = readInBackground(service).get(10, TimeUnit.SECONDS);

      assertThat(probeOf(playback).videoCodec()).isEqualTo("h264");
      assertThat(probeWaits()).isZero();
    }

    @Test
    @DisplayName(
        "Should refuse as not ready at the limit when no attempt ends and the system clock stands"
            + " still")
    void shouldRefuseAsNotReadyAtTheLimitWhenNoAttemptEndsAndTheSystemClockStandsStill()
        throws Exception {
      var service =
          serviceBuilder()
              .properties(
                  StreamingProperties.builder().probeWaitLimit(Duration.ofMillis(1)).build())
              .build();

      assertThat(readInBackground(service).get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
      assertThat(probeWaits()).isZero();
    }

    @Test
    @DisplayName(
        "Should request the probe and refuse at once when no compatible worker is connected")
    void shouldRequestTheProbeAndRefuseAtOnceWhenNoCompatibleWorkerIsConnected() throws Exception {
      var askedVersions = new CopyOnWriteArrayList<Integer>();
      var service =
          serviceBuilder()
              .probeWorkers(
                  version -> {
                    askedVersions.add(version);
                    return false;
                  })
              .build();

      assertThat(readInBackground(service).get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
      assertThat(askedVersions).containsExactly(ProbeVersion.CURRENT);
      assertThat(probeState().requested()).contains(REQUESTED_INPUTS);
    }

    @Test
    @DisplayName("Should refuse as not ready when the probe attempt fails with a retryable reason")
    void shouldRefuseAsNotReadyWhenTheProbeAttemptFailsWithARetryableReason() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      saveFailure(ItemFailureReason.SOURCE_INACCESSIBLE);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
    }

    @Test
    @DisplayName(
        "Should refuse as not ready when an attempt fails within the microsecond of the request")
    void shouldRefuseAsNotReadyWhenAnAttemptFailsWithinTheMicrosecondOfTheRequest()
        throws Exception {
      // The repository keeps the failure time to the nearest microsecond, so this failure reads
      // back 400 ns before the request.
      clock.advance(Duration.ofNanos(400));
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      saveFailure(ItemFailureReason.SOURCE_INACCESSIBLE);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
    }

    @Test
    @DisplayName(
        "Should keep waiting when the saved failure came from an attempt before the request")
    void shouldKeepWaitingWhenTheSavedFailureCameFromAnAttemptBeforeTheRequest() throws Exception {
      outcomes.trySaveProbeRequest(mediaFileId, REQUESTED_INPUTS);
      saveFailure(ItemFailureReason.TEMPORARY);
      clock.advance(Duration.ofSeconds(1));
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      outcomes.store(success());
      attemptEnds.signalEnd(mediaFileId);

      assertThat(probeOf(playback.get(10, TimeUnit.SECONDS)).videoCodec()).isEqualTo("h264");
    }

    @Test
    @DisplayName("Should refuse as not ready when the source is removed during the wait")
    void shouldRefuseAsNotReadyWhenTheSourceIsRemovedDuringTheWait() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      outcomes.withdrawProbeRequest(mediaFileId);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
    }

    @Test
    @DisplayName("Should refuse as not ready when the media file is deleted during the wait")
    void shouldRefuseAsNotReadyWhenTheMediaFileIsDeletedDuringTheWait() throws Exception {
      var playback = readInBackground(service());
      probeRequested.get(10, TimeUnit.SECONDS);

      outcomes.deleteMediaFile(mediaFileId);
      attemptEnds.signalEnd(mediaFileId);

      assertThat(playback.get(10, TimeUnit.SECONDS)).isEqualTo(notReady());
    }

    @Test
    @DisplayName(
        "Should refuse as not ready and keep the interrupt when the waiting thread is interrupted")
    void shouldRefuseAsNotReadyAndKeepTheInterruptWhenTheWaitingThreadIsInterrupted()
        throws Exception {
      var service = service();

      var interruptedPlayback =
          CompletableFuture.supplyAsync(
              () -> {
                Thread.currentThread().interrupt();
                var outcome = service.read(mediaFileId);
                return new InterruptedRead(outcome, Thread.interrupted());
              },
              playbackThreads);

      assertThat(interruptedPlayback.get(10, TimeUnit.SECONDS))
          .isEqualTo(new InterruptedRead(notReady(), true));
      assertThat(probeWaits()).isZero();
    }

    @Test
    @DisplayName("Should leave no wait behind when the probe that two viewers wait for finishes")
    void shouldLeaveNoWaitBehindWhenTheProbeThatTwoViewersWaitForFinishes() throws Exception {
      var secondViewerRequested = new CompletableFuture<Void>();
      var service =
          serviceBuilder()
              .probeWorkers(
                  _ -> {
                    if (probeRequested.isDone()) {
                      secondViewerRequested.complete(null);
                    }

                    probeRequested.complete(null);
                    return true;
                  })
              .build();
      var firstViewer = readInBackground(service);
      probeRequested.get(10, TimeUnit.SECONDS);
      var secondViewer = readInBackground(service);
      secondViewerRequested.get(10, TimeUnit.SECONDS);

      outcomes.store(success());
      attemptEnds.signalEnd(mediaFileId);

      assertThat(probeOf(firstViewer.get(10, TimeUnit.SECONDS)).videoCodec()).isEqualTo("h264");
      assertThat(probeOf(secondViewer.get(10, TimeUnit.SECONDS)).videoCodec()).isEqualTo("h264");
      assertThat(probeWaits()).isZero();
    }

    @Test
    @DisplayName("Should propagate the scheduling failure when a probe request cannot be enqueued")
    void shouldPropagateTheSchedulingFailureWhenAProbeRequestCannotBeEnqueued() {
      var schedulingFailure = new IllegalStateException("Probe task insert failed");
      var service =
          serviceBuilder()
              .eventPublisher(
                  _ -> {
                    throw schedulingFailure;
                  })
              .build();

      assertThatThrownBy(() -> service.read(mediaFileId)).isSameAs(schedulingFailure);
    }
  }

  private record InterruptedRead(
      Outcome<MediaProbe, CreateStreamSessionRejection> outcome, boolean interrupted) {}

  private PlaybackProbeService service() {
    return serviceBuilder().build();
  }

  private PlaybackProbeService.PlaybackProbeServiceBuilder serviceBuilder() {
    return PlaybackProbeService.builder()
        .reader(new PersistedProbeReader(outcomes))
        .outcomes(outcomes)
        .eventPublisher(libraryListener())
        .probeWorkers(_ -> true)
        .attemptEnds(attemptEnds)
        .clock(clock)
        .nanoClock(nanoClock)
        .meterRegistry(meterRegistry)
        .playbackProbeClaims(claims)
        .learnedStreamEnds(learnedStreamEnds)
        .properties(StreamingProperties.builder().probeWaitLimit(WAIT_LIMIT).build());
  }

  private void elapse(Duration duration) {
    clock.advance(duration);
    nanoClock.advance(duration);
  }

  private Timer waitTimer(String outcome) {
    return meterRegistry.get("streamarr.playback.probe_wait").tag("outcome", outcome).timer();
  }

  // Saves the requested inputs as the library's listener does before the event returns.
  private ApplicationEventPublisher libraryListener() {
    return event -> {
      events.publishEvent(event);
      if (event instanceof MediaFileProbeTaskRequested(var requestedFileId)) {
        outcomes.trySaveProbeRequest(requestedFileId, REQUESTED_INPUTS);
        probeRequested.complete(null);
      }
    };
  }

  private CompletableFuture<Outcome<MediaProbe, CreateStreamSessionRejection>> readInBackground(
      PlaybackProbeService service) {
    return CompletableFuture.supplyAsync(() -> service.read(mediaFileId), playbackThreads);
  }

  private void saveFailure(ItemFailureReason reason) {
    assertThat(
            outcomes.trySaveProbeFailure(
                mediaFileId,
                REQUESTED_INPUTS,
                ProbeAttemptFailure.builder()
                    .reason(reason)
                    .detail("The worker could not read the source")
                    .failedAt(clock.instant())
                    .build()))
        .isTrue();
  }

  private double probeWaits() {
    return meterRegistry.get("streamarr.playback.probe_waits").gauge().value();
  }

  private ProbeState probeState() {
    return outcomes.findProbeStates(List.of(mediaFileId)).getFirst();
  }

  private MediaFileContainerInfo success() {
    return MediaFileContainerInfo.builder()
        .mediaFileId(mediaFileId)
        .snapshot(REQUESTED_INPUTS.snapshot())
        .probeVersion(ProbeVersion.CURRENT)
        .container(
            ProbeContainer.builder()
                .duration(Optional.of(Duration.ofSeconds(73)))
                .bitrate(OptionalLong.of(4_000_000))
                .build())
        .streams(
            List.of(
                MediaFileStreamInfo.builder().stream(
                        mediaFileId,
                        StreamInfo.builder()
                            .index(0)
                            .codecType("video")
                            .codec(Optional.of("h264"))
                            .width(OptionalInt.of(1920))
                            .height(OptionalInt.of(1080))
                            .build())
                    .build()))
        .build();
  }

  private MediaFileContainerInfo mediaError(ProbeError reason) {
    return MediaFileContainerInfo.builder()
        .mediaFileId(mediaFileId)
        .snapshot(REQUESTED_INPUTS.snapshot())
        .probeVersion(ProbeVersion.CURRENT)
        .probeError(reason)
        .build();
  }

  private LearnedStreamEnd learnedEnd(SourceFileSnapshot snapshot, int streamIndex, Duration end) {
    return LearnedStreamEnd.builder()
        .mediaFileId(mediaFileId)
        .snapshot(snapshot)
        .streamIndex(streamIndex)
        .endTime(end)
        .build();
  }

  // An outcome of the snapshot: a video stream, and an audio stream at index 1 whose header states
  // the given end time.
  private MediaFileContainerInfo audioAndVideo(
      SourceFileSnapshot snapshot, Optional<Duration> audioEnd) {
    return MediaFileContainerInfo.builder()
        .mediaFileId(mediaFileId)
        .snapshot(snapshot)
        .probeVersion(ProbeVersion.CURRENT)
        .container(
            ProbeContainer.builder()
                .duration(Optional.of(Duration.ofSeconds(73)))
                .bitrate(OptionalLong.of(4_000_000))
                .build())
        .streams(
            List.of(
                videoStream("h264"),
                MediaFileStreamInfo.builder().stream(
                        mediaFileId,
                        StreamInfo.builder()
                            .index(1)
                            .codecType("audio")
                            .codec(Optional.of("aac"))
                            .endTime(audioEnd)
                            .build())
                    .build()))
        .build();
  }

  // The outcome that a probe of the requested snapshot publishes for a file without a keyframe
  // index: a video stream, and an audio stream at index 1 whose header states the given end time.
  private void publishAudioAndVideoNeedingAPacketScan(Duration audioEnd) {
    var published =
        outcomes.publish(
            ProbePublication.builder()
                .mediaFileId(mediaFileId)
                .snapshot(REQUESTED_INPUTS.snapshot())
                .probeVersion(ProbeVersion.CURRENT)
                .outcome(
                    ProbeOutcome.Success.builder()
                        .container(
                            ProbeContainer.builder()
                                .duration(Optional.of(Duration.ofSeconds(73)))
                                .build())
                        .streams(
                            List.of(
                                StreamInfo.builder()
                                    .index(0)
                                    .codecType("video")
                                    .codec(Optional.of("h264"))
                                    .build(),
                                StreamInfo.builder()
                                    .index(1)
                                    .codecType("audio")
                                    .codec(Optional.of("aac"))
                                    .endTime(Optional.of(audioEnd))
                                    .build()))
                        .keyframes(
                            new KeyframeKnowledge.PacketScanRequired(
                                KeyframePacketScanReason.NO_CONTAINER_INDEX))
                        .build())
                .build());

    assertThat(published).isTrue();
  }

  // A keyframe packet scan of the requested snapshot that read where the audio stream at index 1
  // ends.
  private void publishPacketScanThatReadTheAudioEndAt(Duration audioEnd) {
    var published =
        outcomes.publishKeyframePacketScan(
            KeyframePacketScanPublication.builder()
                .mediaFileId(mediaFileId)
                .snapshot(REQUESTED_INPUTS.snapshot())
                .probeVersion(ProbeVersion.CURRENT)
                .keyframes(
                    new KeyframeKnowledge.Known(
                        KeyframePositions.builder()
                            .streamIndex(0)
                            .timeBaseNumerator(1)
                            .timeBaseDenominator(1_000)
                            .source(KeyframePositionSource.PACKET_SCAN)
                            .keyframes(List.of(new KeyframePosition(0, 0)))
                            .build()))
                .streamEnds(List.of(new SourceStreamEnd(1, audioEnd)))
                .build());

    assertThat(published).isTrue();
  }

  private MediaFileStreamInfo videoStream(String codec) {
    return MediaFileStreamInfo.builder().stream(
            mediaFileId,
            StreamInfo.builder().index(0).codecType("video").codec(Optional.of(codec)).build())
        .build();
  }

  private static Outcome<MediaProbe, CreateStreamSessionRejection> notReady() {
    return Outcome.rejected(new CreateStreamSessionRejection.ProbeNotReady());
  }

  private static MediaProbe probeOf(Outcome<MediaProbe, CreateStreamSessionRejection> read) {
    return read.fold(
        probe -> probe,
        rejections -> {
          throw new AssertionError("Expected playback readiness: " + rejections);
        });
  }
}
