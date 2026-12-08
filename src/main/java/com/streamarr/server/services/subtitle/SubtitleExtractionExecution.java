package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.subtitle.SubtitleExtraction;
import com.streamarr.server.domain.subtitle.SubtitleExtractionFailureReason;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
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

    if (alreadyExtracted(request, current.digest())) {
      return new SubtitleExtractionResult.Completed();
    }

    if (current.tracks().isEmpty()) {
      return publishWithoutTracks(request.mediaFileId(), current);
    }

    if (!extractor.hasFreeCapacity()) {
      return new SubtitleExtractionResult.Deferred();
    }

    var attempt =
        SubtitleExtractionAttempt.builder()
            .attemptId(UUID.randomUUID())
            .mediaFileId(request.mediaFileId())
            .filepathUri(request.filepathUri())
            .inputs(current)
            .build();
    if (!matchesSource(attempt)) {
      return new SubtitleExtractionResult.Completed();
    }

    return take(attempt);
  }

  private SubtitleExtractionResult take(SubtitleExtractionAttempt attempt) {
    try (var files = new UnpublishedAttemptFiles(store, attempt.folder())) {
      var end = extractor.extract(attempt);
      if (end.isEmpty()) {
        return new SubtitleExtractionResult.Deferred();
      }

      var current = inputs.inputsOf(attempt.mediaFileId());
      if (current.isEmpty()) {
        return new SubtitleExtractionResult.Completed();
      }

      if (!current.get().digest().equals(attempt.inputs().digest())) {
        return new SubtitleExtractionResult.InputsChanged();
      }

      return switch (end.get()) {
        case SubtitleExtractionAttemptEnd.Reported(SubtitleExtractionOutcome.Extracted outcome) ->
            publish(attempt, outcome, files);
        case SubtitleExtractionAttemptEnd.Reported(SubtitleExtractionOutcome.Failed failure) ->
            failed(attempt, failure);
        case SubtitleExtractionAttemptEnd.EndedWithoutReport() ->
            failed(
                attempt,
                new SubtitleExtractionOutcome.Failed(
                    SubtitleExtractionFailureReason.ENDED_WITHOUT_REPORT));
      };
    }
  }

  // Reads the database alone, so an execution that waits for a worker reads no file.
  private boolean alreadyExtracted(SubtitleExtractionTaskRequest request, String digest) {
    return repository
        .findCurrent(request.mediaFileId(), request.snapshot())
        .filter(extraction -> extraction.inputsDigest().equals(digest))
        .isPresent();
  }

  private SubtitleExtractionResult publishWithoutTracks(
      UUID mediaFileId, SubtitleExtractionInputs inputs) {
    repository.publish(
        extraction(mediaFileId, UUID.randomUUID(), inputs)
            .outcome(new SubtitleExtractionOutcome.Extracted(List.of(), List.of()))
            .build());
    return new SubtitleExtractionResult.Completed();
  }

  private SubtitleExtractionResult publish(
      SubtitleExtractionAttempt attempt,
      SubtitleExtractionOutcome.Extracted outcome,
      UnpublishedAttemptFiles files) {
    if (matchesSource(attempt)
        && repository.publish(extraction(attempt).outcome(outcome).build())) {
      files.keep();
    }

    return new SubtitleExtractionResult.Completed();
  }

  private SubtitleExtractionResult failed(
      SubtitleExtractionAttempt attempt, SubtitleExtractionOutcome.Failed outcome) {
    return new SubtitleExtractionResult.Failed(extraction(attempt).outcome(outcome).build());
  }

  private boolean matchesSource(SubtitleExtractionAttempt attempt) {
    var path = FilepathCodec.decode(fileSystem, attempt.filepathUri());
    try {
      return SourceFileSnapshot.of(Files.readAttributes(path, BasicFileAttributes.class))
          .equals(attempt.inputs().snapshot());
    } catch (NoSuchFileException _) {
      return false;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static SubtitleExtraction.SubtitleExtractionBuilder extraction(
      SubtitleExtractionAttempt attempt) {
    return extraction(attempt.mediaFileId(), attempt.attemptId(), attempt.inputs());
  }

  private static SubtitleExtraction.SubtitleExtractionBuilder extraction(
      UUID mediaFileId, UUID attemptId, SubtitleExtractionInputs inputs) {
    return SubtitleExtraction.builder()
        .mediaFileId(mediaFileId)
        .attemptId(attemptId)
        .snapshot(inputs.snapshot())
        .extractionVersion(SubtitleExtractionVersion.CURRENT)
        .inputsDigest(inputs.digest());
  }

  // Deletes the attempt's folder when the attempt ends in any way but a published extraction,
  // an exception included; a failed delete is suppressed into that exception.
  @RequiredArgsConstructor
  private static final class UnpublishedAttemptFiles implements AutoCloseable {

    private final SubtitleDocumentStore store;
    private final SubtitleAttemptFolder folder;
    private boolean published;

    void keep() {
      published = true;
    }

    @Override
    public void close() {
      if (!published) {
        store.deleteAttempt(folder);
      }
    }
  }
}
