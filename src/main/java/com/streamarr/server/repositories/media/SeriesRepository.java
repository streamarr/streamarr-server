package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Series;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

@Repository
public interface SeriesRepository extends JpaRepository<Series, UUID>, SeriesRepositoryCustom {

  List<Series> findByLibrary_Id(UUID libraryId);

  @EntityGraph("Series.externalIds")
  List<Series> findWithExternalIdsByLibrary_Id(UUID libraryId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<Series> findForUpdateById(UUID id);
}
