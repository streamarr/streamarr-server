package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.ContainedFailureMetrics;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.delivery.HeldSegmentRequests;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import com.streamarr.server.services.streaming.remote.JobAttempts.AuthorizedPublication;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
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
  @NonNull private final Predicate<StreamSessionRegistration> stillRegistered;
  @NonNull private final ApplicationEventPublisher eventPublisher;
  @NonNull private final WorkerCapacityMeters capacityMeters;
  @NonNull private final ContainedFailureMetrics containedFailures;
  private final long startReportTimeoutNanos;

  /** ADR 0037: data accepted for an authorized media segment upload is job attempt progress. */
  @Override
  public void reportUploadProgress(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    var attempt = authorizedAttempt(authenticatedWorkerId, metadata);
    if (attempt.isEmpty()) {
      return;
    }

    // A rendition's segment is no output of the variant, so it reports no progress of the
    // variant and wakes no request held on the variant (#1025).
    if (metadata.hasAudioRenditionSegment()) {
      return;
    }

    reports.publishProgress(attempt.get());
  }

  /** An ended upload's temporary file could not be deleted, so it stays in the segment folder. */
  @Override
  public void countUploadDiscardFailure() {
    containedFailures.countSegmentUploadDiscardFailure();
  }

  private void publishMediaSegment(
      WorkerConnection connection, ActiveJobAttempt attempt, SegmentUploadMetadata metadata) {
    var index = SegmentNames.indexOf(metadata.getSegmentName());
    if (index.isEmpty()) {
      return;
    }

    eventPublisher.publishEvent(
        MediaSegmentPublishedEvent.builder()
            .registration(attempt.registration)
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .variantLabel(metadata.getVariantLabel())
            .segmentIndex(index.getAsInt())
            .executionTarget(connection.executionTargetId())
            .build());
  }

  @Override
  public Optional<StreamSessionRegistration> authorizeUpload(
      UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    return authorizedAttempt(authenticatedWorkerId, metadata).map(attempt -> attempt.registration);
  }

  private Optional<ActiveJobAttempt> authorizedAttempt(
      UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    return registry
        .find(authenticatedWorkerId)
        .flatMap(connection -> jobAttempts.authorizedAttempt(connection, metadata));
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
    var active = jobAttempts.activeAttempt(connection, fromProto(metadata.getJobAttemptId()));
    if (active.isEmpty() || !active.get().awaitEncoder(startReportTimeoutNanos)) {
      return Optional.empty();
    }

    var attempt = active.get();
    var outcome =
        jobAttempts.publishIfStillAuthorized(
            attempt,
            metadata,
            () -> {
              var publication = publish.get();
              return refusedIfEnded(attempt.registration, publication);
            });
    if (metadata.hasAudioRenditionSegment()) {
      announceRenditionSegmentStored(outcome, attempt.registration, metadata);
      return outcome.map(AuthorizedPublication::publication);
    }

    // Credited before the wake, so that a woken request finds the segment counted as the job
    // attempt's output.
    var published = outcome.filter(AuthorizedPublication::isPublished);
    published.ifPresent(_ -> publishMediaSegment(connection, attempt, metadata));
    published.ifPresent(
        _ -> heldRequests.wakeVariant(attempt.registration, metadata.getVariantLabel()));
    published.ifPresent(
        _ -> capacityMeters.segmentPublished(authenticatedWorkerId, connection, metadata));
    published
        .filter(_ -> SegmentNames.indexOf(metadata.getSegmentName()).isPresent())
        .ifPresent(_ ->
            eventPublisher.publishEvent(
                new MediaSegmentStoredEvent(
                    attempt.registration,
                    SegmentNames.storedSegmentName(
                        metadata.getVariantLabel(), metadata.getSegmentName()))));
    return outcome.map(AuthorizedPublication::publication);
  }

  // Asked once the store has answered: the store learns of an end only when it deletes the files.
  // A stream session that ends after this check still has the segment announced, but under its own
  // registration. UnservedSegments counts that until the cleanup, and no later start shares it.
  private SegmentPublication refusedIfEnded(
      StreamSessionRegistration registration, SegmentPublication publication) {
    return stillRegistered.test(registration)
        ? publication
        : SegmentPublication.STREAM_SESSION_ENDED;
  }

  // A rendition's segment is no output of the variant, so it wakes no request held on the
  // variant and credits no production speed; it announces the store and wakes the rendition's
  // holders (#1025).
  private void announceRenditionSegmentStored(
      Optional<AuthorizedPublication> outcome,
      StreamSessionRegistration registration,
      SegmentUploadMetadata metadata) {
    var published = outcome.filter(AuthorizedPublication::isPublished);
    if (published.isEmpty()) {
      return;
    }

    var streamIndex = metadata.getAudioRenditionSegment().getStreamIndex();
    eventPublisher.publishEvent(
        AudioRenditionSegmentStoredEvent.builder()
            .registration(registration)
            .jobAttemptId(fromProto(metadata.getJobAttemptId()))
            .startSequenceNumber(published.get().startSequenceNumber())
            .streamIndex(streamIndex)
            .segmentName(metadata.getSegmentName())
            .build());
    heldRequests.wakeAudioRendition(registration, streamIndex);
  }
}
