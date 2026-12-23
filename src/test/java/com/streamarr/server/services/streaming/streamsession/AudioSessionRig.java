package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionSubtitles;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.VideoPlaybackFactsFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackLanguagePreferences;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.SubtitleRenditionSource;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.UnservedSegments;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.SoftwareContinuation;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.subtitle.SessionMediaChooser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * A stream session service over fakes that starts sessions of one file: video at index 0, then each
 * requested track in order. Declarations hold a stereo AAC entry, segments last 6 s, and the header
 * states each stream's end unless the request says a keyframe packet scan read the ends.
 */
public final class AudioSessionRig {

  public static final Duration SEGMENT_DURATION = Duration.ofSeconds(6);
  static final int SAMPLE_RATE = 48_000;
  public static final TrackLayout STEREO = new TrackLayout("stereo", 2);
  public static final TrackLayout SURROUND = new TrackLayout("5.1(side)", 6);
  public static final TrackLayout SEVEN_ONE = new TrackLayout("7.1", 8);
  private static final SourceFileSnapshot SNAPSHOT =
      new SourceFileSnapshot(1_000_000, Instant.EPOCH);

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeSegmentStore segmentStore = new FakeSegmentStore();
  private final FakeRuntimeStreamSessionRegistry runtimeRegistry =
      new FakeRuntimeStreamSessionRegistry();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private final StreamSessionService service;
  private final ProducerLifecycleService lifecycle;
  private final SegmentDeliveryCoordinator coordinator;
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final UnservedSegments unservedSegments;
  private final MediaFile file;

  public AudioSessionRig() {
    this(noLanguagePreferences(), (_, _) -> StreamSessionSubtitles.none());
  }

