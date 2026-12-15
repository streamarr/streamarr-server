package com.streamarr.server.services.streaming;

import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeDecision;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.streamarr.server.domain.streaming.TranscodeStatus;
import com.streamarr.server.properties.StreamingProperties;
import java.util.Optional;

/** Counts active video encodes and in-flight starts against the configured limit (ADR 0089). */
final class TranscodeLimit {

  private int reservedSlots;

  synchronized long freeSlots(
      StreamingProperties properties, RuntimeStreamSessionRegistry runtimeRegistry) {
    var activeAttempts =
        runtimeRegistry.findAll().stream()
            .filter(TranscodeLimit::countsAgainstLimit)
            .mapToLong(TranscodeLimit::countActiveAttempts)
            .sum();
    return properties.maxConcurrentTranscodes() - activeAttempts - reservedSlots;
  }

  /** Holds a place until the caller saves the started attempt or dispatch unwinds. */
  synchronized Optional<Reservation> tryReserve(
      StreamSession session,
      StreamingProperties properties,
      RuntimeStreamSessionRegistry runtimeRegistry) {
    if (!countsAgainstLimit(session)) {
      return Optional.of(() -> {});
    }

    if (freeSlots(properties, runtimeRegistry) <= 0) {
      return Optional.empty();
    }

    reservedSlots++;
    return Optional.of(this::releaseReservation);
  }

  private synchronized void releaseReservation() {
    reservedSlots--;
  }

  interface Reservation extends AutoCloseable {

    @Override
    void close();
  }

  static boolean occupiesSlot(StreamSession session, String variantLabel) {
    return countsAgainstLimit(session)
        && session.getVariantHandle(variantLabel).filter(TranscodeLimit::occupiesSlot).isPresent();
  }

  // A direct-play stream session starts no job attempt and holds no transcode decision.
  static boolean countsAgainstLimit(StreamSession session) {
    return session.getDelivery() == StreamDelivery.HLS
        && countsAgainstLimit(session.getTranscodeDecision());
  }

  // Copying video is exempt even when the audio is encoded.
  static boolean countsAgainstLimit(TranscodeDecision decision) {
    return !decision.transcodeMode().copiesVideo();
  }

  private static long countActiveAttempts(StreamSession session) {
    return session.getVariantHandles().values().stream()
        .filter(TranscodeLimit::occupiesSlot)
        .count();
  }

  private static boolean occupiesSlot(TranscodeHandle handle) {
    return handle.status() == TranscodeStatus.ACTIVE;
  }
}
