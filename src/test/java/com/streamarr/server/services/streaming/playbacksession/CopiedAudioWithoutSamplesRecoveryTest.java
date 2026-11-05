package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioRendition;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeFailure;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.CopiedStreamsWithoutSamplesEvent;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.support.BoundedTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Copied Audio Without Samples Recovery Tests")
class CopiedAudioWithoutSamplesRecoveryTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Duration MEDIA_END = Duration.ofSeconds(60);
  private static final int DEFAULT_TRACK = 1;
  private static final int OTHER_TRACK = 2;
  private static final String SEGMENT = "segment0.m4s";
  private static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(1_000_000, Instant.EPOCH);

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSegmentStore segments = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry streamSessions =
      new FakeRuntimeStreamSessionRegistry();
  private final List<BoundedTask<SegmentDelivery>> requests = new ArrayList<>();
  private SegmentDeliveryCoordinator coordinator;
  private PlaybackSessionService playback;

  @BeforeEach
  void setUp() {
    workers.setDeliversAudioRenditions(true);
    playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streaming())
            .authorityGate(new FakePlaybackAuthorityGate())
            .executor(Runnable::run)
            .maximumFormatAttempts(2)
            .build();
  }

  @AfterEach
  void tearDown() {
    requests.forEach(BoundedTask::close);
  }

  @Test
  @DisplayName(
      "Should end the failed stream session's held request as unrecoverable and deliver the audio"
          + " rendition segment from the next format attempt, which encodes the track and keeps the"
          + " video copy, when a copied audio rendition delivers no sample")
  void
      shouldEndTheHeldRequestAsUnrecoverableAndDeliverTheSegmentFromTheNextFormatAttemptWhenACopiedAudioRenditionDeliversNoSample()
          throws Exception {
    var command = startCommand();
    var initial = accepted(playback.start(command));
    var failed = sessionOf(initial);
    assertThat(renditionModes(failed)).containsExactly(AudioMode.COPY, AudioMode.COPY);
    var held = heldAudio(failed);

    workers.failTerminally(
        failed.getRegistration(), TranscodeFailure.COPIED_STREAMS_WITHOUT_SAMPLES);
    assertThat(answer(held)).isInstanceOf(SegmentDelivery.Unrecoverable.class);
    playback.onCopiedStreamsWithoutSamples(withoutSamples(failed, Set.of(OTHER_TRACK)));

    var recovered = accessed(initial, command);
    assertThat(recovered.formatAttemptCount()).isEqualTo(2);
    assertThat(recovered.playbackChoice()).isEqualTo(VideoQuality.AUTO);
    assertThat(recovered.formatChange()).isEmpty();
    var next = sessionOf(recovered);
    assertThat(next.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(renditionModes(next)).containsExactly(AudioMode.COPY, AudioMode.TRANSCODE);
    var delivery = audioAsync(next);
    uploadRendition(next);
    assertThat(StoredSegments.bytes(answer(delivery))).isEqualTo(renditionBytes());
  }

  private StartPlaybackSessionCommand startCommand() {
    return StartPlaybackSessionCommand.builder()
        .networkRoute(NetworkRoute.INTERNET)
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(seededFile().getId())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .capabilityDeclaration(defaultDeclarationBuilder().build())
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .build();
  }

  private PlaybackSessionSnapshot accessed(
      PlaybackSessionSnapshot snapshot, StartPlaybackSessionCommand command) {
    return playback
        .access(
            PlaybackSessionRequest.builder()
                .playbackSessionId(snapshot.playbackSessionId())
                .identity(command.identity())
                .build())
        .orElseThrow();
  }

  private static CopiedStreamsWithoutSamplesEvent withoutSamples(
      StreamSession session, Set<Integer> streamIndexes) {
    return CopiedStreamsWithoutSamplesEvent.builder()
        .registration(session.getRegistration())
        .jobAttemptId(UUID.randomUUID())
        .variantLabel(StreamSession.defaultVariant())
        .streamIndexes(streamIndexes)
        .build();
  }

  private static StreamSession sessionOf(PlaybackSessionSnapshot snapshot) {
    if (snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session)) {
      return session;
    }

    throw new AssertionError("Expected a ready format attempt: " + snapshot.currentFormatAttempt());
  }

  private static List<AudioMode> renditionModes(StreamSession session) {
    var delivery = session.getTranscodeDecision().audioDelivery();
    assertThat(delivery).isInstanceOf(SessionAudioDelivery.Renditions.class);
    return ((SessionAudioDelivery.Renditions) delivery)
        .renditions().stream().map(AudioRendition::decision).map(AudioDecision::mode).toList();
  }

  // Returns once the request has looked at the stream session's job attempt and found no segment.
  private BoundedTask<SegmentDelivery> heldAudio(StreamSession session) {
    var looks = workers.livenessChecks();
    var delivery = audioAsync(session);
    workers.awaitLivenessCheckCount(looks + 1);
    return delivery;
  }

  private BoundedTask<SegmentDelivery> audioAsync(StreamSession session) {
    var task =
        BoundedTask.start(() ->
            coordinator.deliverAudioRendition(session.getRegistration(), OTHER_TRACK, SEGMENT));
    requests.add(task);
    return task;
  }

  private void uploadRendition(StreamSession session) {
    segments.addSegment(
        session.getRegistration(), "audio/%d/%s".formatted(OTHER_TRACK, SEGMENT), renditionBytes());
    workers.heldSegmentRequests().wakeAudioRendition(session.getRegistration(), OTHER_TRACK);
  }

  private static byte[] renditionBytes() {
    return "track %d %s".formatted(OTHER_TRACK, SEGMENT).getBytes();
  }

  private static SegmentDelivery answer(BoundedTask<SegmentDelivery> delivery) throws Exception {
    return delivery.await(Duration.ofSeconds(5));
  }

  // A Matroska file: H.264 video at stream 0 whose keyframes open every 2 s, then English AAC
  // stereo, the default track, and French AAC stereo.
  private MediaFile seededFile() {
    var mediaFile =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/tracks.mkv")
                .filename("tracks.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(SNAPSHOT.size())
                .build());
    probes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFile.getId())
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(ProbeFixture.completeProbeBuilder(probe()).keyframes(keyframes()).build())
            .build());
    return mediaFile;
  }

  private static MediaProbe probe() {
    var probe =
        defaultProbeBuilder()
            .duration(MEDIA_END)
            .containerFormat(Optional.of("matroska,webm"))
            .videoPlaybackFacts(
                Optional.of(
                    VideoPlaybackFactsFixture.sdrH264FactsBuilder()
                        .streamIndex(0)
                        .videoProperties(
                            Optional.of(
                                VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
                        .build()));
    var streams = new ArrayList<StreamInfo>();
    streams.add(ProbeFixture.videoStreamBuilder(probe.build()).build());
    streams.add(aacTrack(DEFAULT_TRACK, "eng").isDefault(true).build());
    streams.add(aacTrack(OTHER_TRACK, "fra").build());
    return probe.streams(streams).build();
  }

  private static StreamInfo.StreamInfoBuilder aacTrack(int index, String language) {
    return ProbeFixture.audioStreamBuilder("aac")
        .index(index)
        .channels(OptionalInt.of(2))
        .language(Optional.of(language));
  }

  private static KeyframeKnowledge keyframes() {
    var positions =
        LongStream.iterate(0, time -> time < MEDIA_END.toMillis(), time -> time + 2_000)
            .mapToObj(time -> new KeyframePosition(time, time))
            .toList();
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1_000)
            .source(KeyframePositionSource.CONTAINER_INDEX)
            .keyframes(positions)
            .build());
  }

  private StreamSessionService streaming() {
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .runtimeRegistry(streamSessions)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    coordinator = rig.coordinator();
    return streamSessionServiceBuilder()
        .mediaFileRepository(mediaFiles)
        .connectedWorkers(workers)
        .segmentStore(segments)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(streamSessions)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(coordinator)
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .build();
  }
}
