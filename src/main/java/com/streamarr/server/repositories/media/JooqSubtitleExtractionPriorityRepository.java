package com.streamarr.server.repositories.media;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

@Repository
public class JooqSubtitleExtractionPriorityRepository
    implements SubtitleExtractionPriorityRepository {

  private final DSLContext dsl;

  public JooqSubtitleExtractionPriorityRepository(DSLContext dsl) {
    this.dsl = dsl;
  }

  @Override
  public boolean tryRaisePriority(UUID mediaFileId, SubtitleExtractionPriority priority) {
    return false;
  }
}
