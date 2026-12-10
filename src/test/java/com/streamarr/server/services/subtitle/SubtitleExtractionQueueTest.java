package com.streamarr.server.services.subtitle;

import static com.streamarr.server.domain.task.SubtitleExtractionPriority.BACKFILL;
import static com.streamarr.server.domain.task.SubtitleExtractionPriority.PROBED;
import static com.streamarr.server.domain.task.SubtitleExtractionPriority.STREAM_SESSION;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.SNAPSHOT;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static com.streamarr.server.services.subtitle.SubtitleExtractionQueue.REQUESTS_METRIC;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.ProbedMediaFile;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakeProbedMediaFileRepository;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler.Scheduled;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.properties.SubtitleExtractionProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.events.subtitle.PlayableMediaFileRequestedEvent;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import com.streamarr.server.services.events.subtitle.SubtitleExtractionFinishedEvent;
import com.streamarr.server.services.events.subtitle.SubtitleFileChangedEvent;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.support.SignallingMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Subtitle extraction queue")
class SubtitleExtractionQueueTest {

  private static final Duration BOUND = Duration.ofSeconds(10);
  private static final String CUE = "1\n00:00:01,000 --> 00:00:02,000\nA line\n";

  // The queue's extractions list no track, so no file of theirs lies on disk.
  @TempDir private static Path storagePath;

  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeSubtitleExtractionScheduler scheduler = new FakeSubtitleExtractionScheduler();
  private final FakeProbedMediaFileRepository probedFiles = new FakeProbedMediaFileRepository();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final SignallingMeterRegistry meters = new SignallingMeterRegistry();
  private final SubtitleExtractionInputsReader inputs =
      new SubtitleExtractionInputsReader(
          new PersistedProbeReader(outcomes), FileSystems.getDefault());
  private SubtitleExtractionQueue queue = queueBuilder().build();

  @AfterEach
  void closeQueue() {
    queue.close();
  }

  @Nested
  @DisplayName("Startup backfill")
  class Backfill {

    @Test
    @DisplayName(
        "Should request each probed file's extraction at the backfill priority when the file has"
            + " no current extraction")
    void
        shouldRequestEachProbedFilesExtractionAtTheBackfillPriorityWhenTheFileHasNoCurrentExtraction() {
      var unextracted = probedFile();
      var otherUnextracted = probedFile();
      var extracted = extractedFile();

      queue.backfill();
      meters.awaitCounted("completed");

      assertThat(scheduler.scheduledFor(unextracted.mediaFileId()))
          .contains(scheduledAt(unextracted, BACKFILL));
      assertThat(scheduler.scheduledFor(otherUnextracted.mediaFileId()))
          .contains(scheduledAt(otherUnextracted, BACKFILL));
      assertThat(scheduler.scheduledFor(extracted.mediaFileId())).isEmpty();
    }

    @Test
    @DisplayName(
        "Should request the extraction of every probed file when the probed files fill more than"
            + " one page")
    void shouldRequestTheExtractionOfEveryProbedFileWhenTheProbedFilesFillMoreThanOnePage() {
      var files =
          IntStream.rangeClosed(0, SubtitleExtractionQueue.PAGE_SIZE)
              .mapToObj(_ -> probedFile())
              .toList();

      queue.backfill();
      meters.awaitCounted("completed");

      assertThat(files)
          .hasSize(SubtitleExtractionQueue.PAGE_SIZE + 1)
          .allSatisfy(file -> assertThat(priorityOf(file)).contains(BACKFILL));
    }

    @Test
    @DisplayName("Should request no extraction when the setting turns the startup backfill off")
    void shouldRequestNoExtractionWhenTheSettingTurnsTheStartupBackfillOff() {
      var unextracted = probedFile();
      replaceQueue(
          queueBuilder()
              .properties(SubtitleExtractionProperties.builder().backfillAtStartup(false).build()));

      queue.backfill();
      queue.close();

      assertThat(scheduler.scheduledFor(unextracted.mediaFileId())).isEmpty();
      assertThat(meters.find(REQUESTS_METRIC).tag("trigger", "backfill").counters()).isEmpty();
    }

    @Test
    @DisplayName("Should end the backfill as failed when a page of probed files cannot be read")
    void shouldEndTheBackfillAsFailedWhenAPageOfProbedFilesCannotBeRead() {
      replaceQueue(
          queueBuilder()
              .probedFiles(
                  (_, _) -> {
                    throw new IllegalStateException("The database refused the read");
                  }));

      queue.backfill();
      meters.awaitCounted("failed");

      assertThat(countOf("backfill", "failed")).isOne();
    }

