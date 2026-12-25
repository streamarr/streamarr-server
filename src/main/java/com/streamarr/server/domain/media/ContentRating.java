package com.streamarr.server.domain.media;

import jakarta.persistence.Embeddable;
import java.util.List;

@Embeddable
public record ContentRating(String system, String value, String country) {

  /** The certifications of a title that stores this rating, or null when it has none. */
  public static List<ContentRating> certificationsOf(ContentRating stored) {
    if (stored == null) {
      return List.of();
    }

    return List.of(stored);
  }
}