  public AudioSessionRig(
      PlaybackLanguagePreferences languagePreferences, SubtitleRenditionSource subtitleRenditions) {
    var properties =
        StreamingProperties.builder()
            .targetSegmentDuration(SEGMENT_DURATION)
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .meterRegistry(meters)
            .build();
    lifecycle = rig.lifecycle();
    coordinator = rig.coordinator();
    unservedSegments = rig.unservedSegments();
    service =
        streamSessionServiceBuilder()
            .mediaFileRepository(mediaFiles)
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .playbackProbeService(
                playbackProbeServiceBuilder(probeResults)
                    .eventPublisher(new CapturingEventPublisher())
                    .build())
            .transcodeDecisionService(new TranscodeDecisionService(properties, meters))
            .qualityLadderService(new QualityLadderService())
            .properties(properties)
            .authorityGate(new FakePlaybackAuthorityGate())
            .runtimeRegistry(runtimeRegistry)
            .producerLifecycle(rig.lifecycle())
            .deliveryCoordinator(coordinator)
            .unservedSegments(unservedSegments)
            .meterRegistry(meters)
            .sessionMedia(new SessionMediaChooser(languagePreferences, subtitleRenditions))
            .build();
    file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(SNAPSHOT.size())
                .build());
  }

  public FakeTranscodeExecutor transcodeExecutor() {
    return transcodeExecutor;
  }

  public FakeSegmentStore segmentStore() {
    return segmentStore;
  }

  FakeRuntimeStreamSessionRegistry runtimeRegistry() {
    return runtimeRegistry;
  }

  ProducerLifecycleService lifecycle() {
    return lifecycle;
  }

  public SegmentDeliveryCoordinator coordinator() {
    return coordinator;
  }

  /** A worker stores a media segment of the stream session, which no player asks for. */
  public void storeUnservedSegment(StreamSession session) {
    unservedSegments.onMediaSegmentStored(
        new MediaSegmentStoredEvent(session.getRegistration(), "segment0.m4s"));
  }

  public double unservedSegmentsCountedAs(String cause) {
    return meters.counter("streamarr.streaming.unserved_segments", "cause", cause).count();
  }

  public FakeMediaFileRepository mediaFiles() {
    return mediaFiles;
  }

  public StreamSession createSession(SessionRequest.SessionRequestBuilder requestBuilder) {
    return accepted(requestSession(requestBuilder));
  }

  /** The player asks for the variant's first media segment, which starts the variant's job. */
  void requestVariant(StreamSession session, String variantLabel) {
    lifecycle.prepareRequestedVariant(
        session.getRegistration(), variantLabel, variantLabel + "/segment0.m4s");
  }

  Outcome<StreamSession, CreateStreamSessionRejection> requestSession(
      SessionRequest.SessionRequestBuilder requestBuilder) {
    var request = requestBuilder.build();
    var mediaFileId = storeFile(request);
    return service.createSession(
        createStreamSessionCommandBuilder(mediaFileId, UUID.randomUUID())
            .options(request.options().build())
            .capabilityDeclaration(request.declaration())
            .videoFormatConstraint(request.videoFormatConstraint())
            .audioTrackPosition(request.audioTrackPosition())
            .subtitleTrackChoice(request.subtitleTrackChoice())
            .softwareContinuation(request.softwareContinuation())
            .startPosition(request.startPosition())
            .fixedMediaEnd(request.fixedMediaEnd())
            .foundMediaEnd(request.foundMediaEnd())
            .streamsEndingEarly(request.streamsEndingEarly())
            .build());
  }

  /** The streaming service itself, for a playback session service that starts its sessions. */
  public StreamingService streamingService() {
    return service;
  }

  /** Stores the probe of the request's file, and returns the file's id. */
  public UUID storeFile(SessionRequest request) {
    var probe = request.probe();
    var video =
        ProbeFixture.videoStreamBuilder(probe.build())
            .endTime(request.videoEnd())
            .bitrate(request.videoBitrate())
            .build();
    var streams = new ArrayList<StreamInfo>(List.of(video));
    for (var track : request.tracks()) {
      streams.add(track.index(video.index() + streams.size()).build());
    }

    storeProbe(probe.streams(streams).build(), request);
    return file.getId();
  }

  private void storeProbe(MediaProbe probe, SessionRequest request) {
    if (request.scannedEnds()) {
      publishWithScannedEnds(probe, request);
      return;
    }

    probeResults.setDefaultOutcome(
        ProbeFixture.completeProbeBuilder(probe)
            .streamTitlesOmitted(request.streamTitlesOmitted())
            .build());
  }

  // The probe stored the streams with no end in their headers and asked for a keyframe packet
  // scan, which read the keyframes, one every keyframe interval, and each stream's end.
  private void publishWithScannedEnds(MediaProbe probe, SessionRequest request) {
    var headerless =
        probe.streams().stream()
            .map(stream -> stream.toBuilder().endTime(Optional.empty()).build())
            .toList();
    probeResults.publish(
        ProbePublication.builder()
            .mediaFileId(file.getId())
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(
                ProbeFixture.completeProbeBuilder(probe.toBuilder().streams(headerless).build())
                    .streamTitlesOmitted(request.streamTitlesOmitted())
                    .keyframes(
                        new KeyframeKnowledge.PacketScanRequired(
                            KeyframePacketScanReason.NO_CONTAINER_INDEX))
                    .build())
            .build());
    probeResults.publishKeyframePacketScan(
        KeyframePacketScanPublication.builder()
            .mediaFileId(file.getId())
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .keyframes(
                scannedKeyframesUpTo(
                    probe.videoEndTime().orElse(probe.duration()), request.keyframeInterval()))
            .streamEnds(
                probe.streams().stream()
                    .flatMap(stream ->
                        stream.endTime().stream()
                            .map(end -> new SourceStreamEnd(stream.index(), end)))
                    .toList())
            .build());
  }

  private static KeyframeKnowledge scannedKeyframesUpTo(Duration videoEnd, Duration interval) {
    var positions =
        LongStream.iterate(
                0, time -> time < videoEnd.toMillis(), time -> time + interval.toMillis())
            .mapToObj(time -> new KeyframePosition(time, time))
            .toList();
    return new KeyframeKnowledge.Known(
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(1_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(positions)
            .build());
  }

  public static SessionRequest.SessionRequestBuilder sessionWith(
      StreamInfo.StreamInfoBuilder... tracks) {
    return sessionWith(List.of(tracks));
  }

  public static SessionRequest.SessionRequestBuilder sessionWith(
      List<StreamInfo.StreamInfoBuilder> tracks) {
    return SessionRequest.builder().tracks(tracks);
  }

  // The layout as probe version 7 stores it.
  public static StreamInfo.StreamInfoBuilder english(String codec, TrackLayout layout) {
    return ProbeFixture.audioStreamBuilder(codec)
        .language(Optional.of("eng"))
        .channels(OptionalInt.of(layout.channels()))
        .sampleRate(OptionalInt.of(SAMPLE_RATE))
        .audioProperties(
            Optional.of(
                AudioStreamProperties.builder().channelLayout(Optional.of(layout.name())).build()));
  }

  public static ClientCapabilityDeclaration declaring(AudioCapabilityEntry... entries) {
    return defaultDeclarationBuilder()
        .audio(Stream.concat(Stream.of(aacEntryBuilder().build()), Stream.of(entries)).toList())
        .build();
  }

  /** A Matroska file whose H.264 High video a declaration can cover for direct play. */
  public static MediaProbe.MediaProbeBuilder directPlayableProbeBuilder() {
    var facts =
        VideoPlaybackFactsFixture.sdrH264FactsBuilder()
            .streamIndex(0)
            .videoProperties(
                Optional.of(VideoPlaybackFactsFixture.h264HighPropertiesBuilder().build()))
            .build();
    return defaultProbeBuilder()
        .containerFormat(Optional.of("matroska,webm"))
        .videoPlaybackFacts(Optional.of(facts));
  }

  public static AudioCapabilityEntry upTo(AudioCodec codec, int maxChannels) {
    return audioEntryBuilder(codec).maxChannels(maxChannels).build();
  }

  public record TrackLayout(@NonNull String name, int channels) {}

  @Builder
  public record SessionRequest(
      @NonNull MediaProbe.MediaProbeBuilder probe,
      @NonNull Optional<Boolean> streamTitlesOmitted,
      @NonNull Optional<Duration> videoEnd,
      @NonNull OptionalLong videoBitrate,
      @NonNull List<StreamInfo.StreamInfoBuilder> tracks,
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull StreamingOptions.StreamingOptionsBuilder options,
      @NonNull VideoFormatConstraint videoFormatConstraint,
      @NonNull OptionalInt audioTrackPosition,
      @NonNull SubtitleTrackChoice subtitleTrackChoice,
      @NonNull Optional<SoftwareContinuation> softwareContinuation,
      @NonNull Duration keyframeInterval,
      @NonNull Optional<Duration> startPosition,
      @NonNull Optional<Duration> fixedMediaEnd,
      @NonNull Optional<Duration> foundMediaEnd,
      @NonNull Set<Integer> streamsEndingEarly,
      boolean scannedEnds) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    public static class SessionRequestBuilder {
      private MediaProbe.MediaProbeBuilder probe = defaultProbeBuilder();
      private Optional<Boolean> streamTitlesOmitted = Optional.empty();
      private Optional<Duration> videoEnd = Optional.empty();
      private OptionalLong videoBitrate = OptionalLong.empty();
      private StreamingOptions.StreamingOptionsBuilder options =
          StreamingOptions.builder().quality(VideoQuality.AUTO);
      private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
      private OptionalInt audioTrackPosition = OptionalInt.empty();
      private SubtitleTrackChoice subtitleTrackChoice =
          new SubtitleTrackChoice.LanguagePreferences();
      private Optional<SoftwareContinuation> softwareContinuation = Optional.empty();
      private Duration keyframeInterval = Duration.ofSeconds(2);
      private Optional<Duration> startPosition = Optional.empty();
      private Optional<Duration> fixedMediaEnd = Optional.empty();
      private Optional<Duration> foundMediaEnd = Optional.empty();
      private Set<Integer> streamsEndingEarly = Set.of();
    }
  }
}
