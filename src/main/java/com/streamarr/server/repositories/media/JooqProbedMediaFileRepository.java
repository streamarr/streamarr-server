package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;

import com.streamarr.server.domain.media.ProbedMediaFile;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class JooqProbedMediaFileRepository implements ProbedMediaFileRepository {

  private final DSLContext dsl;

  @Override
  @Transactional(readOnly = true)
  public List<ProbedMediaFile> findPageAfter(UUID after, int limit) {
    return dsl.select(MEDIA_FILE.ID, MEDIA_FILE.FILEPATH_URI)
        .from(MEDIA_FILE)
        .join(MEDIA_FILE_CONTAINER_INFO)
        .on(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(MEDIA_FILE.ID))
        .where(MEDIA_FILE_CONTAINER_INFO.PROBE_ERROR.isNull())
        .and(MEDIA_FILE.ID.gt(after))
        .orderBy(MEDIA_FILE.ID.asc())
        .limit(limit)
        .fetch(row -> new ProbedMediaFile(row.value1(), row.value2()));
  }
}
