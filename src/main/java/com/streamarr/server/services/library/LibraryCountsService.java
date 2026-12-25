package com.streamarr.server.services.library;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.repositories.LibraryMetadataRepository;
import com.streamarr.server.repositories.VisibleItemCountRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LibraryCountsService {

  private final LibraryMetadataRepository metadataRepository;
  private final VisibleItemCountRepository visibleItemCountRepository;
  private final AuthorizationService authorizationService;

  /** Counts the items that the selected Profile may see in each Library. */
  @Transactional(readOnly = true)
  public Map<UUID, Counts> getItemCounts(
      AuthenticatedIdentity identity, Collection<UUID> libraryIds) {
    var buckets =
        letterCounts(authorizationService.contentVisibility(identity), libraryIds).stream()
            .collect(Collectors.groupingBy(LibraryMetadata::getLibraryId));
    return libraryIds.stream()
        .collect(
            Collectors.toMap(
                Function.identity(),
                id ->
                    new Counts(
                        buckets.getOrDefault(id, List.of()).stream()
                            .sorted(Comparator.comparing(LibraryMetadata::getLetter))
                            .toList())));
  }

  /**
   * How many items of the Library a restricted Profile sees under each letter. Empty for an
   * unrestricted Profile.
   */
  @Transactional(readOnly = true)
  public Optional<Map<AlphabetLetter, Integer>> findRestrictedCounts(
      AuthenticatedIdentity identity, UUID libraryId) {
    var visibility = authorizationService.contentVisibility(identity);
    if (visibility instanceof Unrestricted) {
      return Optional.empty();
    }

    return Optional.of(
        letterCounts(visibility, List.of(libraryId)).stream()
            .collect(Collectors.toMap(LibraryMetadata::getLetter, LibraryMetadata::getItemCount)));
  }

  private List<LibraryMetadata> letterCounts(
      ContentVisibilityPolicy visibility, Collection<UUID> libraryIds) {
    if (visibility instanceof Unrestricted) {
      return metadataRepository.findByLibraryIdIn(libraryIds);
    }

    return visibleItemCountRepository.countByLetter(libraryIds, visibility);
  }

  public record Counts(List<LibraryMetadata> alphabetIndex) {
    public Counts {
      alphabetIndex = List.copyOf(alphabetIndex);
    }

    public int total() {
      return alphabetIndex.stream().mapToInt(LibraryMetadata::getItemCount).sum();
    }
  }
}
