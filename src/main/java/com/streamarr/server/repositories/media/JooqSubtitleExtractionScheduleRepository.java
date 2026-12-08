package com.streamarr.server.repositories.media;

import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.streamarr.server.config.SubtitleExtractionScheduler;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.services.subtitle.SubtitleExtractionTask;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JooqSubtitleExtractionScheduleRepository
    implements SubtitleExtractionScheduleRepository {

  private static final Table<?> SCHEDULED_EXTRACTIONS =
      DSL.table(DSL.name(SubtitleExtractionScheduler.TABLE_NAME));
  private static final Field<String> TASK_NAME = DSL.field(DSL.name("task_name"), String.class);
  private static final Field<String> TASK_INSTANCE =
      DSL.field(DSL.name("task_instance"), String.class);
  private static final Field<byte[]> TASK_DATA = DSL.field(DSL.name("task_data"), byte[].class);
  private static final Field<Instant> EXECUTION_TIME =
      DSL.field(DSL.name("execution_time"), Instant.class);
  private static final Field<Boolean> PICKED = DSL.field(DSL.name("picked"), Boolean.class);
  private static final Field<Long> VERSION = DSL.field(DSL.name("version"), Long.class);
  private static final Field<Short> PRIORITY = DSL.field(DSL.name("priority"), Short.class);

  private final DSLContext dsl;
  private final Serializer serializer;
  private final Clock clock;

  // Writes the columns that db-scheduler's own insert writes. Its plain insert fails on a competing
  // schedule and aborts the caller's transaction; ON CONFLICT waits for that schedule and keeps it.
  @Override
  public void scheduleIfAbsent(
      SubtitleExtractionTaskRequest request, SubtitleExtractionPriority priority) {
    dsl.insertInto(SCHEDULED_EXTRACTIONS)
        .set(TASK_NAME, SubtitleExtractionTask.NAME)
        .set(TASK_INSTANCE, request.mediaFileId().toString())
        .set(TASK_DATA, serializer.serialize(request))
        .set(EXECUTION_TIME, clock.instant())
        .set(PICKED, false)
        .set(VERSION, 1L)
        .set(PRIORITY, (short) priority.value())
        .onConflict(TASK_NAME, TASK_INSTANCE)
        .doNothing()
        .execute();
  }
}
