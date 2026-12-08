package com.streamarr.server.fixtures;

import com.streamarr.server.domain.subtitle.SubtitleExtractionOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackOutcome;
import com.streamarr.server.domain.subtitle.SubtitleTrackResult;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import java.util.List;
import lombok.experimental.UtilityClass;

/** What a worker reports for a subtitle extraction attempt. */
@UtilityClass
public class SubtitleAttemptFixture {

  /** Every track of the attempt extracted with one cue, and no font. */
  public static SubtitleExtractionOutcome.Extracted everyTrackExtracted(
      SubtitleExtractionAttempt attempt) {
    var extracted = SubtitleTrackOutcome.Extracted.builder().cueCount(1).build();
    return new SubtitleExtractionOutcome.Extracted(
        attempt.inputs().tracks().stream()
            .map(track -> new SubtitleTrackResult(track, extracted))
            .toList(),
        List.of());
  }

  public static SubtitleExtractionAttemptEnd reportingEveryTrackExtracted(
      SubtitleExtractionAttempt attempt) {
    return new SubtitleExtractionAttemptEnd.Reported(everyTrackExtracted(attempt));
  }
}
