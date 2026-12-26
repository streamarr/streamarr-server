package com.streamarr.server.repositories;

import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.visibility.CertifiedItemCount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Counts Library items that one policy shows. The stored letter index counts all of them. */
public interface VisibleItemCountRepository {

  /** One unsaved row for each Library and letter that has a movie or series the policy shows. */
  List<LibraryMetadata> countByLetter(
      Collection<UUID> libraryIds, ContentVisibilityPolicy visibility);

  /** Every movie and series of the Library, so that a policy can be applied to the counts later. */
  List<CertifiedItemCount> countByLetterAndCertification(UUID libraryId);
}
