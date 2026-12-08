package com.streamarr.server.services.streaming;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.properties.StreamingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;

/**
 * An HLS streaming service over fakes that starts stream sessions of one file whose audio tracks
 * each request lists. The file's video stream has index 0 and its audio tracks follow in the
 * request's order. Every declaration holds a stereo AAC entry, and segments last 6 seconds.
 */
final class AudioSessionRig {

  static final Duration SEGMENT_DURATION = Duration.ofSeconds(6);
  static final int SAMPLE_RATE = 48_000;
  static final TrackLayout STEREO = new TrackLayout("stereo", 2);
  static final TrackLayout SURROUND = new TrackLayout("5.1(side)", 6);
  static final TrackLayout SEVEN_ONE = new TrackLayout("7.1", 8);

  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor transcodeExecutor = new FakeTranscodeExecutor();
  private final FakeMediaFileContainerInfoRepository probeResults =
      new FakeMediaFileContainerInfoRepository();
  private final HlsStreamingService service;
  private final MediaFile file;

  AudioSessionRig() {
    var properties =
        StreamingProperties.builder()
            .maxConcurrentTranscodes(3)
            .targetSegmentDuration(SEGMENT_DURATION)
            .sessionTimeout(Duration.ofSeconds(60))
            .build();
    var segmentStore = new FakeSegmentStore();
    var runtimeRegistry = new FakeRuntimeStreamSessionRegistry();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(transcodeExecutor)
            .segmentStore(segmentStore)
            .properties(properties)
            .runtimeRegistry(runtimeRegistry)
            .heldRequests(transcodeExecutor.heldSegmentRequests())
            .build();
    service =
        HlsStreamingService.builder()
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
            .deliveryCoordinator(rig.coordinator())
            .unservedSegments(rig.unservedSegments())
            .meterRegistry(meters)
            .languagePreferences((_, _) -> List.of())
            .build();
    file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/test.mkv")
                .filename("test.mkv")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
  }

  FakeTranscodeExecutor transcodeExecutor() {
    return transcodeExecutor;
  }

  StreamSession createSession(SessionRequest.SessionRequestBuilder requestBuilder) {
    var request = requestBuilder.build();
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

    storeProbe(probe.streams(streams).build());
    return accepted(
        service.createSession(
            createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
                .options(request.options().build())
                .capabilityDeclaration(request.declaration())
                .videoFormatConstraint(request.videoFormatConstraint())
                .audioTrackPosition(request.audioTrackPosition())
                .build()));
  }

  private void storeProbe(MediaProbe probe) {
    probeResults.setDefaultOutcome(ProbeFixture.completeProbe(probe));
  }

  static SessionRequest.SessionRequestBuilder sessionWith(StreamInfo.StreamInfoBuilder... tracks) {
    return sessionWith(List.of(tracks));
  }

  static SessionRequest.SessionRequestBuilder sessionWith(
      List<StreamInfo.StreamInfoBuilder> tracks) {
    return SessionRequest.builder().tracks(tracks);
  }

  // The layout as probe version 7 stores it.
  static StreamInfo.StreamInfoBuilder english(String codec, TrackLayout layout) {
    return ProbeFixture.audioStreamBuilder(codec)
        .language(Optional.of("eng"))
        .channels(OptionalInt.of(layout.channels()))
        .sampleRate(OptionalInt.of(SAMPLE_RATE))
        .audioProperties(
            Optional.of(
                AudioStreamProperties.builder().channelLayout(Optional.of(layout.name())).build()));
  }

  static ClientCapabilityDeclaration declaring(AudioCapabilityEntry... entries) {
    return defaultDeclarationBuilder()
        .audio(Stream.concat(Stream.of(aacEntryBuilder().build()), Stream.of(entries)).toList())
        .build();
  }

  static AudioCapabilityEntry upTo(AudioCodec codec, int maxChannels) {
    return audioEntryBuilder(codec).maxChannels(maxChannels).build();
  }

  record TrackLayout(@NonNull String name, int channels) {}

  @Builder
  record SessionRequest(
      @NonNull MediaProbe.MediaProbeBuilder probe,
      @NonNull Optional<Duration> videoEnd,
      @NonNull OptionalLong videoBitrate,
      @NonNull List<StreamInfo.StreamInfoBuilder> tracks,
      @NonNull ClientCapabilityDeclaration declaration,
      @NonNull StreamingOptions.StreamingOptionsBuilder options,
      @NonNull VideoFormatConstraint videoFormatConstraint,
      @NonNull OptionalInt audioTrackPosition) {

    // Lombok builder defaults — its generated setters assign them
    @SuppressWarnings("java:S1068")
    static class SessionRequestBuilder {
      private MediaProbe.MediaProbeBuilder probe = defaultProbeBuilder();
      private Optional<Duration> videoEnd = Optional.empty();
      private OptionalLong videoBitrate = OptionalLong.empty();
      private StreamingOptions.StreamingOptionsBuilder options =
          StreamingOptions.builder().quality(VideoQuality.AUTO);
      private VideoFormatConstraint videoFormatConstraint = VideoFormatConstraint.COPY_OR_ENCODE;
      private OptionalInt audioTrackPosition = OptionalInt.empty();
    }
  }
}
