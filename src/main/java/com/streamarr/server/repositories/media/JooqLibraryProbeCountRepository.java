package com.streamarr.server.repositories.media;

import static com.streamarr.server.jooq.generated.tables.MediaFile.MEDIA_FILE;
import static com.streamarr.server.jooq.generated.tables.MediaFileContainerInfo.MEDIA_FILE_CONTAINER_INFO;
import static com.streamarr.server.jooq.generated.tables.MediaFileProbeTaskRequest.MEDIA_FILE_PROBE_TASK_REQUEST;

import com.streamarr.server.domain.task.LibraryProbeCounts;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class JooqLibraryProbeCountRepository implements LibraryProbeCountRepository {

  private final DSLContext dsl;

  @Override
  @Transactional(readOnly = true)
  public LibraryProbeCounts countProbes(UUID libraryId) {
    var saved = MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.isNotNull();
    var failed = MEDIA_FILE_PROBE_TASK_REQUEST.FAILED_AT.isNotNull();
    return dsl.select(
            DSL.count().filterWhere(saved),
            DSL.count().filterWhere(saved.not().and(failed)),
            DSL.count().filterWhere(saved.not().and(failed.not())))
        .from(MEDIA_FILE)
        .join(MEDIA_FILE_PROBE_TASK_REQUEST)
        .on(MEDIA_FILE_PROBE_TASK_REQUEST.MEDIA_FILE_ID.eq(MEDIA_FILE.ID))
        .leftJoin(MEDIA_FILE_CONTAINER_INFO)
        .on(MEDIA_FILE_CONTAINER_INFO.MEDIA_FILE_ID.eq(MEDIA_FILE.ID))
        .and(MEDIA_FILE_CONTAINER_INFO.SOURCE_SIZE.eq(MEDIA_FILE_PROBE_TASK_REQUEST.SOURCE_SIZE))
        .and(
            MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_EPOCH_SECOND.eq(
                MEDIA_FILE_PROBE_TASK_REQUEST.SOURCE_MODIFIED_EPOCH_SECOND))
        .and(
            MEDIA_FILE_CONTAINER_INFO.SOURCE_MODIFIED_NANOS.eq(
                MEDIA_FILE_PROBE_TASK_REQUEST.SOURCE_MODIFIED_NANOS))
        .and(
            MEDIA_FILE_CONTAINER_INFO.PROBE_VERSION.ge(MEDIA_FILE_PROBE_TASK_REQUEST.PROBE_VERSION))
        .where(MEDIA_FILE.LIBRARY_ID.eq(libraryId))
        .fetchSingle(record ->
            LibraryProbeCounts.builder()
                .saved(record.value1())
                .failed(record.value2())
                .pending(record.value3())
                .build());
  }
}
