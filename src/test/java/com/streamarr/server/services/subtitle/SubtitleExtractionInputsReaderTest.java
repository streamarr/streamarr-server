package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.nio.file.FileSystems;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction inputs reader")
class SubtitleExtractionInputsReaderTest {

  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;
  private static final String FILEPATH_URI = "file:///library/Movie%20(2026)/Movie%20(2026).mkv";

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final SubtitleExtractionInputsReader reader =
      new SubtitleExtractionInputsReader(
          new PersistedProbeReader(outcomes), FileSystems.getDefault());

  @Test
  @DisplayName(
      "Should read each text subtitle stream as a track numbered in stream order when the stored"
          + " outcome lists them")
  void
      shouldReadEachTextSubtitleStreamAsATrackNumberedInStreamOrderWhenTheStoredOutcomeListsThem() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(2, "subrip", "eng"),
            subtitleStream(3, "hdmv_pgs_subtitle", "eng"),
            subtitleStream(4, "ass", "ara"),
            subtitleStream(5, "webvtt", null),
            subtitleStream(6, "mov_text", "heb"),
            subtitleStream(7, "ssa", "und"),
            subtitleStream(8, "dvd_subtitle", "fra")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.CURRENT)
                .tracks(
                    List.of(
                        inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
                        inFileTrack(1, 4).languageTag(Optional.of("ar")).rightToLeft(true).build(),
                        inFileTrack(2, 5).build(),
                        inFileTrack(3, 6).languageTag(Optional.of("he")).rightToLeft(true).build(),
                        inFileTrack(4, 7).build()))
                .build());
  }

  @Test
  @DisplayName(
      "Should number the tracks in stream order when the stored outcome lists them unordered")
  void shouldNumberTheTracksInStreamOrderWhenTheStoredOutcomeListsThemUnordered() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(5, "subrip", "eng"),
            subtitleStream(3, "ass", "fre")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .map(SubtitleExtractionInputs::tracks)
        .contains(
            List.of(
                inFileTrack(0, 3).languageTag(Optional.of("fr")).build(),
                inFileTrack(1, 5).languageTag(Optional.of("en")).build()));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "ara, true",
    "per, true",
    "heb, true",
    "kas, true",
    "ku-Arab, true",
    "ff-Adlm, true",
    "ar-Latn, false",
    "eng, false"
  })
  @DisplayName("Should mark a track right to left from the language tag that its stream carries")
  void shouldMarkATrackRightToLeftFromTheLanguageTagThatItsStreamCarries(
      String streamLanguage, boolean rightToLeft) {
    outcomes.publish(
        probedWith(mediaFileId, SNAPSHOT, subtitleStream(2, "subrip", streamLanguage)));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .hasValueSatisfying(
            read ->
                assertThat(read.tracks())
                    .singleElement()
                    .extracting(SubtitleExtractionTrack::rightToLeft)
                    .isEqualTo(rightToLeft));
  }

  @Test
  @DisplayName(
      "Should read inputs without a track when the stored outcome lists no text subtitle stream")
  void shouldReadInputsWithoutATrackWhenTheStoredOutcomeListsNoTextSubtitleStream() {
    outcomes.publish(
        probedWith(mediaFileId, SNAPSHOT, subtitleStream(1, "hdmv_pgs_subtitle", "eng")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.CURRENT)
                .tracks(List.of())
                .build());
  }

  @Test
  @DisplayName("Should read no inputs when the media file has no stored outcome")
  void shouldReadNoInputsWhenTheMediaFileHasNoStoredOutcome() {
    assertThat(reader.inputsOf(mediaFileId, FILEPATH_URI)).isEmpty();
  }

  @Test
  @DisplayName("Should read no inputs when the stored outcome is a failure")
  void shouldReadNoInputsWhenTheStoredOutcomeIsAFailure() {
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFileId)
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
            .build());

    assertThat(reader.inputsOf(mediaFileId, FILEPATH_URI)).isEmpty();
  }
}
