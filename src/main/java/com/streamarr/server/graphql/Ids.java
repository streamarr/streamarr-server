package com.streamarr.server.graphql;

import com.streamarr.server.exceptions.InvalidIdException;
import java.util.Optional;
import java.util.UUID;

/** GraphQL IDs arrive as strings. Malformed IDs produce request errors. */
public final class Ids {

  private Ids() {}

  public static UUID parseUuid(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException _) {
      throw new InvalidIdException(id);
    }
  }

  /** The UUID of an ID only in the lowercase canonical form that {@link UUID#toString} writes. */
  public static Optional<UUID> canonicalUuid(String id) {
    try {
      return Optional.of(UUID.fromString(id)).filter(uuid -> uuid.toString().equals(id));
    } catch (IllegalArgumentException _) {
      return Optional.empty();
    }
  }
}
