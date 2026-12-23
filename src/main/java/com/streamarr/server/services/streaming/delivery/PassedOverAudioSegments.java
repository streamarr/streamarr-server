package com.streamarr.server.services.streaming.delivery;

import com.streamarr.server.domain.streaming.SourceEndedEarly;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.events.AudioRenditionSegmentStoredEvent;
import com.streamarr.server.services.streaming.events.JobAttemptCompletedEvent;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Evidence that a job attempt passed over an audio rendition's media segment: per start of a stream
 * session, each recorded attempt's start and what it stored or completed through. Evidence is never
 * tied to the session's variant handles, so an attempt a seek replaced still counts (ADR 0043).
 */
@Component
@RequiredArgsConstructor
public class PassedOverAudioSegments {

  @NonNull private final RuntimeStreamSessionRegistry runtimeRegistry;

  private final ConcurrentHashMap<StreamSessionRegistration, SessionEvidence> sessions =
      new ConcurrentHashMap<>();

  @EventListener
  public void onAudioRenditionSegmentStored(@NonNull AudioRenditionSegmentStoredEvent event) {
    var storedIndex = SegmentNames.indexOf(event.segmentName());
    if (storedIndex.isEmpty()) {
      return;
    }

    var evidence = evidenceFor(event.registration());
    if (evidence == null) {
      return;
    }

    evidence.stored(event, storedIndex.getAsInt());
  }

  @EventListener
  public void onJobAttemptCompleted(@NonNull JobAttemptCompletedEvent event) {
    var evidence = evidenceFor(event.registration());
    if (evidence == null) {
      return;
    }

    evidence.completed(event);
  }

  /**
   * Whether a job attempt of the session started at or before {@code segmentIndex} and either
   * completed through it or stored a later media segment of the audio rendition at {@code
   * streamIndex}.
   */
  public boolean passedOver(
      @NonNull StreamSessionRegistration registration, int streamIndex, int segmentIndex) {
    var evidence = sessions.get(registration);
    return evidence != null && evidence.passedOver(streamIndex, segmentIndex);
  }

  public void forgetSession(@NonNull StreamSessionRegistration registration) {
    sessions.remove(registration);
  }

  private SessionEvidence evidenceFor(StreamSessionRegistration registration) {
    return sessions.compute(registration, (_, live) -> evidenceWhileLive(registration, live));
  }

  // Destruction removes the session from the registry before forgetSession drops its entry, so
  // looking inside the entry's compute never recreates a destroyed session's entry.
  private SessionEvidence evidenceWhileLive(
      StreamSessionRegistration registration, SessionEvidence live) {
    if (live != null || runtimeRegistry.find(registration).isEmpty()) {
      return live;
    }

    return new SessionEvidence();
  }

  // One stream session's evidence; its own monitor gives passedOver a consistent read.
  private static final class SessionEvidence {

    private final Map<UUID, AttemptEvidence> attempts = new HashMap<>();

    private synchronized void stored(
        @NonNull AudioRenditionSegmentStoredEvent event, int storedIndex) {
      attempt(event.jobAttemptId(), event.startSequenceNumber())
          .stored(event.streamIndex(), storedIndex);
    }

    // A completion without a report ended at the advertised end, so it covers every segment.
    private synchronized void completed(@NonNull JobAttemptCompletedEvent event) {
      attempt(event.jobAttemptId(), event.startSequenceNumber())
          .completedThrough(
              event
                  .sourceEndedEarly()
                  .map(SourceEndedEarly::lastSegmentWithSourceMedia)
                  .orElse(Integer.MAX_VALUE));
    }

    private synchronized boolean passedOver(int streamIndex, int segmentIndex) {
      return attempts.values().stream()
          .anyMatch(attempt -> attempt.passedOver(streamIndex, segmentIndex));
    }

    private AttemptEvidence attempt(UUID jobAttemptId, int start) {
      return attempts.computeIfAbsent(jobAttemptId, _ -> new AttemptEvidence(start));
    }
  }

  private static final class AttemptEvidence {

    private final int start;
    private int completedThrough = Integer.MIN_VALUE;
    private final Map<Integer, Integer> highestStoredSegmentIndex = new HashMap<>();

    private AttemptEvidence(int start) {
      this.start = start;
    }

    private void stored(int streamIndex, int storedIndex) {
      highestStoredSegmentIndex.merge(streamIndex, storedIndex, Math::max);
    }

    private void completedThrough(int lastSegmentIndex) {
      completedThrough = lastSegmentIndex;
    }

    private boolean passedOver(int streamIndex, int segmentIndex) {
      if (start > segmentIndex) {
        return false;
      }

      if (completedThrough >= segmentIndex) {
        return true;
      }

      return highestStoredSegmentIndex.getOrDefault(streamIndex, Integer.MIN_VALUE) > segmentIndex;
    }
  }
}
