package com.streamarr.server.support;

import java.util.Comparator;
import java.util.UUID;

/** The order in which PostgreSQL sorts UUIDs: byte by byte, each byte read as unsigned. */
public final class PostgresUuidOrder {

  public static final Comparator<UUID> ORDER =
      Comparator.comparing(UUID::getMostSignificantBits, Long::compareUnsigned)
          .thenComparing(UUID::getLeastSignificantBits, Long::compareUnsigned);

  private PostgresUuidOrder() {}
}
