package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.exceptions.NoFreeJobSlotException;
import com.streamarr.server.exceptions.TranscodeException;
import com.streamarr.server.services.streaming.SegmentRequest;
import com.streamarr.server.services.streaming.VariantWakes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;

/**
 * Starts a new stream session's first job attempt. The call waits only while a full worker may make
 * room, and holds no lock then. Its one deadline also covers a later try with another encoder.
 */
@RequiredArgsConstructor
final class FirstStart {
  private final ProducerLifecycleService producerLifecycle;
  private final VariantWakes wakes;
  private final Clock clock;
  private Optional<Instant> deadline = Optional.empty();

  /** Throws {@link NoFreeJobSlotException} when no worker that can run the start has room. */
  StreamSession start(StreamSession session) {
    try {
      return producerLifecycle.startFirstListedVariant(session);
    } catch (NoFreeJobSlotException noRoom) {
      if (!producerLifecycle.canAskForRoom(session)) {
        throw noRoom;
      }

      waitForRoom(producerLifecycle.firstStartOf(session));
      return session;
    }
  }

  private void waitForRoom(SegmentRequest firstStart) {
    deadline =
        deadline.or(
            () -> Optional.of(clock.instant().plus(producerLifecycle.longestWaitForRoom())));
    var room = RoomForFirstStart.AWAITED;
    while (room == RoomForFirstStart.AWAITED) {
      room = lookOnce(firstStart);
    }

    if (room == RoomForFirstStart.NONE) {
      throw new NoFreeJobSlotException();
    }
  }

  private RoomForFirstStart lookOnce(SegmentRequest firstStart) {
    try (var wake = wakes.nextWake(firstStart.registration(), firstStart.variantLabel())) {
      var remaining = Duration.between(clock.instant(), deadline.orElseThrow());
      if (!remaining.isPositive()) {
        return RoomForFirstStart.NONE;
      }

      var room = producerLifecycle.lookForRoom(firstStart);
      if (room == RoomForFirstStart.AWAITED) {
        await(wake, remaining);
      }

      return room;
    }
  }

  // Each look counts as access, so a long wait looks again before the stream session is idle.
  private void await(VariantWakes.Wake wake, Duration remaining) {
    var untilAccess = producerLifecycle.timeBetweenAccesses();
    try {
      wake.await(remaining.compareTo(untilAccess) < 0 ? remaining : untilAccess);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new TranscodeException(
          "The start was interrupted while it waited for room on a worker", interrupted);
    }
  }
}
