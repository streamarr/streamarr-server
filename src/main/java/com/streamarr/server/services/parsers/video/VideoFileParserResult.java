package com.streamarr.server.services.parsers.video;

import com.streamarr.server.domain.ExternalSourceType;
import lombok.Builder;

public record VideoFileParserResult(
    String title, String year, String externalId, ExternalSourceType externalSource) {

  @Builder(toBuilder = true)
  // compact constructor for @Builder
  public VideoFileParserResult {}

  /** Ignores case, and reads dots and repeated spaces as one space. */
  public boolean hasSameTitleAs(VideoFileParserResult other) {
    return comparable(title).equalsIgnoreCase(comparable(other.title));
  }

  private static String comparable(String title) {
    return title.replaceAll("[.\\s]+", " ").strip();
  }
}
