package com.streamarr.server.services.library;

import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.Unrestricted;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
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
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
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

  /** The counts that one operation compares its notices with. */
  public WatchedCounts watch(AuthenticatedIdentity identity, UUID libraryId) {
    return new WatchedCounts(() -> findRestrictedCounts(identity, libraryId));
  }

  /**
   * What the Library holds now, for a restricted Profile. Empty for an unrestricted one. It decides
   * what a subscriber may learn, so counts that cannot be read fail as an unreadable policy does.
   */
  private Optional<RestrictedCounts> findRestrictedCounts(
      AuthenticatedIdentity identity, UUID libraryId) {
    var visibility = authorizationService.contentVisibility(identity);
    if (visibility instanceof Unrestricted) {
      return Optional.empty();
    }

    try {
      var items = visibleItemCountRepository.countByLetterAndCertification(libraryId);
      return Optional.of(new RestrictedCounts(libraryId, visibility, items));
    } catch (DataAccessException failure) {
      log.error("The items of library {} could not be counted", libraryId, failure);
      throw new AuthorizationUnavailableException();
    }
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
