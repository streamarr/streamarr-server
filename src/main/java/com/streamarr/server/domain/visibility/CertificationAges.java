package com.streamarr.server.domain.visibility;

import com.streamarr.server.domain.media.ContentRating;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.Stream;

/** Turns a title's certifications into one age (ADR 0015). */
final class CertificationAges {

  private static final Map<String, Map<String, Integer>> AGE_BY_RATING_BY_REGION =
      Map.of(
          "US",
          Map.ofEntries(
              Map.entry("G", 0),
              Map.entry("TV-G", 0),
              Map.entry("TV-Y", 0),
              Map.entry("TV-Y7", 7),
              Map.entry("TV-Y7-FV", 7),
              Map.entry("PG", 10),
              Map.entry("TV-PG", 10),
              Map.entry("PG-13", 13),
              Map.entry("TV-14", 14),
              Map.entry("R", 17),
              Map.entry("TV-MA", 17),
              Map.entry("NC-17", 18)));

  private static final List<String> FALLBACK_REGIONS = List.of("US");

  private CertificationAges() {}

  /** Empty when no certification has a known age in the region or a fallback region. */
  static OptionalInt resolve(Collection<ContentRating> certifications, String ratingRegion) {
    return Stream.concat(Stream.of(ratingRegion), FALLBACK_REGIONS.stream())
        .map(region -> highestAgeIn(certifications, region))
        .filter(OptionalInt::isPresent)
        .findFirst()
        .orElseGet(OptionalInt::empty);
  }

  static List<ContentRating> knownCertifications() {
    return AGE_BY_RATING_BY_REGION.entrySet().stream()
        .flatMap(region ->
            region.getValue().keySet().stream()
                .map(rating -> new ContentRating(null, rating, region.getKey())))
        .toList();
  }

  private static OptionalInt highestAgeIn(Collection<ContentRating> certifications, String region) {
    var ageByRating = AGE_BY_RATING_BY_REGION.getOrDefault(region, Map.of());
    return certifications.stream()
        .filter(certification -> region.equals(certification.country()))
        .filter(certification -> certification.value() != null)
        .filter(certification -> ageByRating.containsKey(certification.value()))
        .mapToInt(certification -> ageByRating.get(certification.value()))
        .max();
  }
}