    @Test
    @DisplayName("Should request no further extraction when the queue closes during the backfill")
    void shouldRequestNoFurtherExtractionWhenTheQueueClosesDuringTheBackfill()
        throws InterruptedException {
      probedFile();
      probedFile();
      var requested = new CopyOnWriteArrayList<UUID>();
      var requesting = new CountDownLatch(1);
      replaceQueue(
          queueBuilder()
              .requester(
                  requesterWith(
                      (request, _) -> {
                        requested.add(request.mediaFileId());
                        requesting.countDown();
                        awaitInterrupt();
                      })));

      queue.backfill();
      await(requesting);
      queue.close();
      meters.awaitCounted("cancelled");

      assertThat(requested).hasSize(1);
      assertThat(countOf("backfill", "cancelled")).isOne();
    }

    @Test
    @DisplayName(
        "Should end the backfill as cancelled when the queue closes while a page of probed files"
            + " is read")
    void shouldEndTheBackfillAsCancelledWhenTheQueueClosesWhileAPageOfProbedFilesIsRead()
        throws InterruptedException {
      var reading = new CountDownLatch(1);
      replaceQueue(
          queueBuilder()
              .probedFiles(
                  (_, _) -> {
                    reading.countDown();
                    awaitInterrupt();
                    throw new IllegalStateException("The read ended at the interrupt");
                  }));

      queue.backfill();
      await(reading);
      queue.close();
      meters.awaitCounted("cancelled");

      assertThat(countOf("backfill", "cancelled")).isOne();
      assertThat(countOf("backfill", "failed")).isZero();
    }
  }

  @Nested
  @DisplayName("Request after a probe")
  class ProbeRequest {

    @Test
    @DisplayName(
        "Should request the file's extraction at the probed priority and count it as requested"
            + " when a probe stores an outcome that no stored extraction read")
    void
        shouldRequestTheFilesExtractionAtTheProbedPriorityAndCountItAsRequestedWhenAProbeStoresAnOutcomeThatNoStoredExtractionRead() {
      var file = probedFile();

      queue.onProbeOutcomeStored(probeOutcomeStored(file));
      meters.awaitCounted("requested");

      assertThat(scheduler.scheduledFor(file.mediaFileId())).contains(scheduledAt(file, PROBED));
      assertThat(countOf("probe", "requested")).isOne();
    }

    @Test
    @DisplayName(
        "Should schedule nothing and count the request as not needed when the file has a current"
            + " extraction")
    void shouldScheduleNothingAndCountTheRequestAsNotNeededWhenTheFileHasACurrentExtraction() {
      var file = extractedFile();

      queue.onProbeOutcomeStored(probeOutcomeStored(file));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
      assertThat(countOf("probe", "not_needed")).isOne();
    }

    @Test
    @DisplayName("Should count the request as failed when the extraction cannot be scheduled")
    void shouldCountTheRequestAsFailedWhenTheExtractionCannotBeScheduled() {
      var file = probedFile();
      replaceQueue(
          queueBuilder()
              .requester(
                  requesterWith(
                      (_, _) -> {
                        throw new IllegalStateException("The scheduler table is unavailable");
                      })));

      queue.onProbeOutcomeStored(probeOutcomeStored(file));
      meters.awaitCounted("failed");

      assertThat(countOf("probe", "failed")).isOne();
    }

    @Test
    @DisplayName(
        "Should schedule nothing and count the request as cancelled when a probe stores an outcome"
            + " after close")
    void shouldScheduleNothingAndCountTheRequestAsCancelledWhenAProbeStoresAnOutcomeAfterClose() {
      var file = probedFile();
      queue.close();

      queue.onProbeOutcomeStored(probeOutcomeStored(file));

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
      assertThat(countOf("probe", "cancelled")).isOne();
    }
  }

  @Nested
  @DisplayName("Move ahead for playback")
  class MoveAhead {

    @Test
    @DisplayName(
        "Should raise the file's queued extraction to the stream session priority when a stream"
            + " session requests the file")
    void
        shouldRaiseTheFilesQueuedExtractionToTheStreamSessionPriorityWhenAStreamSessionRequestsTheFile() {
      var file = probedFile();
      queue.backfill();
      meters.awaitCounted("completed");

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));
      meters.awaitCounted("moved");

