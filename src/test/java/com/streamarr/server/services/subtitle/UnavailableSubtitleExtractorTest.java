package com.streamarr.server.services.subtitle;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Unavailable subtitle extractor")
class UnavailableSubtitleExtractorTest {

  private final UnavailableSubtitleExtractor extractor = new UnavailableSubtitleExtractor();

  @Test
  @DisplayName("Should have no free capacity when no worker extracts subtitles")
  void shouldHaveNoFreeCapacityWhenNoWorkerExtractsSubtitles() {
    assertThat(extractor.hasFreeCapacity()).isFalse();
  }

  @Test
  @DisplayName("Should leave an attempt untaken when no worker extracts subtitles")
  void shouldLeaveAnAttemptUntakenWhenNoWorkerExtractsSubtitles() {
    var attempt =
        SubtitleExtractionAttempt.builder()
            .attemptId(UUID.randomUUID())
            .mediaFileId(UUID.randomUUID())
            .filepathUri("file:///media/movie.mkv")
            .inputs(
                new SubtitleExtractionInputs(
                    SubtitleExtractionFixture.SNAPSHOT,
                    SubtitleExtractionVersion.CURRENT,
                    List.of()))
            .build();

    assertThat(extractor.extract(attempt)).isEmpty();
  }
}
