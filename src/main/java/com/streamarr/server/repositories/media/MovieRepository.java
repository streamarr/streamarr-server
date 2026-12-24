package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.Movie;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

@Repository
public interface MovieRepository extends JpaRepository<Movie, UUID>, MovieRepositoryCustom {

  List<Movie> findByLibrary_Id(UUID libraryId);

  @EntityGraph("Movie.externalIds")
  List<Movie> findWithExternalIdsByLibrary_Id(UUID libraryId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<Movie> findForUpdateById(UUID id);
}
