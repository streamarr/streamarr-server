package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.services.filepath.FilepathCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.UUID;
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
  private final SubtitleExtractor extractor;
  private final SubtitleDocumentStore store;
  private final SubtitleExtractionRepository repository;
  private final FileSystem fileSystem;

  public SubtitleExtractionResult execute(SubtitleExtractionTaskRequest request) {
    var stored = inputs.inputsOf(request.mediaFileId());
    if (stored.isEmpty()) {
      return new SubtitleExtractionResult.Completed();
    }

    var current = stored.get();
    if (!current.snapshot().equals(request.snapshot())) {
      return new SubtitleExtractionResult.Completed();
    }

    var digest = current.digest();
    if (alreadyExtracted(request, digest)) {
      return new SubtitleExtractionResult.Completed();
    }

    if (current.tracks().isEmpty()) {
      return publishWithoutTracks(request, digest);
    }

    if (!extractor.hasFreeCapacity()) {
      return new SubtitleExtractionResult.Deferred();
    }

    var path = FilepathCodec.decode(fileSystem, request.filepathUri());
    if (!matchesSource(path, request.snapshot())) {
      return new SubtitleExtractionResult.Completed();
    }

    var attempt =
        SubtitleExtractionAttempt.builder()
            .attemptId(UUID.randomUUID())
            .mediaFileId(request.mediaFileId())
            .filepathUri(request.filepathUri())
            .inputs(current)
            .build();

    var end = extractor.extract(attempt);
    if (end.isEmpty()) {
      store.deleteAttempt(attempt.folder());
      return new SubtitleExtractionResult.Deferred();
    }

    return switch (end.get()) {
      case SubtitleExtractionAttemptEnd.Reported(SubtitleExtractionOutcome.Extracted outcome) ->
          storeExtracted(request, path, attempt, outcome);
      case SubtitleExtractionAttemptEnd.Reported(SubtitleExtractionOutcome.Failed failure) ->
          failed(request, attempt, failure);
      case SubtitleExtractionAttemptEnd.EndedWithoutReport() ->
          failed(
              request,
              attempt,
              new SubtitleExtractionOutcome.Failed(
                  SubtitleExtractionFailureReason.ENDED_WITHOUT_REPORT));
    };
  }

  // Reads the database alone, so an execution that waits for a worker reads no file.
  private boolean alreadyExtracted(SubtitleExtractionTaskRequest request, String digest) {
    return repository
        .findCurrent(request.mediaFileId(), request.snapshot())
        .filter(extraction -> extraction.inputsDigest().equals(digest))
        .isPresent();
  }

  private SubtitleExtractionResult publishWithoutTracks(
      SubtitleExtractionTaskRequest request, String digest) {
    repository.publish(
        extraction(request, UUID.randomUUID(), digest)
            .outcome(new SubtitleExtractionOutcome.Extracted(List.of(), List.of()))
            .build());
    return new SubtitleExtractionResult.Completed();
  }

  private SubtitleExtractionResult storeExtracted(
      SubtitleExtractionTaskRequest request,
      Path path,
      SubtitleExtractionAttempt attempt,
      SubtitleExtractionOutcome.Extracted outcome) {
    if (!matchesSource(path, request.snapshot())) {
      store.deleteAttempt(attempt.folder());
      return new SubtitleExtractionResult.Completed();
    }

    if (!repository.publish(
        extraction(request, attempt.attemptId(), attempt.inputs().digest())
            .outcome(outcome)
            .build())) {
      store.deleteAttempt(attempt.folder());
    }

    return new SubtitleExtractionResult.Completed();
  }

  private SubtitleExtractionResult failed(
      SubtitleExtractionTaskRequest request,
      SubtitleExtractionAttempt attempt,
      SubtitleExtractionOutcome.Failed outcome) {
    store.deleteAttempt(attempt.folder());
    return new SubtitleExtractionResult.Failed(
        extraction(request, attempt.attemptId(), attempt.inputs().digest())
            .outcome(outcome)
            .build());
  }

  private boolean matchesSource(Path path, SourceFileSnapshot snapshot) {
    try {
      return SourceFileSnapshot.of(Files.readAttributes(path, BasicFileAttributes.class))
          .equals(snapshot);
    } catch (NoSuchFileException _) {
      return false;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private SubtitleExtraction.SubtitleExtractionBuilder extraction(
      SubtitleExtractionTaskRequest request, UUID attemptId, String digest) {
    return SubtitleExtraction.builder()
        .mediaFileId(request.mediaFileId())
        .attemptId(attemptId)
        .snapshot(request.snapshot())
        .extractionVersion(SubtitleExtractionVersion.CURRENT)
        .inputsDigest(digest);
  }
}
