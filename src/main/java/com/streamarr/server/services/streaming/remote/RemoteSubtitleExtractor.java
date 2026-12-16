package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;

import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.streaming.remote.protocol.RemoteMediaSourceMapper;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportLimits;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractor;
import com.streamarr.transcode.v1.SubtitleExtractionRequest;
import com.streamarr.transcode.v1.SubtitleExtractionTrack;
import com.streamarr.transcode.v1.VideoStreamCaptions;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import lombok.Builder;
import lombok.NonNull;

/**
 * Sends subtitle extraction attempts to the workers that advertise the current subtitle extraction
 * version, hold the source namespace and have a free unit.
 */
public final class RemoteSubtitleExtractor implements SubtitleExtractor {

  private final WorkerSessions sessions;
  private final UUID sourceNamespaceId;
  private final RemoteMediaSourceMapper sourceMapper;
  private final SubtitleDocumentStore documentStore;

  @Builder
  private RemoteSubtitleExtractor(
      @NonNull WorkerSessions sessions,
      @NonNull UUID sourceNamespaceId,
      @NonNull Path sourceRoot,
      @NonNull SubtitleDocumentStore documentStore) {
    this.sessions = sessions;
    this.documentStore = documentStore;
    this.sourceNamespaceId = sourceNamespaceId;
    sourceMapper = new RemoteMediaSourceMapper(sourceNamespaceId, sourceRoot);
  }

  @Override
  public boolean hasFreeCapacity() {
    var capacity =
        sessions.subtitleExtractionCapacity(
            sourceNamespaceId, SubtitleExtractionVersion.TEXT_SUBTITLES);
    return capacity.freeUnits() > 0;
  }

  @Override
  public Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt) {
    var request = request(attempt);
    if (breaksTheTrackRules(request)) {
      return Optional.of(
          new SubtitleExtractionAttemptEnd.Reported(
              new SubtitleExtractionOutcome.Failed(
                  SubtitleExtractionFailureReason.INVALID_REQUEST)));
    }

    var started =
        sessions.startSubtitleExtraction(
            request,
            new SubtitleReportTarget(attempt.inputs().tracks(), documentStore, attempt.folder()));
    if (started.isEmpty()) {
      return Optional.empty();
    }

    try {
      return started.get().awaitEnd();
    } catch (InterruptedException _) {
      started.get().stopWaiting();
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  // The worker fails such a request whole, so no worker ever takes it (issue #60).
  private static boolean breaksTheTrackRules(SubtitleExtractionRequest request) {
    var sources =
        request.getTracksList().stream()
            .map(track -> track.toBuilder().clearLanguage().clearRightToLeft().build())
            .distinct()
            .count();
    return request.getTracksCount() > SubtitleReportLimits.TRACK_LIMIT
        || sources < request.getTracksCount();
  }

  private SubtitleExtractionRequest request(SubtitleExtractionAttempt attempt) {
    var inputs = attempt.inputs();
    return SubtitleExtractionRequest.newBuilder()
        .setSubtitleExtractionAttemptId(toProto(attempt.attemptId()))
        .setSubtitleExtractionVersion(inputs.extractionVersion())
        .setSource(sourceMapper.map(FilepathCodec.decode(attempt.filepathUri())))
        .addAllTracks(inputs.tracks().stream().map(this::track).toList())
        .build();
  }

  // The domain and the worker contract both name a track SubtitleExtractionTrack.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private SubtitleExtractionTrack track(
      com.streamarr.server.domain.subtitle.SubtitleExtractionTrack track) {
    var request = SubtitleExtractionTrack.newBuilder().setRightToLeft(track.rightToLeft());
    switch (track.source()) {
      case SubtitleTrackSource.InFileStream(var streamIndex) -> request.setStreamIndex(streamIndex);
      // The worker contract names a PGS track's stream by the same field.
      case SubtitleTrackSource.InFilePgsStream(var streamIndex) ->
          request.setStreamIndex(streamIndex);
      case SubtitleTrackSource.SubtitleFile(var uri) ->
          request.setSubtitleFile(sourceMapper.map(FilepathCodec.decode(uri.toString())));
      case SubtitleTrackSource.VideoStreamCaptions(var videoStreamIndex) ->
          request.setVideoStreamCaptions(
              VideoStreamCaptions.newBuilder().setVideoStreamIndex(videoStreamIndex));
    }

    track.languageTag().ifPresent(request::setLanguage);
    return request.build();
  }
}
