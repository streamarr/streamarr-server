package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.fromProto;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.remote.upload.SegmentUploadSessions;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Upload authority of worker sessions that authorize every upload, or none. */
public final class FakeSegmentUploadSessions implements SegmentUploadSessions {

  private final boolean authorizes;

  private FakeSegmentUploadSessions(boolean authorizes) {
    this.authorizes = authorizes;
  }

  /** The authority of a session whose job attempt is running: it publishes every upload. */
  public static SegmentUploadSessions authorizingEveryUpload() {
    return new FakeSegmentUploadSessions(true);
  }

  /** The authority of a worker that has disconnected: it authorizes no upload. */
  public static SegmentUploadSessions disconnected() {
    return new FakeSegmentUploadSessions(false);
  }

  @Override
  public Optional<StreamSessionRegistration> authorizeUpload(
      UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    return authorizes
        ? Optional.of(reg(fromProto(metadata.getStreamSessionId())))
        : Optional.empty();
  }

  @Override
  public void reportUploadProgress(UUID authenticatedWorkerId, SegmentUploadMetadata metadata) {
    // No test of these sessions reads an upload's progress.
  }

  @Override
  public void countUploadDiscardFailure() {
    // No test of these sessions reads the discard failures.
  }

  @Override
  public Optional<SegmentPublication> publishIfAuthorized(
      UUID authenticatedWorkerId,
      SegmentUploadMetadata metadata,
      Supplier<SegmentPublication> publish) {
    if (!authorizes) {
      return Optional.empty();
    }

    return Optional.of(publish.get());
  }
}
