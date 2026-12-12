package com.streamarr.server.services.streaming.remote.upload;

import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface SegmentUploadSessions {

  boolean authorizesUpload(UUID authenticatedWorkerId, SegmentUploadMetadata metadata);

  void reportUploadProgress(UUID authenticatedWorkerId, SegmentUploadMetadata metadata);

  void countUploadDiscardFailure();

  Optional<SegmentPublication> publishIfAuthorized(
      UUID authenticatedWorkerId,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish);
}
