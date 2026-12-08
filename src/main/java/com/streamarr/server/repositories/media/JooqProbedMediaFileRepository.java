package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.media.ProbedMediaFile;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqProbedMediaFileRepository implements ProbedMediaFileRepository {

  private final DSLContext dsl;

  @Override
  public List<ProbedMediaFile> findPageAfter(UUID after, int limit) {
    return List.of();
  }
}