      assertThat(scheduler.scheduledFor(file.mediaFileId()))
          .contains(scheduledAt(file, STREAM_SESSION));
    }

    @Test
    @DisplayName(
        "Should schedule the file's extraction at the stream session priority when none is"
            + " scheduled")
    void shouldScheduleTheFilesExtractionAtTheStreamSessionPriorityWhenNoneIsScheduled() {
      var file = probedFile();

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));
      meters.awaitCounted("moved");

      assertThat(scheduler.scheduledFor(file.mediaFileId()))
          .contains(scheduledAt(file, STREAM_SESSION));
    }

    @Test
    @DisplayName("Should schedule nothing when the file has a current extraction")
    void shouldScheduleNothingWhenTheFileHasACurrentExtraction() {
      var file = extractedFile();

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
    }

    @Test
    @DisplayName("Should schedule nothing when the media file was removed")
    void shouldScheduleNothingWhenTheMediaFileWasRemoved() {
      var file = probedFile();
      mediaFiles.deleteById(file.mediaFileId());

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
    }

    @Test
    @DisplayName("Should count the move as failed when the extraction cannot be raised")
    void shouldCountTheMoveAsFailedWhenTheExtractionCannotBeRaised() {
      var file = probedFile();
      replaceQueue(
          queueBuilder()
              .priorities(
                  (_, _) -> {
                    throw new IllegalStateException("The scheduler table is unavailable");
                  }));

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));
      meters.awaitCounted("failed");

      assertThat(countOf("playback", "failed")).isOne();
    }

    @Test
    @DisplayName("Should schedule nothing when a stream session requests the file after close")
    void shouldScheduleNothingWhenAStreamSessionRequestsTheFileAfterClose() {
      var file = probedFile();
      queue.close();

      queue.onPlayableMediaFileRequested(new PlayableMediaFileRequestedEvent(file.mediaFileId()));

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
      assertThat(countOf("playback", "cancelled")).isOne();
    }
  }

  @Nested
  @DisplayName("Request after a subtitle file changes")
  class SubtitleFileRequest {

    @TempDir private Path folder;

    @Test
    @DisplayName(
        "Should request the media file's extraction at the probed priority and count it as"
            + " requested when a subtitle file of the media file appears")
    void shouldRequestTheMediaFilesExtractionAtTheProbedPriorityWhenASubtitleFileOfItAppears()
        throws IOException {
      var movie = extractedFileIn(folder, "Movie.mkv");
      var subtitleFile = Files.writeString(folder.resolve("Movie.en.srt"), CUE);

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("requested");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).contains(scheduledAt(movie, PROBED));
      assertThat(countOf("watcher", "requested")).isOne();
    }

    @Test
    @DisplayName(
        "Should request the media file's extraction when a subtitle file that its stored"
            + " extraction read disappears")
    void shouldRequestTheMediaFilesExtractionWhenASubtitleFileThatItsExtractionReadDisappears()
        throws IOException {
      var subtitleFile = Files.writeString(folder.resolve("Movie.en.srt"), CUE);
      var movie = extractedFileIn(folder, "Movie.mkv");
      Files.delete(subtitleFile);

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("requested");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).contains(scheduledAt(movie, PROBED));
    }

    @Test
    @DisplayName(
        "Should request only the extraction of the media file whose base name the subtitle file"
            + " carries when the folder holds two media files")
    void shouldRequestOnlyTheExtractionOfTheMediaFileWhoseBaseNameTheSubtitleFileCarries()
        throws IOException {
      var movie = extractedFileIn(folder, "Movie.mkv");
      var sequel = extractedFileIn(folder, "Sequel.mkv");
      var subtitleFile = Files.writeString(folder.resolve("Sequel.en.srt"), CUE);

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("requested");

      assertThat(scheduler.scheduledFor(sequel.mediaFileId()))
          .contains(scheduledAt(sequel, PROBED));
      assertThat(scheduler.scheduledFor(movie.mediaFileId())).isEmpty();
    }

    @Test
    @DisplayName(
        "Should schedule nothing and count the request as not needed when the stored extraction"
            + " already read the subtitle file")
    void shouldScheduleNothingWhenTheStoredExtractionAlreadyReadTheSubtitleFile()
        throws IOException {
      var subtitleFile = Files.writeString(folder.resolve("Movie.en.srt"), CUE);
      var movie = extractedFileIn(folder, "Movie.mkv");

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).isEmpty();
      assertThat(countOf("watcher", "not_needed")).isOne();
    }

    @Test
    @DisplayName(
        "Should count the request as not needed when no media file has the subtitle file's base"
            + " name")
    void shouldCountTheRequestAsNotNeededWhenNoMediaFileHasTheSubtitleFilesBaseName()
        throws IOException {
      Files.writeString(folder.resolve("Movie.nfo"), "<movie/>");
      var subtitleFile = Files.writeString(folder.resolve("Movie.en.srt"), CUE);

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("not_needed");

      assertThat(countOf("watcher", "not_needed")).isOne();
    }

    @Test
    @EnabledOnOs(
        value = OS.LINUX,
        disabledReason = "macOS file systems refuse a name that is not valid UTF-8")
    @DisplayName(
        "Should schedule nothing and count the request as not needed when the subtitle file's name"
            + " is not valid UTF-8")
    void shouldScheduleNothingWhenTheSubtitleFilesNameIsNotValidUtf8() throws IOException {
      var movie =
          probedFileAt(
              FilepathCodec.encode(Files.writeString(folder.resolve("Movie.mkv"), "media bytes")));
      var subtitleFile =
          Files.writeString(Path.of(URI.create(folder.toUri() + "Movie.%FF.srt")), CUE);

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).isEmpty();
      assertThat(countOf("watcher", "not_needed")).isOne();
    }

    @Test
    @DisplayName("Should count the request as not needed when the subtitle file's folder is gone")
    void shouldCountTheRequestAsNotNeededWhenTheSubtitleFilesFolderIsGone() {
      var gone = folder.resolve("Gone").resolve("Movie.en.srt");

      queue.onSubtitleFileChanged(changed(gone));
      meters.awaitCounted("not_needed");

      assertThat(countOf("watcher", "not_needed")).isOne();
    }

    @Test
    @DisplayName("Should count the request as failed when the extraction cannot be scheduled")
    void shouldCountTheRequestAsFailedWhenTheExtractionCannotBeScheduled() throws IOException {
      extractedFileIn(folder, "Movie.mkv");
      var subtitleFile = Files.writeString(folder.resolve("Movie.en.srt"), CUE);
      replaceQueue(
          queueBuilder()
              .requester(
                  requesterWith(
                      (_, _) -> {
                        throw new IllegalStateException("The scheduler table is unavailable");
                      })));

      queue.onSubtitleFileChanged(changed(subtitleFile));
      meters.awaitCounted("failed");

      assertThat(countOf("watcher", "failed")).isOne();
    }

    private static SubtitleFileChangedEvent changed(Path subtitleFile) {
      return new SubtitleFileChangedEvent(FilepathCodec.encode(subtitleFile));
    }
  }

  @Nested
  @DisplayName("Request after an extraction finishes")
  class FinishedExtractionRequest {

    @TempDir private Path folder;

    @Test
    @DisplayName(
        "Should request the media file's extraction at the probed priority and count it as"
            + " requested when a subtitle file changed after the finished extraction read it")
    void shouldRequestTheMediaFilesExtractionWhenASubtitleFileChangedAfterTheExtractionReadIt()
        throws IOException {
      var movie = extractedFileIn(folder, "Movie.mkv");
      Files.writeString(folder.resolve("Movie.en.srt"), CUE);

      queue.onSubtitleExtractionFinished(finished(movie));
      meters.awaitCounted("requested");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).contains(scheduledAt(movie, PROBED));
      assertThat(countOf("completion", "requested")).isOne();
    }

    @Test
    @DisplayName(
        "Should schedule nothing and count the request as not needed when the finished extraction"
            + " read the current inputs")
    void shouldScheduleNothingWhenTheFinishedExtractionReadTheCurrentInputs() throws IOException {
      Files.writeString(folder.resolve("Movie.en.srt"), CUE);
      var movie = extractedFileIn(folder, "Movie.mkv");

      queue.onSubtitleExtractionFinished(finished(movie));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(movie.mediaFileId())).isEmpty();
      assertThat(countOf("completion", "not_needed")).isOne();
    }

    @Test
    @DisplayName(
        "Should schedule nothing and count the request as not needed when the media file was"
            + " removed")
    void shouldScheduleNothingWhenTheFinishedExtractionsMediaFileWasRemoved() {
      var file = probedFile();
      mediaFiles.deleteById(file.mediaFileId());

      queue.onSubtitleExtractionFinished(finished(file));
      meters.awaitCounted("not_needed");

      assertThat(scheduler.scheduledFor(file.mediaFileId())).isEmpty();
      assertThat(countOf("completion", "not_needed")).isOne();
    }

    @Test
    @DisplayName("Should count the request as failed when the extraction cannot be scheduled")
    void shouldCountTheRequestAsFailedWhenTheFinishedExtractionCannotBeScheduledAgain() {
      var file = probedFile();
      replaceQueue(
          queueBuilder()
              .requester(
                  requesterWith(
                      (_, _) -> {
                        throw new IllegalStateException("The scheduler table is unavailable");
                      })));

      queue.onSubtitleExtractionFinished(finished(file));
      meters.awaitCounted("failed");

      assertThat(countOf("completion", "failed")).isOne();
    }

    private static SubtitleExtractionFinishedEvent finished(ProbedMediaFile file) {
      return new SubtitleExtractionFinishedEvent(file.mediaFileId());
    }
  }

  private SubtitleExtractionQueue.SubtitleExtractionQueueBuilder queueBuilder() {
    return SubtitleExtractionQueue.builder()
        .requester(requesterWith(scheduler))
        .probedFiles(probedFiles)
        .mediaFiles(mediaFiles)
        .fileSystem(FileSystems.getDefault())
        .priorities(scheduler)
        .properties(SubtitleExtractionProperties.builder().build())
        .meterRegistry(meters);
  }

  private SubtitleExtractionRequester requesterWith(SubtitleExtractionRequests requests) {
    return SubtitleExtractionRequester.builder()
        .inputs(inputs)
        .extractions(
            new SubtitleExtractionReader(
                extractions,
                new SubtitleDocumentStore(
                    new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)),
                    new FakeServerSettingsRepository()),
                new SimpleMeterRegistry()))
        .requests(requests)
        .build();
  }

  private void replaceQueue(SubtitleExtractionQueue.SubtitleExtractionQueueBuilder builder) {
    queue.close();
    queue = builder.build();
  }

  /** A media file whose stored outcome lists one SubRip stream and that has no extraction. */
  private ProbedMediaFile probedFile() {
    return probedFileAt("file:///library/" + UUID.randomUUID() + ".mkv");
  }

  private ProbedMediaFile probedFileAt(String filepathUri) {
    var mediaFile = MediaFile.builder().filepathUri(filepathUri).build();
    mediaFile.setId(UUID.randomUUID());
    mediaFiles.save(mediaFile);
    assertThat(
            outcomes.publish(
                probedWith(mediaFile.getId(), SNAPSHOT, subtitleStream(2, "subrip", "eng"))))
        .isTrue();
    extractions.storeProbeOutcome(mediaFile.getId(), SNAPSHOT);
    var file = new ProbedMediaFile(mediaFile.getId(), mediaFile.getFilepathUri());
    probedFiles.add(file);
    return file;
  }

  private ProbedMediaFile extractedFile() {
    return extracted(probedFile());
  }

  // The media file at this name in the folder, with an extraction of the folder's subtitle files.
  private ProbedMediaFile extractedFileIn(Path folder, String fileName) throws IOException {
    var path = Files.writeString(folder.resolve(fileName), "media bytes");
    return extracted(probedFileAt(FilepathCodec.encode(path)));
  }

  private ProbedMediaFile extracted(ProbedMediaFile file) {
    var current = inputs.inputsOf(file.mediaFileId(), file.filepathUri()).orElseThrow();
    assertThat(
            extractions.publish(
                SubtitleExtractionFixture.withoutTracksBuilder(file.mediaFileId())
                    .inputsDigest(current.digest())
                    .build()))
        .isTrue();
    return file;
  }

  private static ProbeOutcomeStoredEvent probeOutcomeStored(ProbedMediaFile file) {
    return new ProbeOutcomeStoredEvent(file.mediaFileId(), file.filepathUri());
  }

  private static Scheduled scheduledAt(ProbedMediaFile file, SubtitleExtractionPriority priority) {
    return new Scheduled(
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(file.mediaFileId())
            .filepathUri(file.filepathUri())
            .snapshot(SNAPSHOT)
            .build(),
        priority);
  }

  private Optional<SubtitleExtractionPriority> priorityOf(ProbedMediaFile file) {
    return scheduler.scheduledFor(file.mediaFileId()).map(Scheduled::priority);
  }

  private double countOf(String trigger, String outcome) {
    return meters.counter(REQUESTS_METRIC, "trigger", trigger, "outcome", outcome).count();
  }

  private static void await(CountDownLatch latch) throws InterruptedException {
    assertThat(latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)).isTrue();
  }

  // Holds the queue's thread until close interrupts it, and keeps the thread's interrupt.
  private static void awaitInterrupt() {
    try {
      if (!new CountDownLatch(1).await(BOUND.toSeconds(), TimeUnit.SECONDS)) {
        throw new IllegalStateException("Close never interrupted the queue's thread");
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
