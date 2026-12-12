package com.streamarr.server.services.streaming.remote.probe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.exceptions.ProbeContractViolationException;
import com.streamarr.server.fixtures.WorkerProbeResultFixture;
import com.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.v1.ProbeAttemptResult;
import com.streamarr.transcode.v1.ProbeMediaInfo;
import com.streamarr.transcode.v1.ProbeStreamInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Remote Probe Caption Data Mapping Tests")
class RemoteProbeResultCaptionDataMapperTest {

  private static final int VERSION_10 = ProbeVersion.FIRST_TO_REPORT_CAPTION_DATA;
  private static final int VERSION_9 = VERSION_10 - 1;

  private final RemoteProbeResultMapper mapper = new RemoteProbeResultMapper();

  @ParameterizedTest
  @EnumSource(Presence.class)
  @DisplayName(
      "Should keep the chosen video stream's caption data when probe version 10 reports it")
  void shouldKeepTheChosenVideoStreamsCaptionDataWhenProbeVersion10ReportsIt(Presence captionData) {
    var outcome = success(VERSION_10, captionedMedia(captionData));

    assertThat(outcome.streams())
        .extracting(StreamInfo::captionData)
        .containsExactly(captionData, Presence.UNSPECIFIED);
  }

  @Test
  @DisplayName("Should read caption data as unspecified when a probe version 9 result carries it")
  void shouldReadCaptionDataAsUnspecifiedWhenAProbeVersion9ResultCarriesIt() {
    var outcome = success(VERSION_9, captionedMedia(Presence.PRESENT));

    assertThat(outcome.streams().getFirst().captionData()).isEqualTo(Presence.UNSPECIFIED);
  }

  @Test
  @DisplayName(
      "Should reject the result when probe version 10 reports caption data on a stream that is"
          + " not video")
  void shouldRejectTheResultWhenProbeVersion10ReportsCaptionDataOnAStreamThatIsNotVideo() {
    var media = WorkerProbeResultFixture.version4MediaBuilder();
    media.addStreams(
        ProbeStreamInfo.newBuilder()
            .setIndex(1)
            .setCodecType("audio")
            .setCaptionData(reported(Presence.ABSENT)));
    var report = report(VERSION_10, media);

    assertThatThrownBy(() -> mapper.map(report))
        .isInstanceOf(ProbeContractViolationException.class);
  }

  // A video stream that reports the caption data, then an audio stream that reports none.
  private static ProbeMediaInfo.Builder captionedMedia(Presence captionData) {
    var media = WorkerProbeResultFixture.version4MediaBuilder();
    media.getStreamsBuilder(0).setCaptionData(reported(captionData));
    return media.addStreams(ProbeStreamInfo.newBuilder().setIndex(1).setCodecType("audio"));
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.streamarr.transcode.v1.Presence reported(Presence presence) {
    return switch (presence) {
      case UNSPECIFIED -> com.streamarr.transcode.v1.Presence.PRESENCE_UNSPECIFIED;
      case ABSENT -> com.streamarr.transcode.v1.Presence.PRESENCE_ABSENT;
      case PRESENT -> com.streamarr.transcode.v1.Presence.PRESENCE_PRESENT;
    };
  }

  private ProbeOutcome.Success success(int version, ProbeMediaInfo.Builder media) {
    return (ProbeOutcome.Success) mapper.map(report(version, media));
  }

  private static ProbeAttemptReport report(int version, ProbeMediaInfo.Builder media) {
    return ProbeAttemptReport.newBuilder()
        .setResult(ProbeAttemptResult.newBuilder().setProbeVersion(version).setMedia(media))
        .build();
  }
}
