package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.nio.file.FileSystem;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * One subtitle extraction execution, independent of the scheduler that runs it. Busy workers defer
 * it without a failure. A failed attempt ends as {@link SubtitleExtractionResult.Failed}, which its
 * completion counts; an I/O error escapes so the scheduler retries it with backoff.
 */
@Service
@Builder(toBuilder = true)
@RequiredArgsConstructor
public class SubtitleExtractionExecution {

  private final SubtitleExtractionInputsReader inputs;
  private final SubtitleExtractionReader extractions;
  private final SubtitleExtractor extractor;
  private final SubtitleDocumentStore store;
  private final SubtitleExtractionRepository repository;
  private final FileSystem fileSystem;

  public SubtitleExtractionResult execute(SubtitleExtractionTaskRequest request) {
    throw new UnsupportedOperationException("OpenCode implements this");
  }
}
