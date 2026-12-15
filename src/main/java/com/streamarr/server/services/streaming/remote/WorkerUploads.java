package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.playlist.SegmentNames;
import com.streamarr.server.services.streaming.remote.JobAttempts.AuthorizedPublication;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.context.ApplicationEventPublisher;

@Builder
final class WorkerUploads implements SegmentUploadSessions {
  @NonNull private final LiveWorkerConnectionRegistry registry;
  @NonNull private final JobAttempts jobAttempts;
  @NonNull private final JobAttemptEvents reports;
  @NonNull private final HeldSegmentRequests heldRequests;
  @NonNull private final ApplicationEventPublisher eventPublisher;
  @NonNull private final WorkerCapacityMeters capacityMeters;
  @NonNull private final ContainedFailureMetrics containedFailures;
  private final long startReportTimeoutNanos;

  /** ADR 0037: data accepted for an authorized media segment upload is job attempt progress. */
  @Override
  public void reportUploadProgress(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    if (!authorizesUpload(authenticatedWorkerId, metadata)) {
      return;
    }

    // A rendition's segment is no output of the variant, so it reports no progress of the
    // variant and wakes no request held on the variant (#1025).
    if (metadata.hasAudioRenditionSegment()) {
      return;
    }

    reports.publishProgress(
        metadata.getStreamSessionId(), metadata.getJobAttemptId(), metadata.getVariantLabel());
  }

  /** An ended upload's temporary file could not be deleted, so it stays in the segment folder. */
  @Override
  public void countUploadDiscardFailure() {
    containedFailures.countSegmentUploadDiscardFailure();
  }

  private void publishMediaSegment(WorkerConnection connection, SegmentUploadMetadata metadata) {
    var index = SegmentNames.indexOf(metadata.getSegmentName());
    if (index.isEmpty()) {
      return;
    }

    eventPublisher.publishEvent(
        MediaSegmentPublishedEvent.builder()
            .streamSessionId(fromProto(metadata.getStreamSessionId()))
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .variantLabel(metadata.getVariantLabel())
            .segmentIndex(index.getAsInt())
            .executionTarget(connection.executionTargetId())
            .build());
  }

  @Override
  public boolean authorizesUpload(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    return registry
        .find(authenticatedWorkerId)
        .map(connection -> jobAttempts.authorizesUpload(connection, metadata))
        .orElse(false);
  }

  /** Empty when the upload no longer belongs to an active job attempt of this connection. */
  @Override
  public Optional<SegmentPublication> publishIfAuthorized(
      UUID authenticatedWorkerId,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish) {
    var current = registry.find(authenticatedWorkerId);
    if (current.isEmpty()) {
      return Optional.empty();
    }

    var connection = current.orElseThrow();
    // The start report needs the connection monitor. Wait outside it, then check the same attempt.
    var attempt = jobAttempts.activeAttempt(connection, fromProto(metadata.getJobAttemptId()));
    if (attempt.isEmpty() || !attempt.get().awaitEncoder(startReportTimeoutNanos)) {
      return Optional.empty();
    }

    var outcome = jobAttempts.publishIfStillAuthorized(attempt.get(), metadata, publish);
    if (metadata.hasAudioRenditionSegment()) {
      announceRenditionSegmentStored(outcome, metadata);
      return outcome.map(AuthorizedPublication::publication);
    }

    // Credited before the wake, so that a woken request finds the segment counted as the job
    // attempt's output.
    var published = outcome.filter(AuthorizedPublication::isPublished);
    published.ifPresent(_ -> publishMediaSegment(connection, metadata));
    outcome.ifPresent(
        _ ->
            heldRequests.wakeVariant(
                fromProto(metadata.getStreamSessionId()), metadata.getVariantLabel()));
    published.ifPresent(
        _ -> capacityMeters.segmentPublished(authenticatedWorkerId, connection, metadata));
    published
        .filter(_ -> SegmentNames.indexOf(metadata.getSegmentName()).isPresent())
        .ifPresent(
            _ ->
                eventPublisher.publishEvent(
                    new MediaSegmentStoredEvent(
                        fromProto(metadata.getStreamSessionId()),
                        SegmentNames.storedSegmentName(
                            metadata.getVariantLabel(), metadata.getSegmentName()))));
    return outcome.map(AuthorizedPublication::publication);
  }

  // A rendition's segment is no output of the variant, so it wakes no request held on the
  // variant and credits no production speed; it announces the store and wakes the rendition's
  // holders (#1025).
  private void announceRenditionSegmentStored(
      Optional<AuthorizedPublication> outcome, SegmentUploadMetadata metadata) {
    var published = outcome.filter(AuthorizedPublication::isPublished);
    if (published.isEmpty()) {
      return;
    }

    var streamSessionId = fromProto(metadata.getStreamSessionId());
    var streamIndex = metadata.getAudioRenditionSegment().getStreamIndex();
    eventPublisher.publishEvent(
        AudioRenditionSegmentStoredEvent.builder()
            .streamSessionId(streamSessionId)
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .startSequenceNumber(published.get().startSequenceNumber())
            .streamIndex(streamIndex)
            .segmentName(metadata.getSegmentName())
            .build());
    heldRequests.wakeAudioRendition(streamSessionId, streamIndex);
  }
}
