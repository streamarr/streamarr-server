package com.streamarr.server.services.streaming.conformance;

import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.EncoderBackend;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.VideoEncodeFeature;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoSampleEntry;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ConformanceClient;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.StartPlaybackSessionRejection;
import com.streamarr.server.services.streaming.WorkerVerifiedCodecFamilies;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.decision.WorkerVideoCopySupport;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.StartPlaybackSessionCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.Builder;
import lombok.NonNull;

/**
 * One Dolby Vision conformance matrix cell: the first Auto format attempt the real services plan
 * for the row's source and client, beside one software worker advertising what the pinned worker
 * image does. Every cell starts from fresh fakes.
 */
@Builder
record ConformanceCell(
    @NonNull ConformanceRow row,
    @NonNull ConformanceClient client,
    @NonNull Optional<StreamSession> session,
    @NonNull Optional<String> refusal,
    @NonNull List<String> streamInfs) {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Set<String> ENCODED_CODEC_FAMILIES = Set.of("h264", "hevc", "av1");
  private static final Set<VideoEncodeFeature> EVERY_ENCODE_FEATURE =
      Set.of(VideoEncodeFeature.values());

  /** Starts the cell's playback session and reads its first format attempt and playlist. */
  static ConformanceCell run(@NonNull ConformanceRow row, @NonNull ConformanceClient client) {
    var mediaFiles = new FakeMediaFileRepository();
    var probes = new FakeMediaFileContainerInfoRepository();
    probes.setDefaultProbe(row.source());
    var playback =
        PlaybackSessionService.builder()
            .eventPublisher(_ -> {})
            .streamingService(streaming(mediaFiles, probes))
            .authorityGate(new FakePlaybackAuthorityGate())
            .executor(Runnable::run)
            .maximumFormatAttempts(4)
            .build();
    return switch (playback.start(start(mediaFiles, client))) {
      case Outcome.Rejected<PlaybackSessionSnapshot, StartPlaybackSessionRejection>(
              var rejections) ->
          refused(row, client).refusal(Optional.of(rejections.toString())).build();
      case Outcome.Accepted<PlaybackSessionSnapshot, StartPlaybackSessionRejection>(var snapshot) ->
          ofSnapshot(row, client, snapshot);
    };
  }

  private static ConformanceCell ofSnapshot(
      ConformanceRow row, ConformanceClient client, PlaybackSessionSnapshot snapshot) {
    if (!(snapshot.currentFormatAttempt() instanceof PlaybackFormatAttempt.Ready(var session))) {
      return refused(row, client)
          .refusal(Optional.of(snapshot.currentFormatAttempt().toString()))
          .build();
    }

    var streamInfs =
        new HlsPlaylistService(PROPERTIES, UploadBudgetFixture.OFF)
            .generateMultivariantPlaylist(session, "conformance")
            .lines()
            .filter(line -> line.startsWith("#EXT-X-STREAM-INF:"))
            .toList();
    return ConformanceCell.builder()
        .row(row)
        .client(client)
        .session(Optional.of(session))
        .refusal(Optional.empty())
        .streamInfs(streamInfs)
        .build();
  }

  private static ConformanceCellBuilder refused(ConformanceRow row, ConformanceClient client) {
    return ConformanceCell.builder()
        .row(row)
        .client(client)
        .session(Optional.empty())
        .streamInfs(List.of());
  }

  /** The decision of the first format attempt; empty when the server refused the session. */
  Optional<TranscodeDecision> decision() {
    return session.map(StreamSession::getTranscodeDecision);
  }

  /** The attribute's value on each variant's EXT-X-STREAM-INF line, without its quotes. */
  List<Optional<String>> attribute(String name) {
    var pattern = Pattern.compile("[:,]" + name + "=(\"[^\"]*\"|[^,]*)");
    return streamInfs.stream()
        .map(pattern::matcher)
        .map(matcher ->
            matcher.find()
                ? Optional.of(matcher.group(1).replace("\"", ""))
                : Optional.<String>empty())
        .toList();
  }

  private static StartPlaybackSessionCommand start(
      FakeMediaFileRepository mediaFiles, ConformanceClient client) {
    var file =
        mediaFiles.save(
            MediaFile.builder()
                .filepathUri("file:///media/movies/dolby-vision.mp4")
                .filename("dolby-vision.mp4")
                .status(MediaFileStatus.MATCHED)
                .size(1_000_000L)
                .build());
    return StartPlaybackSessionCommand.builder()
        .networkRoute(NetworkRoute.INTERNET)
        .playbackSessionId(UUID.randomUUID())
        .mediaFileId(file.getId())
        .identity(identityFor(defaultPlaybackAuthorityBuilder().build()))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).build())
        .capabilityDeclaration(client.declaration())
        .build();
  }

  // The pinned worker image: libx264 for SDR, libx265 and SVT-AV1 with every encode feature, every
  // bitstream rewrite and the dvh1 sample entry, but not dav1.
  private static StreamSessionService streaming(
      FakeMediaFileRepository mediaFiles, FakeMediaFileContainerInfoRepository probes) {
    var workers = new FakeTranscodeExecutor();
    workers.setEncodableVideoCodecFamilies(ENCODED_CODEC_FAMILIES);
    workers.setVerifiedVideoCodecFamiliesByWorker(
        List.of(
            WorkerVerifiedCodecFamilies.builder()
                .workerId(UUID.randomUUID())
                .codecFamilies(ENCODED_CODEC_FAMILIES)
                .build()));
    workers.setTargetEncoders(
        ExecutionTargetId.LOCAL,
        List.of(
            encoder("h264", "libx264", Set.of()),
            encoder("hevc", "libx265", EVERY_ENCODE_FEATURE),
            encoder("av1", "libsvtav1", EVERY_ENCODE_FEATURE)));
    workers.setVideoCopySupportByWorker(
        List.of(
            WorkerVideoCopySupport.builder()
                .plannedOutput(true)
                .bitstreamRewrites(Set.of(BitstreamRewrite.values()))
                .dolbyVisionSampleEntries(Set.of(VideoSampleEntry.DVH1))
                .build()));
    var segments = new FakeSegmentStore();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segments)
            .properties(PROPERTIES)
            .runtimeRegistry(registry)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    return streamSessionServiceBuilder()
        .mediaFileRepository(mediaFiles)
        .connectedWorkers(workers)
        .segmentStore(segments)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(registry)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .build();
  }

  private static WorkerVerifiedEncoder encoder(
      String codecFamily, String encoder, Set<VideoEncodeFeature> features) {
    return WorkerVerifiedEncoder.builder()
        .backend(
            EncoderBackend.builder()
                .codecFamily(codecFamily)
                .encoder(encoder)
                .kind(EncoderBackend.Kind.SOFTWARE)
                .build())
        .keyframeVerified(true)
        .encodeFeatures(features)
        .build();
  }
}
