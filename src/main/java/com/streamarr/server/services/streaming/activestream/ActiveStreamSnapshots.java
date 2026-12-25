package com.streamarr.server.services.streaming.activestream;

import com.streamarr.server.services.streaming.events.ActiveStreamSnapshotChangedEvent;
import com.streamarr.server.services.streaming.events.ProducedRangeMayHaveMovedEvent;
import com.streamarr.server.services.streaming.playbacksession.OtherHolders;
import com.streamarr.server.services.streaming.streamsession.OtherServerInstancesStreams;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The newest snapshot of active streams from each other server instance. A snapshot expires when it
 * sees no update for three intervals, as its server instance most likely stopped.
 */
@Component
@RequiredArgsConstructor
public class ActiveStreamSnapshots implements OtherServerInstancesStreams, OtherHolders {

  /** How often each server instance publishes its snapshot while nothing changes. */
  static final String INTERVAL = "PT5S";

  private static final Duration EXPIRY = Duration.parse(INTERVAL).multipliedBy(3);

  private final Clock clock;
  private final ApplicationEventPublisher eventPublisher;
  private final Map<UUID, Kept> byServerInstance = new ConcurrentHashMap<>();

  private record Kept(Map<UUID, ActiveStreamState> streams, Instant keptAt) {

    private boolean isCurrentAt(Instant now) {
      return now.isBefore(keptAt.plus(EXPIRY));
    }
  }

  /**
   * Replaces the server instance's snapshot and announces each stream that it changed. Once the
   * previous snapshot expired, readers no longer saw its streams, so each stream counts as new.
   */
  public void keep(@NonNull UUID serverInstanceId, @NonNull List<ActiveStreamState> streams) {
    var byPlaybackSession = new LinkedHashMap<UUID, ActiveStreamState>();
    streams.forEach(stream -> byPlaybackSession.put(stream.playbackSessionId(), stream));
    var now = clock.instant();
    var previous =
        Optional.ofNullable(
            byServerInstance.put(serverInstanceId, new Kept(byPlaybackSession, now)));
    announceEnds(previous.map(Kept::streams).orElseGet(Map::of), byPlaybackSession);
    var shown =
        previous.filter(kept -> kept.isCurrentAt(now)).map(Kept::streams).orElseGet(Map::of);
    byPlaybackSession.values().forEach(stream -> announceStream(shown, stream));
  }

  List<ActiveStreamState> activeStreams() {
    return current().flatMap(kept -> kept.streams().values().stream()).toList();
  }

  @Override
  public Map<UUID, Long> countedBitrates() {
    return activeStreams().stream()
        .filter(stream -> stream.countedBitrate().isPresent())
        .collect(
            Collectors.toMap(
                ActiveStreamState::playbackSessionId,
                stream -> stream.countedBitrate().getAsLong(),
                Long::max));
  }

  @Override
  public boolean hold(@NonNull UUID playbackSessionId) {
    return activeStream(playbackSessionId).isPresent();
  }

  @Override
  public boolean count(@NonNull UUID playbackSessionId) {
    return countedBitrates().containsKey(playbackSessionId);
  }

  Optional<ActiveStreamState> activeStream(@NonNull UUID playbackSessionId) {
    return current()
        .flatMap(kept -> Optional.ofNullable(kept.streams().get(playbackSessionId)).stream())
        .findFirst();
  }

  /** Drops every expired snapshot and announces the end of each of its streams. */
  void dropExpired() {
    var now = clock.instant();
    byServerInstance.forEach((serverInstanceId, kept) -> {
      if (!kept.isCurrentAt(now) && byServerInstance.remove(serverInstanceId, kept)) {
        announceEnds(kept.streams(), Map.of());
      }
    });
  }

  private Stream<Kept> current() {
    var now = clock.instant();
    return byServerInstance.values().stream().filter(kept -> kept.isCurrentAt(now));
  }

  private void announceEnds(
      Map<UUID, ActiveStreamState> before, Map<UUID, ActiveStreamState> after) {
    before.keySet().stream()
        .filter(playbackSessionId -> !after.containsKey(playbackSessionId))
        .forEach(this::announceChange);
  }

  // No subscriber sees the counted bitrate, so its change alone announces nothing. A change of the
  // produced range alone goes through the same throttle as this instance's own.
  private void announceStream(Map<UUID, ActiveStreamState> before, ActiveStreamState stream) {
    var previous =
        Optional.ofNullable(before.get(stream.playbackSessionId()))
            .map(kept -> kept.toBuilder().countedBitrate(stream.countedBitrate()).build());
    if (previous.filter(stream::equals).isPresent()) {
      return;
    }

    if (previous.filter(earlier -> onlyProducedRangeMoved(earlier, stream)).isPresent()) {
      eventPublisher.publishEvent(new ProducedRangeMayHaveMovedEvent(stream.playbackSessionId()));
      return;
    }

    announceChange(stream.playbackSessionId());
  }

  private void announceChange(UUID playbackSessionId) {
    eventPublisher.publishEvent(new ActiveStreamSnapshotChangedEvent(playbackSessionId));
  }

  private static boolean onlyProducedRangeMoved(ActiveStreamState before, ActiveStreamState after) {
    return before.toBuilder().producedRange(after.producedRange()).build().equals(after);
  }
}
