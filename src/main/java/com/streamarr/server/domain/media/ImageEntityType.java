package com.streamarr.server.domain.media;

public enum ImageEntityType {
  MOVIE,
  SERIES,
  SEASON,
  EPISODE,
  PERSON,
  COMPANY;

  /** Whether an image of this type shows a title. Persons and companies are not titles. */
  public boolean isTitle() {
    return switch (this) {
      case MOVIE, SERIES, SEASON, EPISODE -> true;
      case PERSON, COMPANY -> false;
    };
  }
}
