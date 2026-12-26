package com.streamarr.server.services.library;

import java.util.Optional;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * The counts of a Library as one operation knows them. The operation registers and delivers on two
 * threads, so each of them reads, compares and remembers in one step.
 */
public final class WatchedCounts {

  private final Supplier<Optional<RestrictedCounts>> current;
  private Optional<RestrictedCounts> known;

  WatchedCounts(@NonNull Supplier<Optional<RestrictedCounts>> current) {
    this.current = current;
    this.known = current.get();
  }

  /** Whether the visible counts changed before the operation could hear of it. */
  public synchronized boolean missedChange() {
    if (known.isEmpty()) {
      return false;
    }

    var now = current.get();
    var changed = now.isPresent() && !now.get().showsTheSameAs(known.get());
    // Without known counts the next notice comes in any case.
    known = changed ? Optional.empty() : now;
    return changed;
  }

  /** What the next notice brings, or nothing when the Profile sees the same counts as before. */
  public synchronized Optional<Notice> nextNotice() {
    var earlier = known;
    known = current.get();
    // A notice with the same counts would tell a restricted Profile that a hidden item changed.
    var same = known.isPresent() && earlier.filter(known.get()::showsTheSameAs).isPresent();
    return same ? Optional.empty() : Optional.of(new Notice(known));
  }

  /** The counts that were compared, or none for a Profile without a Content Ceiling. */
  public record Notice(@NonNull Optional<RestrictedCounts> counts) {}
}
