package com.streamarr.server.services.streaming;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/**
 * Counts failures that streaming catches and carries on from, under one metric name. The {@code
 * operation} label names the operation that failed. The subtitle sweep counts its own failures too.
 */
@Component
public class ContainedFailureMetrics {

  private static final String CONTAINED_FAILURES = "streamarr.streaming.contained_failures";

  private final Counter learnedStreamEndStoreFailures;
  private final Counter segmentUploadDiscardFailures;
  private final Counter retentionReadFailures;
  private final Counter storedProgressReadFailures;
  private final Counter diskSpaceReadFailures;
  private final Counter subtitleExtractionNoticeFailures;
  private final Counter removedMediaFileReadFailures;
  private final Counter uploadBudgetUseNoticeFailures;

  public ContainedFailureMetrics(@NonNull MeterRegistry meterRegistry) {
    learnedStreamEndStoreFailures = failuresOf("learned_stream_end_store", meterRegistry);
    segmentUploadDiscardFailures = failuresOf("segment_upload_discard", meterRegistry);
    retentionReadFailures = failuresOf("retention_read", meterRegistry);
    storedProgressReadFailures = failuresOf("stored_progress_read", meterRegistry);
    diskSpaceReadFailures = failuresOf("disk_space_read", meterRegistry);
    subtitleExtractionNoticeFailures = failuresOf("subtitle_extraction_notice", meterRegistry);
    removedMediaFileReadFailures = failuresOf("removed_media_file_read", meterRegistry);
    uploadBudgetUseNoticeFailures = failuresOf("upload_budget_use_notice", meterRegistry);
  }

  private static Counter failuresOf(String operation, MeterRegistry meterRegistry) {
    return Counter.builder(CONTAINED_FAILURES)
        .description("Failures that streaming caught and carried on from, by the failed operation")
        .tag("operation", operation)
        .register(meterRegistry);
  }

  /** The database did not store a stream end time that a completed job attempt reported. */
  public void countLearnedStreamEndStoreFailure() {
    learnedStreamEndStoreFailures.increment();
  }

  /** An ended segment upload's temporary file could not be deleted from the segment folder. */
  public void countSegmentUploadDiscardFailure() {
    segmentUploadDiscardFailures.increment();
  }

  public void countRetentionReadFailure() {
    retentionReadFailures.increment();
  }

  /** The reaper could not read whether another server instance got a direct play's reports. */
  public void countStoredProgressReadFailure() {
    storedProgressReadFailures.increment();
  }

  public void countDiskSpaceReadFailure() {
    diskSpaceReadFailures.increment();
  }

  /** The announcer could not check a stream session for its finished subtitle extraction. */
  public void countSubtitleExtractionNoticeFailure() {
    subtitleExtractionNoticeFailures.increment();
  }

  /** The database did not say which media files that sessions here play still exist. */
  public void countRemovedMediaFileReadFailure() {
    removedMediaFileReadFailures.increment();
  }

  /** The announcer could not tell the playback sessions that the upload budget turned on or off. */
  public void countUploadBudgetUseNoticeFailure() {
    uploadBudgetUseNoticeFailures.increment();
  }
}
