package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.services.streaming.events.MediaSegmentStoredEvent;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Counts the media segments stored for an HLS stream session and removed unserved, following a
 * session from {@link #streamSessionStarts} until a count, which callers make after deleting its
 * segments. Races around that count can put it off by one segment.
 */
@Component
@RequiredArgsConstructor
public class UnservedSegments {

  @NonNull private final UnservedSegmentMetrics metrics;

  private final ConcurrentHashMap<StreamSessionRegistration, SessionSegments> followed =
      new ConcurrentHashMap<>();
  private volatile boolean serverShuttingDown;

  /** Call before the stream session's first job attempt starts, so before it stores a segment. */
  public void streamSessionStarts(@NonNull StreamSessionRegistration registration) {
    followed.put(registration, SessionSegments.none());
  }

  @EventListener
  public void onMediaSegmentStored(@NonNull MediaSegmentStoredEvent event) {
    var segments = followed.get(event.registration());
    if (segments != null) {
      segments.stored().add(event.storedSegmentName());
    }
  }

  public void served(
      @NonNull StreamSessionRegistration registration, @NonNull String storedSegmentName) {
    var segments = followed.get(registration);
    if (segments != null) {
      segments.served().add(storedSegmentName);
    }
  }

  /**
   * Call before the server's shutdown ends the stream sessions. From then on, a stream session that
   * ends is counted as removed by the shutdown.
   */
  public void serverShutdownBegins() {
    serverShuttingDown = true;
  }

  public void countAfterSessionEnded(@NonNull StreamSessionRegistration registration) {
    var unserved = stopFollowing(registration);
    if (serverShuttingDown) {
      metrics.countAtServerShutdown(unserved);
      return;
    }

    metrics.countAfterSessionEnded(unserved);
  }

  public void countAfterDiskPressureEviction(@NonNull StreamSessionRegistration registration) {
    metrics.countAfterDiskPressureEviction(stopFollowing(registration));
  }

  public void countAfterSessionStartFailed(@NonNull StreamSessionRegistration registration) {
    metrics.countAfterSessionStartFailed(stopFollowing(registration));
  }

  /**
   * Counts the unserved segments of every stream session that is still followed when the server
   * stops: the segment store deletes those sessions' segments as it shuts down. The shutdown ends
   * the other stream sessions before, and each of those is counted as it ends.
   */
  @PreDestroy
  public void serverShutsDown() {
    List.copyOf(followed.keySet())
        .forEach(registration -> metrics.countAtServerShutdown(stopFollowing(registration)));
  }

  // The map hands a session's segments to one caller, so a session is counted once.
  private int stopFollowing(StreamSessionRegistration registration) {
    var segments = followed.remove(registration);
    if (segments == null) {
      return 0;
    }

    return segments.unserved();
  }

  /**
   * One stream session's segments, by the name under which the segment store keeps each. A served
   * segment stays served when a job attempt stores it again, and a request can be answered with a
   * segment before the segment is announced as stored.
   */
  private record SessionSegments(Set<String> stored, Set<String> served) {

    static SessionSegments none() {
      return new SessionSegments(ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet());
    }

    int unserved() {
      return (int) stored.stream().filter(name -> !served.contains(name)).count();
    }
  }
}
