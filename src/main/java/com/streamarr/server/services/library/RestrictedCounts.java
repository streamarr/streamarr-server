package com.streamarr.server.services.library;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.CertifiedItemCount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.services.library.LibraryCountsService.Counts;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.NonNull;

/**
 * What a Library held at one moment, and what a restricted Profile could see then. It keeps the
 * hidden items too, so a later policy can be applied to it.
 */
public record RestrictedCounts(
    @NonNull UUID libraryId,
    @NonNull ContentVisibilityPolicy visibility,
    @NonNull List<CertifiedItemCount> items) {

  public RestrictedCounts {
    items = List.copyOf(items);
  }

  /** The counts of the items that the Profile sees. */
  public Counts visible() {
    return new Counts(
        visibleByLetter(items).entrySet().stream()
            .map(counted ->
                LibraryMetadata.builder()
                    .libraryId(libraryId)
                    .letter(counted.getKey())
                    .itemCount(counted.getValue())
                    .build())
            .toList());
  }

  /** Whether the Profile, as its policy is now, sees no difference to an earlier moment. */
  public boolean showsTheSameAs(@NonNull RestrictedCounts earlier) {
    return visibleByLetter(items).equals(visibleByLetter(earlier.items));
  }

  private Map<AlphabetLetter, Integer> visibleByLetter(List<CertifiedItemCount> counts) {
    return counts.stream()
        .filter(count -> visibility.shows(count.certifications()))
        .collect(
            Collectors.groupingBy(
                CertifiedItemCount::letter,
                TreeMap::new,
                Collectors.summingInt(CertifiedItemCount::itemCount)));
  }
}
