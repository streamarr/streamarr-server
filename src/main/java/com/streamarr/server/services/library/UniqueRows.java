package com.streamarr.server.services.library;

import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Creates a row that a unique constraint keys. When another writer, such as another server
 * instance, stored the row first, the create rolls back and every writer uses the stored row.
 */
final class UniqueRows {

  private UniqueRows() {}

  /** {@code create} commits or rolls back on its own, so call this outside any transaction. */
  static <T> T createOrUseStored(Supplier<T> create, Supplier<Optional<T>> stored) {
    try {
      return create.get();
    } catch (DataIntegrityViolationException conflict) {
      return stored.get().orElseThrow(() -> conflict);
    }
  }
}
