package com.streamarr.server.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * @param requestBodyLimit the longest request body on the GraphQL path; a longer one gets HTTP 413
 */
@ConfigurationProperties(prefix = "graphql.http")
public record GraphQlHttpProperties(DataSize requestBodyLimit) {

  private static final String LIMIT = "graphql.http.request-body-limit";

  // The GraphQL transport reads the body with InputStream.readNBytes, which returns at most
  // Integer.MAX_VALUE - 8 bytes, the JDK's largest array.
  private static final long LONGEST_READABLE_BYTES = Integer.MAX_VALUE - 8L;

  public GraphQlHttpProperties {
    if (requestBodyLimit == null) {
      throw new IllegalArgumentException(LIMIT + " is required.");
    }

    var bytes = requestBodyLimit.toBytes();
    if (bytes <= 0 || bytes > LONGEST_READABLE_BYTES) {
      throw new IllegalArgumentException(
          "%s must be positive and at most %d bytes, but was %s."
              .formatted(LIMIT, LONGEST_READABLE_BYTES, requestBodyLimit));
    }
  }
}
