package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.SNAPSHOT;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probeFailed;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler.Scheduled;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Subtitle extraction requester")
class SubtitleExtractionRequesterTest {

  private static final String FILEPATH_URI = "file:///library/Movie%20(2026)/Movie%20(2026).mkv";

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeSubtitleExtractionScheduler scheduler = new FakeSubtitleExtractionScheduler();
  private final SubtitleExtractionInputsReader inputs =
      new SubtitleExtractionInputsReader(new PersistedProbeReader(outcomes));
  private final SubtitleExtractionRequester requester =
      SubtitleExtractionRequester.builder()
          .inputs(inputs)
          .extractions(extractions)
          .requests(scheduler)
          .build();

  @Test
  @DisplayName(
      "Should schedule the extraction at the probed priority when a stored outcome has no stored"
          + " extraction")
  void shouldScheduleTheExtractionAtTheProbedPriorityWhenAStoredOutcomeHasNoStoredExtraction() {
    storeOutcomeWithASubRipStream();

    requester.onProbeOutcomeStored(new ProbeOutcomeStoredEvent(mediaFileId, FILEPATH_URI));

    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.PROBED));
  }

  @Test
  @DisplayName(
      "Should schedule the extraction when the stored extraction of the snapshot read other"
          + " inputs")
  void shouldScheduleTheExtractionWhenTheStoredExtractionOfTheSnapshotReadOtherInputs() {
    storeOutcomeWithASubRipStream();
    storeExtractionWithDigest("the digest of the inputs before a same-snapshot probe");

    requester.onProbeOutcomeStored(new ProbeOutcomeStoredEvent(mediaFileId, FILEPATH_URI));

    assertThat(scheduler.scheduledFor(mediaFileId))
        .contains(new Scheduled(requestOfTheStoredSnapshot(), SubtitleExtractionPriority.PROBED));
  }

  @Test
  @DisplayName("Should schedule nothing when the stored extraction read the current inputs")
  void shouldScheduleNothingWhenTheStoredExtractionReadTheCurrentInputs() {
    storeOutcomeWithASubRipStream();
    storeExtractionWithDigest(inputs.inputsOf(mediaFileId).orElseThrow().digest());

    var needed =
        requester.requestIfNeeded(
            mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.STREAM_SESSION);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
  }

  @Test
  @DisplayName("Should schedule nothing when the stored outcome is a failed probe")
  void shouldScheduleNothingWhenTheStoredOutcomeIsAFailedProbe() {
    outcomes.publish(probeFailed(mediaFileId, SNAPSHOT));

    var needed =
        requester.requestIfNeeded(mediaFileId, FILEPATH_URI, SubtitleExtractionPriority.BACKFILL);

    assertThat(needed).isFalse();
    assertThat(scheduler.scheduledFor(mediaFileId)).isEmpty();
  }

  private void storeOutcomeWithASubRipStream() {
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT, subtitleStream(2, "subrip", "eng")));
    extractions.storeProbeOutcome(mediaFileId, SNAPSHOT);
  }

  private void storeExtractionWithDigest(String inputsDigest) {
    assertThat(
            extractions.publish(
                SubtitleExtractionFixture.withoutTracksBuilder(mediaFileId)
                    .inputsDigest(inputsDigest)
                    .build()))
        .isTrue();
  }

  private SubtitleExtractionTaskRequest requestOfTheStoredSnapshot() {
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(mediaFileId)
        .filepathUri(FILEPATH_URI)
        .snapshot(SNAPSHOT)
        .build();
  }
}
