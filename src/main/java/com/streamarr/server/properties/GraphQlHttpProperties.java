package com.streamarr.server.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * @param requestBodyLimit the longest request body on the GraphQL path; a longer one gets HTTP 413
 */
@ConfigurationProperties(prefix = "graphql.http")
public record GraphQlHttpProperties(DataSize requestBodyLimit) {

  private static final String LIMIT = "graphql.http.request-body-limit";

  // The GraphQL transport reads a body that fits into one byte array.
  private static final DataSize UPPER_BOUND = DataSize.ofGigabytes(2);

  public GraphQlHttpProperties {
    if (requestBodyLimit == null) {
      throw new IllegalArgumentException(LIMIT + " is required.");
    }

    if (requestBodyLimit.toBytes() <= 0 || requestBodyLimit.compareTo(UPPER_BOUND) >= 0) {
      throw new IllegalArgumentException(
          "%s must be positive and less than 2GB, but was %s.".formatted(LIMIT, requestBodyLimit));
    }
  }
}
