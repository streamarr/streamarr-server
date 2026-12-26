package com.streamarr.server.fixtures;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.services.streaming.events.JobAttemptProgressedEvent;
import com.streamarr.server.services.streaming.events.MediaSegmentPublishedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.streamsession.JobAttemptProgressListener;
import com.streamarr.server.services.streaming.streamsession.ProducerLifecycleService;
import java.util.Optional;

/** What the server publishes when a worker's upload stores a media segment. */
public final class MediaSegmentUploadFixture {

  private MediaSegmentUploadFixture() {}

  /**
   * The event of an upload by the job attempt that runs the segment's variant, from the worker that
   * runs it. The stored segment name carries the variant's label unless the variant is the default
   * one. Empty when the name is not a media segment's or no job attempt of the variant runs.
   */
  public static Optional<MediaSegmentPublishedEvent> publishedByRunningJobAttempt(
      StreamSession session, String storedSegmentName, FakeTranscodeExecutor workers) {
    var variantLabel = variantOf(storedSegmentName);
    var index = SegmentNames.indexOf(storedSegmentName);
    var attempt = workers.runningJobAttempt(session.getRegistration(), variantLabel);
    var worker = workers.runningExecutionTarget(session.getRegistration(), variantLabel);
    if (index.isEmpty() || attempt.isEmpty() || worker.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(
        MediaSegmentPublishedEvent.builder()
            .registration(session.getRegistration())
            .jobAttemptId(attempt.get())
            .variantLabel(variantLabel)
            .segmentIndex(index.getAsInt())
            .executionTarget(worker.get())
            .build());
  }

  /** Reports the job attempt's progress, as each upload does before the server stores its file. */
  public static void reportProgressBefore(
      MediaSegmentPublishedEvent publication, ProducerLifecycleService lifecycle) {
    new JobAttemptProgressListener(lifecycle)
        .onJobAttemptProgressed(
            JobAttemptProgressedEvent.builder()
                .registration(publication.registration())
                .jobAttemptId(publication.jobAttemptId())
                .variantLabel(publication.variantLabel())
                .build());
  }

  private static String variantOf(String storedSegmentName) {
    var slash = storedSegmentName.indexOf('/');
    if (slash < 0) {
      return StreamSession.defaultVariant();
    }

    return storedSegmentName.substring(0, slash);
  }
}
